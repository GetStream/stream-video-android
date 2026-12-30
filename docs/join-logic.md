# Join Logic

How `Call.join()` reaches a connected session: one in-flight attempt, up to three tries, and a 30 second deadline around the whole join.

Recovery after the call is already up is a different machine. See [reconnection-logic.md](reconnection-logic.md).

---

## Two clocks

These are not the same timeout, and one must not be set from the other.

| Clock | Default | What it bounds |
|-------|---------|----------------|
| `connectionTimeoutInMs` | 10 s, `StreamConnectionConfig` | One HTTP call: coordinator connect, write, read, and call timeout. The SFU WebSocket upgrade and the wait for the SFU join response use the same value. |
| `MAX_JOIN_DURATION_MS` | 30 s, internal | The whole join, retries included. The attempt in flight is cancelled when it elapses. Not a builder setting. Same duration as the iOS join deadline. |
| `leaveAfterDisconnectSeconds` | 30 s, `StreamConnectionConfig` | How long a call that has already connected may stay down before the client leaves. `0` means no limit. It does not start during the initial join. |

A single request timeout has to be shorter than the join budget. If they were equal, the first attempt would consume the budget and the retries would never start.

---

## Entry

`Call.join()` delegates to `CallJoinCoordinator`.

1. Every caller reports `JOIN_INITIATED`, including a caller that only waits for a join already running.
2. Concurrent `join()` calls share one in-flight attempt. Cancelling a waiter does not cancel that attempt. `leave()` does.
3. If a session is already live, that session is returned. No second session is built.
4. Otherwise the leader warns when the required permissions are missing, waits for a guest token, and makes sure the audio factory matches the current profile.
5. Connection state becomes `InProgress` and stays there across retries.

`ring` and `notify` are sent again on every attempt. The join source used for analytics is read once, before the loop, because the source is one-shot.

---

## One attempt

```
location lookup
      │
      ▼
POST /video/call/{type}/{id}/join
      │
      ├── playback grant ──► HLS player, Connected, no SFU
      │
      └── SFU credentials ──► install session (Joined)
                                    │
                                    ▼
                             SFU WebSocket + join response
                                    │
                         ┌──────────┼─────────────┐
                         ▼          ▼             ▼
                      Connected   recoverable    terminal
                                  (REJOIN)       (fail attempt)
```

### Location

Each try is a HEAD to `https://hint.stream-io-video.com/`, capped at 2 seconds, up to 3 tries with 100 ms between them. The edge is the first three characters of `X-Amz-Cf-Pop`.

- A success is cached on the client. Later attempts, and a later `join()`, reuse it.
- A failure is not cached. The next join attempt looks up again.
- When every try fails, the join continues with `missing-location`. That string is stored on the session and is what a later rejoin or migrate sends. It is not cleared: a null location makes rejoin and migrate give up.

### Coordinator

The join request carries the location, `ring`, `notify`, create options, the call's E2EE flag, and HLS playback capabilities when the caller opted in and a player factory exists. Rejoin and migrate call the same endpoint without those capabilities, so they still receive SFU credentials.

### SFU

On credentials the session is installed and the state becomes `Joined`, then `connectInternal` opens the SFU socket and waits for the join response. Each of those waits is `connectionTimeoutInMs`. A safety cap around both is `connectionTimeoutInMs * 2 + 1 s`.

- Connected: the session is monitored and the attempt returns success. Camera and microphone are then applied from the call settings. An HLS viewer skips that.
- The SFU socket-state wait times out: this attempt starts a REJOIN through the reconnection loop. There is no established session to resume with FAST. If that recovery does not connect, the attempt fails.
- A terminal SFU error fails the attempt at once. The session is discarded.

An HLS grant never opens an SFU socket. The player is installed and the state goes to `Connected`. There is nothing for the reconnection loop to recover.

---

## Retry

At most `MAX_ATTEMPTS` (3) attempts, and only while the 30 second budget can still start another one. The next attempt starts when `elapsed + backoff < 30 s`. The attempt itself does not have to fit a full `connectionTimeoutInMs`; the deadline cancels it.

The UI stays `InProgress` while retries run.

| Result | What happens |
|--------|----------------|
| Timeout (`InterruptedIOException` / `SocketTimeoutException`, including wrapped) | Retry |
| Other `IOException`, including DNS | Retry, and drop idle coordinator connections so the next attempt opens a new one |
| HTTP 408, 429, 5xx | Retry. 429 is retried on purpose. |
| `TimeoutCancellationException` before the 30 s deadline | Retry. A nested `withTimeout` is not the join deadline. |
| Other 4xx | Fail immediately |
| Certificate / `SSLPeerUnverifiedException` | Fail immediately |
| Cancellation that is not a timeout | Fail immediately |
| Error with no cause, such as a terminal SFU error | Fail immediately |
| Body `unrecoverable: true` | Fail immediately. A missing, empty, or HTML body is not unrecoverable. |

