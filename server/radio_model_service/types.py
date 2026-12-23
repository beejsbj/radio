"""Decision question and answer types, following Freefall's src/freefall/decide/base.py.

Kept dependency-free so both the service and external callers share one simple contract.
"""

from __future__ import annotations

import base64
import binascii
import re
from dataclasses import asdict, dataclass
from typing import Any, Literal, Mapping, Sequence

QuestionKind = Literal["predicate", "choice", "score"]
ALLOWED_KINDS = ("predicate", "choice", "score")
ALLOWED_IMAGE_MIMES = ("image/jpeg", "image/png", "image/webp")
MAX_IMAGE_BYTES = 1_500_000
MAX_QUESTIONS = 64
MAX_OPTIONS = 64
MAX_TEXT_CHARS = 32_000

# Gemini Decisions API requires 1..64 of [A-Za-z0-9_-].
QUESTION_NAME_RE = re.compile(r"^[A-Za-z0-9_-]{1,64}$")


class ValidationError(ValueError):
    """Caller sent a malformed request. Message never echoes request content."""


class MalformedDecision(ValueError):
    """Provider answered, but with nothing usable. Message never echoes the body or URL."""


@dataclass(frozen=True)
class ImageInput:
    data: str  # base64-encoded image bytes
    mime_type: str = "image/jpeg"

    def to_dict(self) -> dict[str, str]:
        return {"data": self.data, "mime_type": self.mime_type}


@dataclass(frozen=True)
class Question:
    name: str
    kind: QuestionKind
    instructions: str
    options: tuple[str, ...] | None = None  # for choice
    levels: int | None = None  # for score (2..10)
    screen_derived: bool = True  # The client must say False before a question may reach the free tier

    def to_dict(self) -> dict[str, Any]:
        return {
            "name": self.name,
            "kind": self.kind,
            "instructions": self.instructions,
            "options": list(self.options) if self.options is not None else None,
            "levels": self.levels,
            "screen_derived": self.screen_derived,
        }


@dataclass(frozen=True)
class Answer:
    name: str
    kind: str
    probability: float | None = None  # predicate
    choice: str | None = None  # choice
    probabilities: dict[str, float] | None = None
    score: float | None = None  # score (0 .. levels-1; may be fractional)
    latency_ms: float = 0.0
    backend: str = ""
    confidence: float | None = None
    refused: bool = False
    refusal_reason: str | None = None

    def to_dict(self) -> dict[str, Any]:
        return asdict(self)


def validate_questions(questions: Sequence[Question]) -> None:
    if not questions:
        raise ValidationError("questions must be a non-empty list")
    if len(questions) > MAX_QUESTIONS:
        raise ValidationError(f"at most {MAX_QUESTIONS} questions per request")
    seen: set[str] = set()
    for q in questions:
        if not isinstance(q.name, str) or not QUESTION_NAME_RE.fullmatch(q.name):
            raise ValidationError("question name must be 1 to 64 of A-Z, a-z, 0-9, _ or -")
        if q.name in seen:
            raise ValidationError("duplicate question name")
        seen.add(q.name)
        if q.kind not in ALLOWED_KINDS:
            raise ValidationError("question kind must be predicate, choice or score")
        if not isinstance(q.instructions, str) or not q.instructions.strip():
            raise ValidationError("question instructions must be non-empty")
        if len(q.instructions) > MAX_TEXT_CHARS:
            raise ValidationError("question instructions exceed size limit")
        if type(q.screen_derived) is not bool:
            raise ValidationError("screen_derived must be a boolean")
        if q.kind == "choice":
            if not q.options or len(q.options) < 2:
                raise ValidationError("choice question needs at least two distinct options")
            if len(q.options) > MAX_OPTIONS:
                raise ValidationError(f"choice question supports at most {MAX_OPTIONS} options")
            if any(not isinstance(o, str) or not o.strip() for o in q.options):
                raise ValidationError("choice options must be non-empty strings")
            if len(set(q.options)) != len(q.options):
                raise ValidationError("choice options must be distinct")
        elif q.kind == "score":
            if q.levels is not None and (type(q.levels) is not int or not 2 <= q.levels <= 10):
                raise ValidationError("score levels must be an integer between 2 and 10")


def parse_questions(raw: Any) -> list[Question]:
    if not isinstance(raw, list):
        raise ValidationError("questions must be a list")
    questions: list[Question] = []
    for item in raw:
        if not isinstance(item, Mapping):
            raise ValidationError("each question must be an object")
        name = item.get("name")
        kind = item.get("kind")
        instructions = item.get("instructions")
        options_raw = item.get("options")
        levels = item.get("levels")
        screen_derived = item.get("screen_derived", True)
        if type(screen_derived) is not bool:
            raise ValidationError("screen_derived must be a boolean")
        if kind == "choice":
            if not isinstance(options_raw, list) or not all(isinstance(o, str) for o in options_raw):
                raise ValidationError("choice question options must be a list of strings")
            options: tuple[str, ...] | None = tuple(options_raw)
        else:
            options = None
        if not isinstance(name, str) or not isinstance(kind, str) or not isinstance(instructions, str):
            raise ValidationError("question requires string name, kind and instructions")
        questions.append(
            Question(
                name=name,
                kind=kind,  # type: ignore[arg-type]
                instructions=instructions,
                options=options,
                levels=levels if kind == "score" else None,
                screen_derived=screen_derived,
            )
        )
    validate_questions(questions)
    return questions


