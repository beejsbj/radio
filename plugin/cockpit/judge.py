"""The judge chain (T-215; glossary: Judge): was this line meant for a bot, and which one?

Mid-call, Burooj may turn to another bot by name ("Rose, what's for dinner"), or only mention one
("tell Rose's sister I'm late"). The call engine on the phone asks this endpoint when a line might
be addressed to another bot; the phone's own rules answer when the plugin can't (ADR 0002: the call
engine starts any hand-off, using the judge, never the live voice).

The chain asks decision models in order, and moves to the next only when one **fails** (no key, no
credit, a timeout, an unreachable host, an answer it can't read). A low-confidence answer is still an
answer, and is returned as it is: confidence from different providers is not on one scale, so
doubting it is the caller's business, measured per workflow (the ``decide`` skill's rule).

The first one that answers decides, so the order is by measured quality (docs/proof/T-215/quality/).
Burooj asked for all three billed providers on 2026-12-22. The free Gemini key is only for measuring:

    gemini-paid   Gemini Decisions API with GEMINI_API_KEY (paid; reserved for voice)
    openai        OpenAI Decisions API with COCKPIT_JUDGE_OPENAI_KEY (billed per token)
    jev           TypeSafe Jev through the ``jev`` CLI (OpenRouter; billed per token)
    gemini-free   Gemini Decisions API with DECIDE_GEMINI_API_KEY (free tier: Google may train on
                  what it is sent, and people may read it)

**Off by default.** Every provider either bills or, on the free key, gives Google Burooj's words.
So out of the box the plugin answers ``no_judge`` and the phone's rules judge every line. To turn the
chain on, add one line under the platform's ``extra`` in Hermes Agent's ``config.yaml`` and restart
the gateway (the keys must be in the gateway's environment):

    platforms:
      cockpit:
        extra:
          judge_chain: [gemini-paid, openai, jev]   # any subset, in any order

``gemini-free`` is for measuring on synthetic lines (``plugin/judge-eval.py``). Google trains on what
that key is sent, so listed in the chain it would get Burooj's real lines whenever the billed providers
fail; the plugin leaves it out unless ``judge_allow_training_provider: true`` is also set.

Logs name the provider, the outcome and the time taken. They never carry the transcript.
"""

from __future__ import annotations

import asyncio
import json
import logging
import os
import signal
import tempfile
from dataclasses import dataclass, field
from typing import Any, Mapping, Optional, Protocol, Sequence

logger = logging.getLogger(__name__)

GEMINI_URL = "https://generativelanguage.googleapis.com/v1beta"
GEMINI_MODEL = "gemini-decision-2"
JEV_MODEL = "typesafe/jev-1.13"
OPENAI_URL = "https://api.openai.com/v1"
OPENAI_MODEL = "gpt-6-luna"

# Seconds one provider may take before it counts as failed. The phone waits a little longer for the
# whole chain, then uses its rules.
DEFAULT_TIMEOUT = 1.0
# Don't start a provider with only a sliver left. A shorter configured provider timeout can still
# be used when the full configured slice is available.
MIN_PROVIDER_SLICE = 0.25
# How long the phone waits for this endpoint (HermesBackend.JUDGE_TIMEOUT_MS); its call engine
# waits 4 s (CallEngine.JUDGE_TIMEOUT_MS) before the phone's own rules decide.
PHONE_WAITS = 3.0
# Bot lookup and all providers share this budget. The phone's wait leaves half a second for the
# response to reach it (Haiku review 7, PR #25). plugin < phone < engine.
DEFAULT_BUDGET = PHONE_WAITS - 0.5

# The longest line the judge takes: a call turn, not a document.
MAX_TRANSCRIPT = 2_000

# The choice for a line that speaks to no bot by name. Not a "none of the above" key: Gemini
# Decisions sorts option keys and breaks exact ties alphabetically, so a positional name means nothing.
NO_BOT = "nobody"

# The order to ask in (T-215). ``from_config`` takes any subset of these names.
TICKET_ORDER = ("gemini-paid", "openai", "jev", "gemini-free")