Backoff matches the JS `retryInterval`. After 1 failure the delay is 250–500 ms. After 2 failures it is 250–2500 ms. The window then steps by 2 s and is capped at 5 s.

`leave()` during an attempt or during the delay returns that failure and does not set `Failed`. Leave wins over the join that was in flight.

---

## The 30 second deadline

The attempts run inside `withTimeout(30_000)`. When that elapses, the in-flight attempt is cancelled.

The safe call around the request catches that cancellation and returns it as a failure. Reporting that failure in the loop would send `SERVER_ERROR` and close the analytics stage, so the deadline handler could no longer record the timeout. The loop calls `ensureActive()` after the leave check. A join deadline cancels the coroutine with `TimeoutCancellationException`, `ensureActive()` rethrows it, and the outer handler records the timeout. A failure that wraps a nested `TimeoutCancellationException` while the coroutine is still active is retried. Any other cancellation propagates and is not recorded as a timeout.

```
attempt fails
     │
     ├── leave already started ──────────────► return, do not set Failed
     │
     ├── ensureActive() rethrows the
     │        join deadline ──────────────────► rethrow
     │                                          return NetworkError
     │                                          "Join timed out after N attempts"
     │                                          analytics: REQUEST_TIMEOUT
     │
     ├── nested TimeoutCancellationException
     │        while the coroutine is active ──► retry (not a permanent error)
     │
     ├── permanent (table above) ─────────────► Failed, one failure code, return
     │
     └── retryable, attempts and time left ───► backoff, try again
              │
              └── attempts used up ───────────► return the last attempt's Error
                                                 analytics: "Join failed after N attempts"
```

What `join()` returns when it gives up:

- **Attempts used up:** the last attempt's own `Error`. A 429 or 503 stays a `NetworkError` with its HTTP status and server code. A transport failure stays a `ThrowableError`. `RealtimeConnection.Failed` carries the same error.
- **30 s deadline:** a `NetworkError` with message "Join timed out after N attempts", status code and server code `-1`, and the `TimeoutCancellationException` as its cause. The last attempt was cancelled and never produced an error of its own.
- **Leave already started:** a `GenericError` with the summary message. The connection state is left alone.

"Join failed after N attempts" and "Join timed out after N attempts" are the analytics summary on `ClientEvent`. For an exhausted retry they are not the returned error.

---

## Failure codes

Reported on `ClientEvent.retry_failure_code`. The field is a free string. `AnalyticsCallAbortReason` is an internal set of names, not a constraint on the field. Permanent HTTP failures are reported as the status number (`403`, `503`), which is what the join-failure work asked for.

| How the join ended | `retry_failure_code` | `retry_count_attempt` |
|--------------------|----------------------|------------------------|
| Permanent client timeout (`unrecoverable: true`) | `REQUEST_TIMEOUT` | 0-based index of that attempt |
| Permanent HTTP response | the status, e.g. `403`, or `503` when `unrecoverable: true` | 0-based index of that attempt |
| Permanent, no status (terminal SFU, other cause-less errors) | `SERVER_ERROR` | 0-based index of that attempt |
| Attempts used up, last attempt timed out | `REQUEST_TIMEOUT` | number of attempts started (3) |
| Attempts used up, last attempt was 429 | `429` | number of attempts started (3) |
| Attempts used up, last attempt got another response | `RETRY_EXHAUSTED` | number of attempts started (3) |
| 30 s deadline cancelled the attempt in flight | `REQUEST_TIMEOUT` | number of attempts started |

The exhausted code follows the last attempt only. A join that ends on a timeout is `REQUEST_TIMEOUT` even when an earlier attempt received a 503. A last attempt that received a 503 is `RETRY_EXHAUSTED`.

The event is sent only while the coordinator-join analytics stage is still in progress. A second completion for the same join is dropped. Success events omit `retry_failure_code`.

---

## Constants

| Constant | Value | Where | Purpose |
|----------|-------|-------|---------|
| `MAX_ATTEMPTS` | 3 | `JoinRetryPolicy` | Attempts per join |
| `MAX_JOIN_DURATION_MS` | 30 s | `JoinRetryPolicy` | Budget for the whole join, internal |
| `connectionTimeoutInMs` | 10 s | `StreamConnectionConfig` | One coordinator or SFU request |
| `LOCATION_HINT_TIMEOUT_MS` | 2 s | client | One location-lookup try |
| Location tries | 3 | `selectLocation` | Then fall back to `missing-location` |
| `MISSING_LOCATION` | `missing-location` | client | Hint sent when lookup fails |
| First retry delay | 250–500 ms | `JoinRetryPolicy` | After the first failure |
| Second retry delay | 250–2500 ms | `JoinRetryPolicy` | After the second failure |
| `leaveAfterDisconnectSeconds` | 30 s | `StreamConnectionConfig` | Reconnect window after a connected call drops. Not the join budget. |
