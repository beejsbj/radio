#!/usr/bin/env python3
"""Measure one judge provider on T-215's labelled addressing set (contract/judge/).

    plugin/judge-eval.py gemini-free --out docs/proof/T-215/quality/gemini-free.json

Each line of the set goes through the same chain code the endpoint uses (cockpit/judge.py), with
that one provider, and the answer is scored against the line's label. The set is synthetic, so it
may go to any provider; never point this at real transcripts.

The paid providers (gemini-paid, jev, openai) bill for every answer, so this refuses them unless
--allow-billing is given, which needs Burooj's yes first. The key for a Gemini provider is read from
its environment variable (gemini-free: DECIDE_GEMINI_API_KEY) and never printed.
"""

from __future__ import annotations

import argparse
import asyncio
import json
import statistics
import sys
import time
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))

from cockpit import judge  # noqa: E402

SET = HERE.parent / "contract" / "judge"
BILLED = {"gemini-paid", "jev", "openai"}


async def measure(provider_name: str, timeout: float, pause: float) -> dict:
    # The set is synthetic, so a provider that trains on its input may see it.
    provider = dict((p.name, p) for p in judge.from_config([provider_name], allow_training=True)[0].providers)[provider_name]
    chain = judge.JudgeChain([provider], timeout=timeout)
    roster = json.loads((SET / "addressing-roster.json").read_text())
    rows = [json.loads(line) for line in (SET / "addressing-set.jsonl").read_text().splitlines() if line.strip()]
    results = []
    for row in rows:
        started = time.monotonic()
        try:
            verdict = await chain.addressed(row["transcript"], row["current"], roster)
            said, for_a_bot, error = verdict.bot, verdict.addressed_to_bot, None
            confidence = verdict.confidence
        except judge.NoJudge as no:
            said, for_a_bot, confidence = None, None, None
            error = no.attempts[0]["error"] if no.attempts else no.reason
        ms = round((time.monotonic() - started) * 1000)
        routed = said if said != row["current"] else None
        results.append({"id": row["id"], "set": row["set"], "to": row["to"], "said": routed,
                        "right": error is None and routed == row["to"],
                        "for_a_bot": row["for_a_bot"], "said_for_a_bot": for_a_bot,
                        "confidence": confidence, "ms": ms, "error": error})
        await asyncio.sleep(pause)
    answered = [r for r in results if r["error"] is None]
    held = [r for r in results if r["set"] == "held-out"]
    times = sorted(r["ms"] for r in answered)
    return {
        "provider": provider_name,
        "examples": len(results),
        "answered": len(answered),
        "right": sum(r["right"] for r in results),
        "accuracy": round(sum(r["right"] for r in results) / len(results), 3),
        "held_out": len(held),
        "held_out_right": sum(r["right"] for r in held),
        "for_a_bot_right": sum(r["said_for_a_bot"] == r["for_a_bot"] for r in answered),
        "median_ms": statistics.median(times) if times else None,
        "p90_ms": times[int(len(times) * 0.9) - 1] if times else None,
        "max_ms": times[-1] if times else None,
        "errors": sorted({r["error"] for r in results if r["error"]}),
        "wrong_ids": [r["id"] for r in results if not r["right"]],
        "results": results,
    }


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("provider", choices=judge.TICKET_ORDER)
    parser.add_argument("--out", type=Path, help="write the full result here as JSON")
    parser.add_argument("--timeout", type=float, default=10.0,
                        help="seconds per answer; generous, so slow answers are timed rather than cut off")
    parser.add_argument("--pause", type=float, default=0.4, help="seconds between requests (free tier: 200 a minute)")
    parser.add_argument("--allow-billing", action="store_true", help="let a paid provider run; needs Burooj's yes")
    args = parser.parse_args()
    if args.provider in BILLED and not args.allow_billing:
        print(f"{args.provider} bills for every answer: run it only with Burooj's yes, and --allow-billing",
              file=sys.stderr)
        return 2
    result = asyncio.run(measure(args.provider, args.timeout, args.pause))
    summary = {k: v for k, v in result.items() if k != "results"}
    print(json.dumps(summary))
    if args.out:
        args.out.parent.mkdir(parents=True, exist_ok=True)
        args.out.write_text(json.dumps(result, indent=1) + "\n")
    return 0


if __name__ == "__main__":
    sys.exit(main())
