# SFU Reconnection Logic

Cross-platform reference for the unified reconnection flow used by the Android SDK.
iOS and React Native SDKs should implement equivalent behavior.

The first join, before a session exists, is a different machine. See [join-logic.md](join-logic.md).

---

## Reconnection Strategies

The SFU communicates a `WebsocketReconnectStrategy` that determines how the client should recover:

| Strategy | What it does | Session impact |
|----------|-------------|----------------|
| **FAST** | Reconnects the SFU WebSocket and restarts ICE (publisher + subscriber) | Reuses existing session — no participant churn |
| **REJOIN** | Creates a new session with a new session ID and joins as a new participant | Old session is cleaned up; SFU transfers state via `previous_session_id` |
| **MIGRATE** | Moves to a different SFU edge (load balancing / failover) | New session on a new SFU; old SFU session is torn down |
| **DISCONNECT** | Server-initiated disconnection — client should leave the call | Call is terminated |
| **UNSPECIFIED** | No strategy provided — treated as FAST | Same as FAST |

---

## Reconnection Triggers

There are three independent triggers that can start a reconnection. All of them funnel into a single reconnection loop. A mutex ensures only one loop runs at a time — concurrent triggers are dropped.

### 1. SFU WebSocket Error (OkHttp detects WS failure)

- **When:** OkHttp reports a WebSocket error (connection reset, timeout, server crash, etc.)
- **State transition:** SFU socket moves to `DisconnectedTemporarily`
- **Behavior:** If the device has network connectivity, immediately starts the reconnect loop with the strategy provided by the SFU or use UNSPECIFIED if nothing is specified. If network is down, the trigger is skipped (the loop is not started).

### 2. HealthMonitor Timeout (no SFU events received)

- **When:** The SFU health check monitor detects that no events have been received within the expected interval.
- **State transition:** SFU socket moves to `WebSocketEventLost`
- **Behavior:** Always starts the reconnect loop with FAST strategy, regardless of network state.

### 3. Network Recovery (device regains connectivity)

- **When:** Android's `ConnectivityManager` reports that network is available again after being down.
- **Behavior:** Starts the reconnect loop with FAST if the downtime is within the SFU's fast-reconnect deadline, otherwise starts with REJOIN.

---

## The Reconnect Loop

Once triggered, the reconnect loop runs with the following logic:

```
┌─────────────────────────────────────────────────┐
│              RECONNECT LOOP START                │
│         (mutex ensures single instance)          │
└──────────────────────┬──────────────────────────┘
                       │
                       ▼
              ┌────────────────┐
              │ Check exit     │──── Connected / Disconnected / ReconnectingFailed → EXIT
              │ conditions     │──── loopIteration >= MAX_RECONNECT_ATTEMPTS (10) → GIVE UP
              │                │──── elapsed > leaveAfterDisconnectSeconds (30s) → GIVE UP
              └───────┬────────┘
                      │
                      ▼
              ┌────────────────┐
              │ Execute the    │
              │ current        │
              │ strategy       │
              └───────┬────────┘
                      │
            ┌─────────┼──────────────┬──────────────────┬─────────────┐
            ▼         ▼              ▼                   ▼              ▼
         Success   PeerConn      Precon-              Failed      Unrecoverable
            │      Stale         dition                  │              │
            │         │          Not Met                  │              │
            ▼         ▼             ▼                     ▼              ▼
          EXIT    Escalate     GIVE UP            Decide next        GIVE UP
                  to REJOIN                       strategy
                                                     │
                                          ┌──────────┼──────────┐
                                          ▼                     ▼
                                   Escalate to            Keep current
                                   REJOIN if:             strategy
                                   • was MIGRATE OR
                                   • past SFU deadline OR
                                   • 3 FAST/UNSPECIFIED failures OR
                                   • SFU answered REJOIN
                                          │                     │
                                          └──────────┬──────────┘
                                                     │
                                                     ▼
                                              delay(500ms)
                                              (skipped when the SFU
                                              answered REJOIN)
                                              loop back ↑

A REJOIN requested while the loop runs is recorded and applied at the
top of the next iteration (FAST / UNSPECIFIED → REJOIN).
```

### Escalation Rules

Strategies only escalate upward, never downward:

- **FAST / UNSPECIFIED** → retries as FAST until escalation conditions are met → **REJOIN**
- **MIGRATE** → if it fails → **REJOIN**
- **REJOIN** → retries as REJOIN (never downgrades to FAST)
- **DISCONNECT** → leaves the call immediately (no retry)

### Escalation from FAST to REJOIN happens when ANY of these is true:

