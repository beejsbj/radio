"""A small SSE reader for tests."""

from __future__ import annotations

import asyncio
import json


async def read_events(response, count: int, timeout: float = 5.0) -> tuple[list[dict], str]:
    """Read ``count`` events from an SSE response: (parsed envelopes, raw event frames)."""
    events: list[dict] = []
    raw_frames: list[str] = []
    frame: list[str] = []

    async def _read():
        while len(events) < count:
            line = (await response.content.readline()).decode("utf-8")
            if line == "":
                raise AssertionError(f"stream ended after {len(events)} events")
            line = line.rstrip("\n")
            if line == "":
                if frame:
                    data = [f[len("data: "):] for f in frame if f.startswith("data: ")]
                    if data:
                        events.append(json.loads("\n".join(data)))
                        raw_frames.append("\n".join(frame) + "\n\n")
                    frame.clear()
                continue
            if line.startswith(":"):
                continue  # comment or heartbeat
            frame.append(line)

    await asyncio.wait_for(_read(), timeout)
    return events, "".join(raw_frames)
