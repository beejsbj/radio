# name -> (old, new): one rule mutation each, applied to ReplyLengthRules.kt
M = {
 "M1-reach":        ("reach = refused\n", "reach = false\n"),
 "M2-consumption":  ("i += phrase.size\n", "i += 1\n"),
 "M3-correction-ends-reach": ("if (said[i] in REACH_ENDS || CORRECTIONS.any { starts(said, i, it) }) reach = false", "if (said[i] in REACH_ENDS) reach = false"),
 "M4-spare":        ('"skip", "spare", "stop")', '"skip", "stop")'),
 "M5-skip":         ('"never", "skip", "spare"', '"never", "spare"'),
 "M6-never":        ('"without", "never", "skip"', '"without", "skip"'),
 "M7-stop":         ('"spare", "stop")', '"spare")'),
 "M8-partly-off":   ("partly(kept, clauses, asks) -> JudgeAnswer.ReplyLength.Long", "false && partly(kept, clauses, asks) -> JudgeAnswer.ReplyLength.Long"),
 "M9-own-words":    ("if (short.any { !ownWords(part[it.at]) }) return false", ""),
 "M10-way-not-verb":("ask.phrase !in LONG_VERBS && ", ""),
 "M11-other-part":  (" && short.none { part[it.at] == part[ask.at] }", ""),
}
