# Network testing with a delaying proxy

Reproduces slow and failing coordinator requests on an emulator. A
[mitmproxy](https://mitmproxy.org) addon holds the JoinCall request and the location
lookup for as long as you choose, so you can watch the SDK time out, retry, and recover.
It only affects HTTP. It does not touch WebRTC media, so it can't simulate packet loss
or bandwidth limits.

## Setup

1. Install mitmproxy: `brew install mitmproxy`.
2. Create an emulator from a **Google APIs** system image (not Google Play), because
   the certificate step needs `adb root`. Tested on API 34, arm64.
3. Start the proxy from this folder. The first run creates the proxy certificate in
   `~/.mitmproxy/`.

   ```bash
   mitmdump -s delay_join.py --listen-host 127.0.0.1 -p 8080
   ```

4. Boot the emulator through the proxy:

   ```bash
   $ANDROID_HOME/emulator/emulator -avd <avd-name> -http-proxy http://127.0.0.1:8080 -no-snapshot-load
   ```

5. Make the emulator trust the proxy and turn off the captive-portal check. Run it
   again after every emulator reboot.

   ```bash
   ./install_emulator_ca.sh
   ```

   Without the captive-portal step, Android never marks the network as validated. The
   SDK then treats it as offline: JoinCall goes through, but the SFU socket never
   connects.

   Google system services started before this step still reject the proxy, so expect
   TLS handshake errors for `*.googleapis.com` in the mitmdump output. They don't affect
   the app under test.

6. Install a debug build of the demo app (`./gradlew :demo-app:installDevelopmentDebug`)
   or of your own app.

## Scenarios

The addon reads its settings from the environment when mitmdump starts. Restart it to
change them.

| Variable | Default | Effect |
|---|---|---|
| `JOIN_DELAY_S` | `8` | How long a held JoinCall is delayed. Use a value above the SDK request timeout to force a timeout. |
| `JOIN_FAIL_FIRST` | `1` | How many JoinCalls of each call are held. `1` lets attempt 2 through, `3` makes every attempt fail. |
| `HINT_DELAY_S` | `0` | How long the location lookup is delayed. Use a value above its timeout to make it fail. |

Examples:

```bash
# The first JoinCall times out. A later attempt only succeeds once coordinator
# join retries are on develop. Until then the call stays down after the timeout.
mitmdump -s delay_join.py --listen-host 127.0.0.1 -p 8080

# Every JoinCall times out
JOIN_FAIL_FIRST=3 mitmdump -s delay_join.py --listen-host 127.0.0.1 -p 8080

# A slow JoinCall that still beats a 10s timeout
JOIN_DELAY_S=8 JOIN_FAIL_FIRST=99 mitmdump -s delay_join.py --listen-host 127.0.0.1 -p 8080

# The location lookup fails too
HINT_DELAY_S=3 mitmdump -s delay_join.py --listen-host 127.0.0.1 -p 8080
```

## Watching the result

```bash
adb logcat | grep -iE "request timed out|Join failed|Retrying join|Location lookup failed|SfuSocket.*state: Connected"
```

mitmdump prints a `[join-delay]` or `[hint-delay]` line for every request it holds or
passes.

## Cleanup

```bash
adb shell settings put global captive_portal_mode 1
```

Rebooting the emulator removes the certificate. Starting it without `-http-proxy`
removes the proxy.