def parse_images(raw: Any) -> list[ImageInput]:
    if raw is None:
        return []
    if not isinstance(raw, list):
        raise ValidationError("images must be a list")
    if len(raw) > 4:
        raise ValidationError("at most 4 images per request")
    out: list[ImageInput] = []
    for item in raw:
        if not isinstance(item, Mapping):
            raise ValidationError("each image must be an object")
        data = item.get("data")
        mime = item.get("mime_type", "image/jpeg")
        if not isinstance(data, str) or not data.strip():
            raise ValidationError("image data must be a base64 string")
        if mime not in ALLOWED_IMAGE_MIMES:
            raise ValidationError("unsupported image mime_type")
        try:
            decoded = base64.b64decode(data, validate=True)
        except (binascii.Error, ValueError):
            raise ValidationError("image data must be valid base64") from None
        if len(decoded) > MAX_IMAGE_BYTES:
            raise ValidationError("image exceeds size limit")
        out.append(ImageInput(data=data.strip(), mime_type=mime))
    return out


def validate_number(value: Any, maximum: float = 1.0) -> float:
    if type(value) not in (int, float) or not (0.0 <= float(value) <= maximum):
        raise MalformedDecision("numeric answer value out of range")
    return float(value)


def is_refusal_row(row: Mapping[str, Any]) -> bool:
    """True when one answer entry represents a provider refusal rather than malformed output."""
    if row.get("refused") is True:
        return True
    if row.get("type") == "refusal" or row.get("status") == "refused":
        return True
    if isinstance(row.get("refusal"), (str, dict)) and row.get("refusal"):
        return True
    return False


def normalize_answers(
    questions: Sequence[Question],
    rows: Any,
    backend: str,
    latency_ms: float,
) -> list[Answer]:
    """Validate and normalize answer rows into Freefall-compatible Answer objects.

    A single refused answer is preserved with ``refused=True`` so it does not fail the batch.
    """
    if not isinstance(rows, (list, tuple)):
        raise MalformedDecision("decision answers must be a list")
    if any(not isinstance(row, Mapping) or not isinstance(row.get("name"), str) for row in rows):
        raise MalformedDecision("invalid decision answer row")
    by_name = {row["name"]: row for row in rows}
    if len(rows) != len(questions) or set(by_name) != {q.name for q in questions}:
        raise MalformedDecision("incomplete or duplicate decision answers")
    result: list[Answer] = []
    for q in questions:
        row = by_name[q.name]
        if is_refusal_row(row):
            result.append(
                Answer(
                    name=q.name,
                    kind=q.kind,
                    latency_ms=latency_ms,
                    backend=backend,
                    refused=True,
                    refusal_reason="refused",
                )
            )
            continue

        row_kind = row.get("type", q.kind)
        if row_kind != q.kind:
            raise MalformedDecision("answer type mismatch")
        probability: float | None = None
        choice: str | None = None
        score: float | None = None
        probabilities: dict[str, float] | None = None
        confidence: float | None = None

        if q.kind == "predicate":
            if "probability" not in row:
                raise MalformedDecision("missing probability")
            probability = validate_number(row["probability"])
        elif q.kind == "choice":
            if "choice" not in row or not q.options:
                raise MalformedDecision("missing choice")
            raw_choice = row["choice"]
            if not isinstance(raw_choice, str) or raw_choice not in q.options:
                raise MalformedDecision("unknown choice option")
            choice = raw_choice
        else:
            if "score" not in row:
                raise MalformedDecision("missing score")
            max_level = (q.levels or 5) - 1
            score = validate_number(row["score"], float(max_level))

        raw_probs = row.get("probabilities")
        if raw_probs is not None:
            if isinstance(raw_probs, list):
                try:
                    raw_probs = {str(p["value"]): p["probability"] for p in raw_probs}
                except (KeyError, TypeError):
                    raise MalformedDecision("invalid probabilities list") from None
            if not isinstance(raw_probs, Mapping):
                raise MalformedDecision("invalid probabilities mapping")
            if q.kind == "choice" and q.options and set(raw_probs) != set(q.options):
                raise MalformedDecision("choice probabilities do not match options")
            probabilities = {str(k): validate_number(v) for k, v in raw_probs.items()}

        if row.get("confidence") is not None:
            confidence = validate_number(row["confidence"])

        result.append(
            Answer(
                name=q.name,
                kind=q.kind,
                probability=probability,
                choice=choice,
                probabilities=probabilities,
                score=score,
                latency_ms=latency_ms,
                backend=backend,
                confidence=confidence,
            )
        )
    return result


def score_levels(q: Question) -> list[str]:
    count = q.levels or 5
    return [f"Level {i} on a scale from 0 to {count - 1}" for i in range(count)]