class ProviderFailed(Exception):
    """A provider did not answer. ``code`` is short and safe to log: it never carries the line."""

    def __init__(self, code: str):
        super().__init__(code)
        self.code = code


class NoJudge(Exception):
    """No judgement here: the chain is ``off``, or every provider ``failed``. The phone's rules decide."""

    def __init__(self, reason: str, attempts: Optional[list[dict[str, str]]] = None):
        super().__init__(reason)
        self.reason = reason
        self.attempts = attempts or []


class Provider(Protocol):
    name: str

    async def decide(self, evidence: str, questions: dict[str, Any], timeout: float) -> dict[str, Any]:
        """Answer every question about ``evidence``, in the shared answer shape (Jev's, which Gemini
        Decisions also uses): ``{name: {"type": "choice", "choice": ..., "confidence": ...}}``.
        Raises ProviderFailed."""
        ...


@dataclass
class Verdict:
    """The judge's answer. ``bot`` is the bot Burooj spoke to by name, or None when he named none
    (the call stays with the bot it is with). ``addressed_to_bot`` says whether the line was meant
    for the call at all, rather than for someone in the room; the gate (T-216) will use it.
    ``confidence`` is the provider's own, on its own scale."""

    addressed_to_bot: bool
    bot: Optional[str]
    confidence: Optional[float]
    provider: str
    ms: int
    attempts: list[dict[str, str]] = field(default_factory=list)


def addressing_evidence(transcript: str, current_name: str) -> str:
    return (f"A line Burooj said during a voice call. He is on the call with his bot {current_name}, "
            f"and his other bots may be named. The line, as speech recognition heard it:\n\n{transcript}")


def addressing_questions(current_name: str, bots: Sequence[Mapping[str, Any]]) -> dict[str, Any]:
    """The two closed questions, in Jev's question shape. Each bot is an option by its id."""
    criteria: dict[str, str] = {
        str(b["id"]): f"He speaks to {b.get('name') or b['id']} directly, by name" for b in bots
    }
    criteria[NO_BOT] = f"He speaks to no bot by name: he carries on with {current_name}"
    return {
        "addressed_to_bot": {
            "type": "noul",
            # Spelled out because Gemini heard remarks about other people as said to the room (T-215).
            "instructions": "Radio is a phone app for talking to bots, and this line was said during a call. "
                            "Is Burooj talking to a bot on the call? Requests, questions, answers, news, small "
                            "talk and remarks about other people all count as talking to the bot. Answer no only "
                            "when the line is clearly said to a person in the room with him, sung, or read aloud.",
        },
        "which_bot": {
            "type": "choice",
            "instructions": "Does Burooj speak directly to one of his bots by name in this line, the way "
                            "you call to someone (\"Rose, what's for dinner?\", \"what's for dinner, "
                            "Rose?\")? Only mentioning a bot, or someone connected to it (\"tell Rose's "
                            "sister I'm late\", \"Rose said...\", \"ask Rose later\"), is not speaking to it.",
            "criteria": criteria,
        },
    }


def _probability(value: Any) -> float:
    if isinstance(value, bool) or not isinstance(value, (int, float)) or not 0 <= value <= 1:
        raise ProviderFailed("MALFORMED")
    return float(value)


def read_answers(answers: Any, options: Sequence[str]) -> tuple[bool, Optional[str], Optional[float]]:
    """(meant for a bot, the bot named or None, confidence) from a provider's answers."""
    if not isinstance(answers, dict):
        raise ProviderFailed("MALFORMED")
    to_bot = answers.get("addressed_to_bot")
    which = answers.get("which_bot")
    if not isinstance(to_bot, dict) or not isinstance(which, dict):
        raise ProviderFailed("MALFORMED")
    yes = _probability(to_bot.get("noul"))
    choice = which.get("choice")
    if not isinstance(choice, str) or choice not in options:
        raise ProviderFailed("MALFORMED")
    confidence = which.get("confidence")
    if confidence is None:
        probabilities = which.get("probabilities")
        if isinstance(probabilities, dict) and probabilities:
            confidence = max(_probability(p) for p in probabilities.values())
    else:
        confidence = _probability(confidence)
    # A tie is a valid result, but gives no authority. A confident name cannot settle intent.
    return yes > 0.5, (None if choice == NO_BOT else choice), confidence


