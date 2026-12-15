# T-311 #44 round 7: name -> (old, new), one rule mutation each, applied to ReplyLengthRules.kt (docs/proof/T-311/round7.md).
M = {
 "S1-bare-verbs-are-depth": ("val depth = turn.find(DEPTH).any { !framed(turn, it) }",
                             "val depth = turn.find(DEPTH + listOf(words(\"explain\"), words(\"walk me through\"))).any { !framed(turn, it) }"),
 "S2-no-veto":              ("depth && !vetoed(turn) -> JudgeAnswer.ReplyLength.Long", "depth -> JudgeAnswer.ReplyLength.Long"),
 "S3-no-wont-cant":         ('"dont", "doesnt", "didnt", "wont", "cant", "isnt",', '"dont", "doesnt", "didnt", "isnt",'),
 "S4-no-just-the":          (" || turn.find(listOf(words(\"just the\"))).isNotEmpty()", ""),
 "S5-keep-window-2":        ("(i + 1..i + 4).any { turn.joined(it, i) && turn.words[it] in KEPT }", "(i + 1..i + 2).any { turn.joined(it, i) && turn.words[it] in KEPT }"),
 "S6-only-curly-apostrophe": ("Regex(\"[’‘`´]\")", "Regex(\"[’]\")"),
 "S7-relay-window-4":       ("        (0 until at).any { k ->\n            turn.joined(k, at) && turn.words[k] in RELAY",
                             "        (maxOf(0, at - 4) until at).any { k ->\n            turn.joined(k, at) && turn.words[k] in RELAY"),
 "N3-depth-beats-refusal":  ("if (turn.words.any(::negation)) return JudgeAnswer.ReplyLength.Usual",
                             "if (turn.words.any(::negation) && turn.find(DEPTH).isEmpty()) return JudgeAnswer.ReplyLength.Usual"),
 "N4-no-negated-limits":    ("if (limits.any { (at, reach) -> !negated(turn, at, reach) })", "if (limits.isNotEmpty())"),
 "N8-refusal-before-limit": ("        if (limits.any { (at, reach) -> !negated(turn, at, reach) }) return JudgeAnswer.ReplyLength.Short\n        if (turn.words.any(::negation)) return JudgeAnswer.ReplyLength.Usual\n",
                             "        if (turn.words.any(::negation)) return JudgeAnswer.ReplyLength.Usual\n        if (limits.any { (at, reach) -> !negated(turn, at, reach) }) return JudgeAnswer.ReplyLength.Short\n"),
 "N11-no-frames":           ("val depth = turn.find(DEPTH).any { !framed(turn, it) }", "val depth = turn.find(DEPTH).isNotEmpty()"),
}
