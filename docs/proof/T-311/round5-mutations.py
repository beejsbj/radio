# T-311 #44 round 5: name -> (old, new), one rule mutation each, applied to ReplyLengthRules.kt.
M = {
 "R1-no-neutralising":   ("if (refusal(said, i)) refusing = true", ""),
 "R2-no-doesnt":         ('"don\'t", "dont", "doesn\'t", "doesnt",', '"don\'t", "dont", "doesnt",'),
 "R3-no-whole-turn":     ("kept.any { it.phrase in WHOLE_TURN } -> JudgeAnswer.ReplyLength.Short", "false -> JudgeAnswer.ReplyLength.Short"),
 "R4-parts-dont-end-refusal": ("if (said[i] in PART_BREAKS || CORRECTIONS.any { starts(said, i, it) }) refusing = false", "if (CORRECTIONS.any { starts(said, i, it) }) refusing = false"),
 "R5-corrections-dont-end-refusal": ("if (said[i] in PART_BREAKS || CORRECTIONS.any { starts(said, i, it) }) refusing = false", "if (said[i] in PART_BREAKS) refusing = false"),
 "R6-refused-cancels-nothing": ("if (ask.refused) kept.removeAll { it.kind == ask.kind } else kept += ask", "if (!ask.refused) kept += ask"),
 "R7-bare-no-refuses":   ("return LONG_VERBS.none { starts(said, j, it) }", "return true"),
 "M2-consumption":       ("i += phrase.size\n", "i += 1\n"),
 "M8-partly-off":        ("partly(kept, clauses, asks) -> JudgeAnswer.ReplyLength.Long", "false && partly(kept, clauses, asks) -> JudgeAnswer.ReplyLength.Long"),
 "M9-own-words":         ("if (short.any { !ownWords(part[it.at]) }) return false", ""),
 "M10-way-not-verb":     ("ask.phrase !in LONG_VERBS && ", ""),
 "M11-other-part":       (" && short.none { part[it.at] == part[ask.at] }", ""),
}