class JudgeChain:
    """The providers to ask, in order. Empty is off."""

    def __init__(self, providers: Sequence[Provider], timeout: float = DEFAULT_TIMEOUT, budget: float = DEFAULT_BUDGET):
        self.providers = list(providers)
        self.timeout = timeout
        self.budget = budget

    @property
    def on(self) -> bool:
        return bool(self.providers)

    @property
    def names(self) -> list[str]:
        return [p.name for p in self.providers]

    async def addressed(self, transcript: str, current_bot: str, bots: Sequence[Mapping[str, Any]],
                        *, deadline: float | None = None) -> Verdict:
        """Was ``transcript``, said on a call with ``current_bot``, meant for a bot, and which one?
        The endpoint supplies its event-loop deadline so bot lookup counts against the same budget.
        Raises NoJudge when the chain is off or cannot answer within the budget."""
        if not self.on:
            raise NoJudge("off")
        loop = asyncio.get_running_loop()
        if deadline is None:
            deadline = loop.time() + self.budget
        minimum = min(MIN_PROVIDER_SLICE, self.timeout)
        names = {str(b["id"]): str(b.get("name") or b["id"]) for b in bots}
        current_name = names.get(current_bot, current_bot)
        evidence = addressing_evidence(transcript, current_name)
        questions = addressing_questions(current_name, bots)
        options = list(questions["which_bot"]["criteria"])
        attempts: list[dict[str, str]] = []
        for provider in self.providers:
            started = loop.time()
            # Each provider gets its own timeout, but never past the chain's deadline.
            timeout = min(self.timeout, deadline - started)
            if timeout <= 0 or timeout < minimum:
                logger.warning("cockpit: judge provider %s skipped (NO_TIME)", provider.name)
                attempts.append({"provider": provider.name, "error": "NO_TIME"})
                continue
            try:
                async with asyncio.timeout_at(min(deadline, started + timeout)):
                    answers = await provider.decide(evidence, questions, timeout)
                    to_bot, bot, confidence = read_answers(answers, options)
            except ProviderFailed as failed:
                code = failed.code
            except asyncio.TimeoutError:
                code = "TIMEOUT"
            except asyncio.CancelledError:
                raise
            except Exception as exc:  # a provider's bug must not cost the call its judge
                logger.warning("cockpit: judge provider %s raised %s", provider.name, type(exc).__name__)
                code = "ERROR"
            else:
                ms = round((loop.time() - started) * 1000)
                logger.info("cockpit: judge answered by %s in %d ms", provider.name, ms)
                return Verdict(to_bot, bot, confidence, provider.name, ms, attempts)
            ms = round((loop.time() - started) * 1000)
            logger.warning("cockpit: judge provider %s failed (%s) after %d ms", provider.name, code, ms)
            attempts.append({"provider": provider.name, "error": code})
        raise NoJudge("failed", attempts)


# Providers ------------------------------------------------------------------------------------


async def _post_decisions(url: str, headers: dict[str, str], body: dict[str, Any], timeout: float) -> Any:
    import aiohttp
    try:
        async with aiohttp.ClientSession(timeout=aiohttp.ClientTimeout(total=timeout)) as session:
            async with session.post(url, json=body, headers=headers) as resp:
                if resp.status != 200:
                    # 402 is a billed key out of credit. The body is not read: it may quote the input.
                    raise ProviderFailed(f"HTTP_{resp.status}")
                return await resp.json(content_type=None)
    except asyncio.TimeoutError as exc:
        raise ProviderFailed("TIMEOUT") from exc
    except aiohttp.ClientError as exc:
        raise ProviderFailed("UNREACHABLE") from exc
    except ValueError as exc:
        raise ProviderFailed("MALFORMED") from exc


