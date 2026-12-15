# T-311 #44 round 8: name -> [(old, new), ...], one rule mutation each, applied to ReplyLengthRules.kt
# (docs/proof/T-311/round8.md). Each old text occurs once.
M = {
 "R1-no-asking-verb":       [("return if (verb == null) null else if (asker == at) at else verb",
                              "return if (asker == at || verb == null) at else verb")],
 "R2-no-cannot":            [('"too", "cannot", "nay",', '"too", "nay",')],
 "R3-no-texting":           [(" && !texted(turn, at) && !texted(turn, it)", "")],
 "R4-no-subjects":          [(" && !(turn.joined(v - 1, v) && turn.words[v - 1] in SUBJECTS)", "")],
 "R5-asking-any-clause":    [("turn.joined(v, asker) && turn.words[v] in ASKING", "turn.words[v] in ASKING")],
 "R6-asking-after-too":     [("val verb = (0 until at).lastOrNull { v ->", "val verb = turn.words.indices.lastOrNull { v ->")],
 "R8-no-lone-clause":       [("val alone = turn.words.indices.all", "val alone = false && turn.words.indices.all")],
 "R9-frames-only-at-depth": [("asked(turn, at, DEPTH)?.let { !framed(turn, at) && !framed(turn, it) }", "asked(turn, at, DEPTH)?.let { !framed(turn, at) }")],
 "R7-no-nobody":            [('"neither",\n        "nobody",', '"neither",')],
 "S2-no-veto":              [("depth && !vetoed(turn) -> JudgeAnswer.ReplyLength.Long", "depth -> JudgeAnswer.ReplyLength.Long")],
 "N3-depth-beats-refusal":  [("if (turn.words.any(::negation)) return JudgeAnswer.ReplyLength.Usual",
                              "if (turn.words.any(::negation) && turn.find(DEPTH).isEmpty()) return JudgeAnswer.ReplyLength.Usual")],
 "N4-no-negated-limits":    [("if (limits.any { (at, reach) -> !negated(turn, at, reach) })", "if (limits.isNotEmpty())")],
 "N11-no-frames":           [("asked(turn, at, DEPTH)?.let { !framed(turn, at) && !framed(turn, it) }", "asked(turn, at, DEPTH)?.let { true }"),
                             ("asked(turn, at, LONG_NAMES)?.let { !framed(turn, at) && !framed(turn, it) && ", "asked(turn, at, LONG_NAMES)?.let { ")],
}
