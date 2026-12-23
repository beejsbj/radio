"""Tests for Freefall-compatible decision question and answer types."""

from __future__ import annotations

import base64
import unittest

from radio_model_service.types import (
    MalformedDecision,
    Question,
    ValidationError,
    normalize_answers,
    parse_images,
    parse_questions,
)


class TestTypes(unittest.TestCase):
    def test_parse_all_three_kinds(self) -> None:
        raw = [
            {"name": "addressed_to_agent", "kind": "predicate", "instructions": "Is this for the phone?"},
            {
                "name": "target",
                "kind": "choice",
                "instructions": "Which app?",
                "options": ["clock", "notes"],
                "screen_derived": True,
            },
            {"name": "risk", "kind": "score", "instructions": "Risk level?", "levels": 5},
        ]
        qs = parse_questions(raw)
        self.assertEqual([q.name for q in qs], ["addressed_to_agent", "target", "risk"])
        self.assertEqual(qs[1].options, ("clock", "notes"))
        self.assertTrue(qs[1].screen_derived)
        self.assertTrue(qs[0].screen_derived)  # unsaid counts as screen content
        self.assertEqual(qs[2].levels, 5)

    def test_rejects_bad_questions(self) -> None:
        bad_cases = [
            [],
            [{"name": "bad name!", "kind": "predicate", "instructions": "x"}],
            [{"name": "q1", "kind": "unknown", "instructions": "x"}],
            [{"name": "q1", "kind": "choice", "instructions": "x", "options": ["only-one"]}],
            [{"name": "q1", "kind": "choice", "instructions": "x", "options": ["a", "a"]}],
            [{"name": "q1", "kind": "score", "instructions": "x", "levels": 1}],
            [{"name": "q1", "kind": "score", "instructions": "x", "levels": 11}],
            [{"name": "q1", "kind": "predicate", "instructions": "x"}, {"name": "q1", "kind": "predicate", "instructions": "y"}],
            [{"name": "q1", "kind": "predicate", "instructions": "x", "screen_derived": "yes"}],
        ]
        for case in bad_cases:
            with self.subTest(case=case):
                with self.assertRaises(ValidationError):
                    parse_questions(case)

    def test_normalize_answers_valid_and_single_refusal(self) -> None:
        qs = [
            Question(name="ok", kind="predicate", instructions="ok?"),
            Question(name="pick", kind="choice", instructions="pick?", options=("a", "b")),
            Question(name="risk", kind="score", instructions="risk?", levels=5),
        ]
        rows = [
            {"name": "ok", "type": "predicate", "probability": 0.75, "confidence": 0.9},
            {"name": "pick", "type": "refusal"},
            {"name": "risk", "type": "score", "score": 2.5},
        ]
        ans = normalize_answers(qs, rows, "fake", 12.3)
        self.assertEqual(ans[0].probability, 0.75)
        self.assertFalse(ans[0].refused)
        self.assertTrue(ans[1].refused)
        self.assertIsNone(ans[1].choice)
        self.assertEqual(ans[2].score, 2.5)
        self.assertEqual(ans[0].backend, "fake")

    def test_normalize_answers_rejects_malformed(self) -> None:
        q_pred = [Question(name="ok", kind="predicate", instructions="ok?")]
        q_choice = [Question(name="pick", kind="choice", instructions="pick?", options=("a", "b"))]
        q_score = [Question(name="risk", kind="score", instructions="risk?", levels=3)]
        with self.assertRaises(MalformedDecision):
            normalize_answers(q_pred, [], "fake", 1.0)
        with self.assertRaises(MalformedDecision):
            normalize_answers(q_pred, [{"name": "ok", "probability": 1.5}], "fake", 1.0)
        with self.assertRaises(MalformedDecision):
            normalize_answers(q_choice, [{"name": "pick", "choice": "c"}], "fake", 1.0)
        with self.assertRaises(MalformedDecision):
            normalize_answers(q_choice, [{"name": "pick", "choice": "a", "probabilities": {"a": 1.0}}], "fake", 1.0)
        with self.assertRaises(MalformedDecision):
            normalize_answers(q_score, [{"name": "risk", "score": 3.0}], "fake", 1.0)
        with self.assertRaises(MalformedDecision):
            normalize_answers(q_pred, [{"name": "ok", "probability": True}], "fake", 1.0)

    def test_parse_images(self) -> None:
        data = base64.b64encode(b"fake-image-bytes").decode("ascii")
        imgs = parse_images([{"data": data, "mime_type": "image/jpeg"}])
        self.assertEqual(len(imgs), 1)
        with self.assertRaises(ValidationError):
            parse_images([{"data": "!!!not-base64!!!", "mime_type": "image/jpeg"}])
        with self.assertRaises(ValidationError):
            parse_images([{"data": data, "mime_type": "application/octet-stream"}])


if __name__ == "__main__":
    unittest.main()