class GeminiDecisions:
    """Google's Gemini Decisions API: ``POST {base}/decisions`` with the key in ``x-goog-api-key``,
    every question in one request (https://aistudio.google.com/docs/decisions-api, read 2026-12-13).
    The key is read from ``key_env`` at each call, and never logged."""

    def __init__(self, name: str, key_env: str, *, model: str = GEMINI_MODEL, base_url: str = GEMINI_URL,
                 environ: Mapping[str, str] = os.environ):
        self.name = name
        self.key_env = key_env
        self.model = model
        self.base_url = base_url.rstrip("/")
        self.environ = environ

    async def decide(self, evidence: str, questions: dict[str, Any], timeout: float) -> dict[str, Any]:
        key = self.environ.get(self.key_env)
        if not key:
            raise ProviderFailed("NO_CREDENTIAL")
        reply = await _post_decisions(f"{self.base_url}/decisions", {"x-goog-api-key": key},
                                      {"model": self.model, "input": evidence, "questions": questions}, timeout)
        answers = reply.get("answers") if isinstance(reply, dict) else None
        if not isinstance(answers, dict):
            raise ProviderFailed("MALFORMED")
        return answers


class OpenAIDecisions:
    """OpenAI's Decisions API: ``POST {base}/decisions``, a list of named questions in and a list of named
    answers out (https://developers.openai.com/api/docs/guides/decisions, read 2026-12-22). The key is the
    judge's own: never ``OPENAI_API_KEY``, which other tools use, nor live mode's, whose credit is capped."""

    def __init__(self, name: str = "openai", key_env: str = "COCKPIT_JUDGE_OPENAI_KEY", *,
                 model: str = OPENAI_MODEL, base_url: str = OPENAI_URL, environ: Mapping[str, str] = os.environ):
        self.name = name
        self.key_env = key_env
        self.model = model
        self.base_url = base_url.rstrip("/")
        self.environ = environ

    async def decide(self, evidence: str, questions: dict[str, Any], timeout: float) -> dict[str, Any]:
        key = self.environ.get(self.key_env)
        if not key:
            raise ProviderFailed("NO_CREDENTIAL")
        asked = []
        for name, question in questions.items():
            entry = {"type": "predicate", "name": name, "instructions": question["instructions"]}
            if question["type"] == "choice":
                entry["type"] = "choice"
                entry["choices"] = [{"value": value, "description": text}
                                    for value, text in question["criteria"].items()]
            asked.append(entry)
        reply = await _post_decisions(f"{self.base_url}/decisions", {"Authorization": f"Bearer {key}"},
                                      {"model": self.model, "input": evidence, "questions": asked}, timeout)
        answers = reply.get("answers") if isinstance(reply, dict) else None
        if not isinstance(answers, list):
            raise ProviderFailed("MALFORMED")
        # Into the shared shape. A refusal has neither field, so ``read_answers`` rejects it.
        return {a["name"]: {"noul": a.get("probability"), "choice": a.get("choice"), "confidence": a.get("confidence")}
                for a in answers if isinstance(a, dict) and isinstance(a.get("name"), str)}