1. **The SFU asked for REJOIN.** A failed FAST attempt carries the strategy from the SFU socket state (`SfuConnectionResult.Failure.reconnectStrategy`, filled from `DisconnectedTemporarily`; passed on through `FastReconnectResult.Failed` and `ReconnectOutcome.Failed`). The SFU no longer knows this participant (for example `PARTICIPANT_NOT_FOUND` after the app was frozen), so another FAST attempt cannot succeed. The loop switches to REJOIN and **skips the 500 ms delay** for that step.
2. **A REJOIN was requested while the loop was already running.** `reconnect(REJOIN)` no longer returns silently when the loop holds `reconnectMutex`. It records a pending REJOIN, and the running loop upgrades FAST / UNSPECIFIED to REJOIN at the start of its next iteration. This is what lets a `PARTICIPANT_NOT_FOUND` on a publisher RPC (mapped to REJOIN) take effect while FAST is still retrying. A later FAST request never downgrades a pending REJOIN. The pending upgrade is cleared in the loop's `finally`, in the same step that releases the mutex, so a finished or cancelled loop cannot force the next reconnect to REJOIN.
3. **3 FAST / UNSPECIFIED attempts failed in this loop** (`MAX_FAST_RECONNECT_ATTEMPTS`). Failed REJOIN and MIGRATE iterations do not count.
4. The elapsed time exceeds the **SFU's fast-reconnect deadline** (`fastReconnectDeadlineSeconds`, provided in `JoinCallResponse`)
5. A peer connection is in **CLOSED** state (the underlying object is disposed and cannot be restarted with ICE — only a full REJOIN with new peer connections can recover). This escalates after the normal 500 ms delay (`PeerConnectionStale`).

A refused coordinator join that is marked unrecoverable ends the loop with `ReconnectingFailed` instead of escalating or retrying.

---

## Terminal States

### Give Up → Leave

When the reconnect loop exhausts all attempts, times out, hits a missing precondition, or is refused with `unrecoverable`, it sets the connection state to `ReconnectingFailed` and **leaves the call**. This ensures no zombie calls remain.

### Coordinator marks the join unrecoverable

REJOIN and MIGRATE each call the coordinator join. A response with `unrecoverable: true` (for example a join of an ended single-use call) is terminal: `ReconnectingFailed`, then leave. The loop does not try another strategy. Any other join failure stays a normal failure and the loop retries it.

That join request is a single call. The initial-join retry policy (3 attempts inside 30 seconds) does not run inside this loop. See [join-logic.md](join-logic.md).

### Location used by rejoin and migrate

Both read the location stored by the join that created the session. A lookup that failed is stored as `missing-location`, and that value is sent again. The reconnect does not look the location up again, and it does not treat `missing-location` as "no location". A null location is still `PreconditionNotMet`, and the loop gives up.

### Network-Down Safety Net

If the network drops and the reconnect loop was never started (because the trigger was skipped due to no connectivity), a separate timer (`leaveAfterDisconnectSeconds`) starts counting. If the network does not return within this window, the client leaves the call. This is the only safety net for the case where the reconnect loop never runs.

---

## Constants

| Constant | Default Value | Source | Purpose |
|----------|--------------|--------|---------|
| `MAX_FAST_RECONNECT_ATTEMPTS` | 3 | Client | Failed FAST/UNSPECIFIED attempts in one loop before escalating to REJOIN |
| `MAX_RECONNECT_ATTEMPTS` | 10 | Client | Absolute cap on total loop iterations (all strategies combined) |
| `RECONNECT_DELAY_MS` | 500 ms | Client | Delay between consecutive reconnect attempts |
| `fastReconnectDeadlineSeconds` | ~10 s (default) | SFU (via `JoinCallResponse`) | Time window in which the SFU preserves session state for fast reconnect |
| `leaveAfterDisconnectSeconds` | 30 s | Client (configurable via `StreamConnectionConfig`) | Max time the client waits before leaving the call after network loss |
| `DEFAULT_SOCKET_TIMEOUT` | 10 s | Client | Timeout for SFU WebSocket connection handshake |

---

## ICE Restart After Fast Reconnect

After a successful FAST reconnect (SFU WebSocket re-established), the client **unconditionally** restarts ICE on both:

1. **Publisher** peer connection — calls `restartIce()` to renegotiate the outbound media path
2. **Subscriber** peer connection — sends an ICE restart request to the SFU

This happens regardless of the current peer connection state (CONNECTED, FAILED, DISCONNECTED, etc.). The reason: even if the peer connection appears healthy, the old ICE candidates may point to a dead network path after a network change (e.g., WiFi → cellular, or new IP after WiFi reconnect). Proactively restarting ICE ensures fresh candidates are gathered and media flows over the new path.

> **Note:** If a peer connection is in the **CLOSED** state (disposed), ICE restart is not possible. This is detected *before* the restart step and escalates to a full REJOIN instead.

---

## Concurrency

- A **mutex** (`tryLock`) ensures only one reconnect loop runs at a time. Concurrent triggers are dropped with a log message.
- The mutex is released in a `finally` block to guarantee cleanup even on exceptions or coroutine cancellation.
- The `reconnectAttempts` counter (sent to the SFU as telemetry) only increments for REJOIN and MIGRATE — strategies that create a new session.
