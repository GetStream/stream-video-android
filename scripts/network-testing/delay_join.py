"""mitmproxy addon that delays the coordinator JoinCall and the location lookup.

Run with:
    mitmdump -s delay_join.py --listen-host 127.0.0.1 -p 8080

Settings, read from the environment when mitmdump starts:

JOIN_DELAY_S       How long a held JoinCall is delayed. Pick a value above the
                   SDK's request timeout to make the attempt time out. Default 8.
JOIN_FAIL_FIRST    How many JoinCalls of each call are held. Counted per call,
                   so later attempts for that call go straight through.
                   1 -> attempt 2 succeeds, 3 -> every attempt times out.
                   Default 1.
HINT_DELAY_S       How long the location lookup (HEAD hint.stream-io-video.com)
                   is delayed. Pick a value above the lookup's timeout to make it
                   fail. 0 lets it through. Default 0.

Delays use asyncio.sleep: time.sleep would block the whole proxy, so a retry
sent while an earlier request is held would stall too.
"""
import asyncio
import os
from collections import defaultdict

from mitmproxy import http

JOIN_DELAY_S = float(os.environ.get("JOIN_DELAY_S", "8"))
JOIN_FAIL_FIRST = int(os.environ.get("JOIN_FAIL_FIRST", "1"))
HINT_DELAY_S = float(os.environ.get("HINT_DELAY_S", "0"))

HINT_HOST = "hint.stream-io-video.com"

_join_attempts: dict[str, int] = defaultdict(int)


def load(loader) -> None:
    print(
        f"[delay-join] JOIN_DELAY_S={JOIN_DELAY_S} JOIN_FAIL_FIRST={JOIN_FAIL_FIRST} "
        f"HINT_DELAY_S={HINT_DELAY_S}",
        flush=True,
    )


async def request(flow: http.HTTPFlow) -> None:
    if flow.request.pretty_host == HINT_HOST:
        await _hold_location_hint()
        return
    path = flow.request.path.split("?", 1)[0]
    if path.endswith("/join"):
        await _hold_join(path)


async def _hold_location_hint() -> None:
    if HINT_DELAY_S <= 0:
        return
    print(f"[hint-delay] holding location hint for {HINT_DELAY_S}s", flush=True)
    await asyncio.sleep(HINT_DELAY_S)
    print("[hint-delay] released location hint", flush=True)


async def _hold_join(path: str) -> None:
    _join_attempts[path] += 1
    attempt = _join_attempts[path]
    if attempt > JOIN_FAIL_FIRST or JOIN_DELAY_S <= 0:
        print(f"[join-delay] passing attempt {attempt} {path}", flush=True)
        return
    print(f"[join-delay] holding attempt {attempt} {path} for {JOIN_DELAY_S}s", flush=True)
    await asyncio.sleep(JOIN_DELAY_S)
    print(f"[join-delay] released attempt {attempt} {path}", flush=True)
