# T-311 #44 round 6: name -> (old, new), one rule mutation each, applied to ReplyLengthRules.kt (docs/proof/T-311/round6.md).
M = {
 "N1-no-nt-suffix":        ('word.endsWith("n\'t") || word in NEGATIONS', 'word in NEGATIONS'),
 "N2-no-intensifiers":     ("return next in KEPT || (next in INTENSIFIERS && turn.words.getOrNull(i + KEEP.size + 1) in KEPT)", "return next in KEPT"),
 "N3-depth-beats-refusal": ("if (turn.words.any(::negation)) return JudgeAnswer.ReplyLength.Usual",
                            "if (turn.words.any(::negation) && turn.find(WAYS).isEmpty() && turn.find(VERBS).isEmpty()) return JudgeAnswer.ReplyLength.Usual"),
 "N4-no-negated-limits":   ("if (limits.any { (at, reach) -> !negated(turn, at, reach) })", "if (limits.isNotEmpty())"),
 "N5-keep-reach-4":        (".map { it to 2 }", ".map { it to 4 }"),
 "N6-name-reach-2":        ("map { it.first to 4 }", "map { it.first to 2 }"),
 "N7-negation-crosses-punctuation": ("(i - reach until i).any { turn.joined(it, i) && negation(turn.words[it]) }",
                                     "(i - reach until i).any { it >= 0 && negation(turn.words[it]) }"),
 "N8-refusal-before-limit": ("        if (limits.any { (at, reach) -> !negated(turn, at, reach) }) return JudgeAnswer.ReplyLength.Short\n        if (turn.words.any(::negation)) return JudgeAnswer.ReplyLength.Usual\n",
                             "        if (turn.words.any(::negation)) return JudgeAnswer.ReplyLength.Usual\n        if (limits.any { (at, reach) -> !negated(turn, at, reach) }) return JudgeAnswer.ReplyLength.Short\n"),
 "N9-verb-is-depth-beside-brevity": ("val depth = ways.any(::own)", "val depth = ways.any(::own) || verbs.any(::own)"),
 "N10-both-kinds-long":    ("            else -> JudgeAnswer.ReplyLength.Usual", "            depth -> JudgeAnswer.ReplyLength.Long\n            else -> JudgeAnswer.ReplyLength.Usual"),
 "N11-no-frames":          ("fun own(ask: Pair<Int, Int>) = !framed(turn, ask.first, ask.first + ask.second, asked)", "fun own(ask: Pair<Int, Int>) = true"),
 "N12-limits-framed":      ("        if (limits.any { (at, reach) -> !negated(turn, at, reach) })",
                            "        if (limits.any { (at, reach) -> !negated(turn, at, reach) && !task(turn, at) && !relayed(turn, at) })"),
}