class JevCli:
    """TypeSafe Jev through the ``jev`` CLI (the ``decide`` skill's references/jev.md): the evidence on
    stdin, the questions in a file, the answers in ``.data.answers``. Its launcher finds the
    OpenRouter credential itself, so this never holds a key."""

    def __init__(self, name: str = "jev", *, command: Optional[Sequence[str]] = None, model: str = JEV_MODEL):
        self.name = name
        self.command = list(command) if command else [os.path.expanduser("~/.local/bin/jev")]
        self.model = model

    async def decide(self, evidence: str, questions: dict[str, Any], timeout: float) -> dict[str, Any]:
        with tempfile.NamedTemporaryFile("w", suffix=".json", encoding="utf-8") as handle:
            json.dump(questions, handle)
            handle.flush()
            # Own a new group before the launcher can fork. Shield creation so cancellation cannot
            # discard the handle between spawning Jev and getting its process back from asyncio.
            launch = asyncio.create_task(asyncio.create_subprocess_exec(
                *self.command, "ask", "-", "--format", "json", "--full-output",
                "--questions-file", handle.name, "--model", self.model,
                stdin=asyncio.subprocess.PIPE, stdout=asyncio.subprocess.PIPE,
                stderr=asyncio.subprocess.DEVNULL, start_new_session=True))
            finished = False
            try:
                async with asyncio.timeout(timeout):
                    try:
                        proc = await asyncio.shield(launch)
                    except OSError as exc:
                        raise ProviderFailed("UNAVAILABLE") from exc
                    out, _ = await proc.communicate(evidence.encode("utf-8"))
                finished = True
            except asyncio.TimeoutError as exc:
                raise ProviderFailed("TIMEOUT") from exc
            finally:
                if not finished:
                    await asyncio.shield(_stop_jev(launch))
        try:
            envelope = json.loads(out)
        except ValueError as exc:
            raise ProviderFailed("MALFORMED") from exc
        if not isinstance(envelope, dict) or not envelope.get("ok"):
            failure = envelope.get("error") if isinstance(envelope, dict) else None
            code = failure.get("code") if isinstance(failure, dict) else None
            raise ProviderFailed(str(code) if isinstance(code, str) and code.isidentifier() else "PROVIDER_ERROR")
        answers = (envelope.get("data") or {}).get("answers")
        if not isinstance(answers, dict):
            raise ProviderFailed("MALFORMED")
        return answers


async def _stop_jev(launch: asyncio.Task[asyncio.subprocess.Process]) -> None:
    try:
        proc = await launch
    except OSError:
        return  # The launcher never started.
    # The new group's ID is the launcher's PID. The group can still have children even after
    # the launcher exits, so proc.returncode does not tell us whether there is work to stop.
    try:
        os.killpg(proc.pid, signal.SIGKILL)
    except ProcessLookupError:
        pass  # The whole group already exited.
    await proc.wait()


def _known() -> dict[str, Provider]:
    return {
        "gemini-paid": GeminiDecisions("gemini-paid", "GEMINI_API_KEY"),
        "jev": JevCli(),
        "openai": OpenAIDecisions(),
        "gemini-free": GeminiDecisions("gemini-free", "DECIDE_GEMINI_API_KEY"),
    }


# Providers that may train on what they are sent: real transcripts reach them only with an explicit yes.
TRAINS_ON_INPUT = frozenset({"gemini-free"})


def from_config(raw: Any, timeout: Any = None, allow_training: Any = False) -> tuple[JudgeChain, list[str]]:
    """The chain ``extra.judge_chain`` names, and what was refused. Absent or empty: off.
    ``gemini-free`` is refused unless ``allow_training`` (``extra.judge_allow_training_provider``)
    is exactly True: listed after the billed providers, it would get Burooj's real lines whenever
    they fail, and Google trains on what that key is sent."""
    problems: list[str] = []
    try:
        seconds = float(timeout) if timeout is not None else DEFAULT_TIMEOUT
    except (TypeError, ValueError):
        problems.append(f"judge_timeout must be a number of seconds, not {timeout!r}")
        seconds = DEFAULT_TIMEOUT
    if raw is None:
        return JudgeChain([], seconds), problems
    if not isinstance(raw, list):
        problems.append(f"judge_chain must be a list of provider names, e.g. [{', '.join(TICKET_ORDER)}]")
        return JudgeChain([], seconds), problems
    known = _known()
    chosen: list[Provider] = []
    for name in raw:
        if not isinstance(name, str) or name not in known:
            problems.append(f"judge_chain: unknown provider {name!r} (use {', '.join(TICKET_ORDER)})")
        elif any(p.name == name for p in chosen):
            problems.append(f"judge_chain: {name} is listed twice")
        elif name in TRAINS_ON_INPUT and allow_training is not True:
            problems.append(f"judge_chain: {name} trains on what it is sent, so it is left out; set "
                            "judge_allow_training_provider: true to let Burooj's real lines reach it")
        else:
            chosen.append(known[name])
    return JudgeChain(chosen, seconds), problems
