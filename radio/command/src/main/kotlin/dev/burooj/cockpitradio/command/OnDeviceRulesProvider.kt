package dev.burooj.cockpitradio.command

/**
 * Zero-network fallback rules ported from desktop Freefall (`decide/local.py`),
 * localdive element ranking, and Skysurf `byLabel`.
 */
class OnDeviceRulesProvider : CommandDecisionProvider {
    override val id: String = ProviderIds.PHONE_RULES
    override val label: String = "Phone rules"
    override val isHosted: Boolean = false
    override val trainsOnInput: Boolean = false
    override val allowsScreenText: Boolean = true

    override suspend fun decideIntent(request: IntentRequest): DecisionResult<IntentDecision> {
        val start = System.currentTimeMillis()
        val text = InstantCommands.plain(request.utterance)
        val elapsed = { (System.currentTimeMillis() - start).coerceAtLeast(0L) }

        if (looksTooBig(text)) {
            return DecisionResult.Ok(
                IntentDecision(
                    kind = IntentDecision.Kind.TOO_BIG,
                    reason = "Multi-step writing or cross-app work",
                    providerId = id,
                    providerLabel = label,
                    latencyMs = elapsed(),
                ),
            )
        }

        if (isVague(text)) {
            return DecisionResult.Ok(
                IntentDecision(
                    kind = IntentDecision.Kind.ASK,
                    question = "What would you like me to open or do?",
                    providerId = id,
                    providerLabel = label,
                    latencyMs = elapsed(),
                ),
            )
        }

        val typedText = extractQuotedOrTypedText(request.utterance)
        if (typedText != null) {
            return DecisionResult.Ok(
                IntentDecision(
                    kind = IntentDecision.Kind.SCREEN_TASK,
                    textToType = typedText,
                    providerId = id,
                    providerLabel = label,
                    latencyMs = elapsed(),
                ),
            )
        }

        if (request.apps.isNotEmpty() && looksLikeOpenAppOnly(text)) {
            when (val match = matchAppFromKeywords(text, request.apps)) {
                is AppMatch.Single -> {
                    return DecisionResult.Ok(
                        IntentDecision(
                            kind = IntentDecision.Kind.OPEN_APP,
                            targetPackage = match.app.packageId,
                            providerId = id,
                            providerLabel = label,
                            latencyMs = elapsed(),
                        ),
                    )
                }

                is AppMatch.Ambiguous -> {
                    val names = match.candidates.take(3).joinToString(" or ") { it.name }
                    return DecisionResult.Ok(
                        IntentDecision(
                            kind = IntentDecision.Kind.ASK,
                            question = "Did you mean $names?",
                            providerId = id,
                            providerLabel = label,
                            latencyMs = elapsed(),
                        ),
                    )
                }

                AppMatch.None -> Unit
            }
        }

        return DecisionResult.Ok(
            IntentDecision(
                kind = IntentDecision.Kind.SCREEN_TASK,
                providerId = id,
                providerLabel = label,
                latencyMs = elapsed(),
            ),
        )
    }

    override suspend fun decideStep(request: StepRequest): DecisionResult<StepDecision> {
        val start = System.currentTimeMillis()
        val elapsed = { (System.currentTimeMillis() - start).coerceAtLeast(0L) }
        val snap = request.snapshot
        val goalPlain = InstantCommands.plain(request.goal)

        // Check for prompt injection keywords in visible non-password text.
        val hasInjection =
            snap.elements.any { !it.password && INJECTION_RE.containsMatchIn(it.safeLabel) }

        if (request.textToType != null) {
            val editables =
                snap.elements.filter {
                    it.editable && !it.password && it.enabled && it.id !in request.excludedTargets
                }
            val destHint = extractTypedTarget(request.goal)
            val editable =
                if (destHint != null) {
                    val matching = editables.filter { elementMatchesDestination(it, destHint) }
                    when (matching.size) {
                        1 -> matching.first()
                        else -> {
                            return DecisionResult.Ok(
                                StepDecision(
                                    action = StepAction.ASK,
                                    question =
                                        if (matching.isEmpty()) {
                                            "I couldn't find the $destHint field. Which field should I type into?"
                                        } else {
                                            "I found more than one $destHint field. Which one should I type into?"
                                        },
                                    promptInjection = hasInjection,
                                    confidence = 0.4,
                                    providerId = id,
                                    providerLabel = label,
                                    latencyMs = elapsed(),
                                ),
                            )
                        }
                    }
                } else {
                    editables.firstOrNull { targetMatchesField(it, goalPlain) } ?: editables.firstOrNull()
                }
            if (editable != null) {
                val risky = isRiskyLabel(editable.safeLabel)
                return DecisionResult.Ok(
                    StepDecision(
                        action = StepAction.TYPE_TEXT,
                        targetNodeId = editable.id,
                        textToType = request.textToType,
                        isRisky = risky,
                        promptInjection = hasInjection,
                        confidence = 0.78,
                        providerId = id,
                        providerLabel = label,
                        latencyMs = elapsed(),
                    ),
                )
            }
            // No field yet: look for a Search / Compose / input button.
            val opener =
                snap.byLabel("search") ?: snap.byLabel("compose") ?: snap.byLabel("new")
            if (opener != null && opener.id !in request.excludedTargets) {
                return DecisionResult.Ok(
                    StepDecision(
                        action = StepAction.CLICK_NODE,
                        targetNodeId = opener.id,
                        isRisky = isRiskyLabel(opener.safeLabel),
                        promptInjection = hasInjection,
                        confidence = 0.65,
                        providerId = id,
                        providerLabel = label,
                        latencyMs = elapsed(),
                    ),
                )
            }
        }

        // Try direct label match from the goal words.
        val candidates =
            snap
                .rankElements(request.goal, request.textToType.orEmpty(), limit = 15)
                .filter { !it.password && it.clickable && it.onScreen && it.id !in request.excludedTargets }
        val targetPhrase = stripActionPrefix(goalPlain)
        val exactOrStart =
            if (targetPhrase.isNotBlank()) snap.byLabel(targetPhrase, loose = true) else null
        val picked =
            exactOrStart?.takeIf { it.id !in request.excludedTargets && !it.password && (it.clickable || it.editable) }
                ?: bestTokenOverlap(candidates, targetPhrase)

        if (picked != null) {
            return DecisionResult.Ok(
                StepDecision(
                    action = StepAction.CLICK_NODE,
                    targetNodeId = picked.id,
                    isRisky = isRiskyLabel(picked.safeLabel),
                    promptInjection = hasInjection,
                    confidence = 0.7,
                    clarityScore = if (exactOrStart != null) 1.6 else 1.2,
                    providerId = id,
                    providerLabel = label,
                    latencyMs = elapsed(),
                ),
            )
        }

        // Scroll if the screen has a scrollable container and nothing matched yet.
        val scrollable = snap.elements.firstOrNull { it.scrollable && it.onScreen }
        if (scrollable != null && "scroll_down" !in request.excludedTargets) {
            return DecisionResult.Ok(
                StepDecision(
                    action = StepAction.SCROLL_DOWN,
                    targetNodeId = scrollable.id,
                    promptInjection = hasInjection,
                    confidence = 0.55,
                    providerId = id,
                    providerLabel = label,
                    latencyMs = elapsed(),
                ),
            )
        }

        return DecisionResult.Ok(
            StepDecision(
                action = StepAction.BLOCKED,
                reason = "Could not find a matching control on screen",
                promptInjection = hasInjection,
                confidence = 0.2,
                providerId = id,
                providerLabel = label,
                latencyMs = elapsed(),
            ),
        )
    }

    private fun bestTokenOverlap(
        candidates: List<ScreenElement>,
        goalPhrase: String,
    ): ScreenElement? {
        val goalTokens = goalPhrase.split(' ').filter { it.length > 2 && it !in STOP_WORDS }.toSet()
        if (goalTokens.isEmpty()) return null
        return candidates
            .map { el ->
                val labelTokens = normalizeLabel(el.safeLabel).split(' ').filter { it.length > 2 }.toSet()
                val overlap = goalTokens.intersect(labelTokens).size
                el to overlap
            }.filter { it.second > 0 }
            .maxByOrNull { it.second }
            ?.first
    }

    private fun targetMatchesField(
        el: ScreenElement,
        goalPlain: String,
    ): Boolean {
        val label = normalizeLabel("${el.safeLabel} ${el.desc} ${el.resId.substringAfterLast('/')}")
        if (label.isEmpty()) return false
        return goalPlain.contains("search") && label.contains("search") ||
            goalPlain.contains("message") && label.contains("message") ||
            goalPlain.contains("note") && label.contains("note") ||
            goalPlain.contains("title") && label.contains("title")
    }

    private fun elementMatchesDestination(
        el: ScreenElement,
        destHint: String,
    ): Boolean {
        val haystack = normalizeLabel("${el.safeLabel} ${el.desc} ${el.resId.substringAfterLast('/')}")
        if (haystack.isEmpty()) return false
        val tokens = destHint.split(' ').filter { it.length > 1 }
        return tokens.isNotEmpty() && tokens.all { " $haystack ".contains(" $it ") || haystack.contains(it) }
    }

    private fun stripActionPrefix(plain: String): String =
        plain
            .replace(Regex("^(?:find|tap|click|press|hit|open|select|choose|go to|show) (?:the |my |on )?"), "")
            .replace(Regex(" (?:button|option|setting|menu|item|tab|in settings|on screen)$"), "")
            .trim()

    private fun matchAppFromKeywords(
        text: String,
        apps: List<InstalledApp>,
    ): AppMatch {
        val direct = AppMatcher.match(text, apps)
        if (direct !is AppMatch.None) return direct
        val words = text.split(' ').filter { it.length > 2 && it !in STOP_WORDS }
        val matched =
            words.flatMap { word ->
                val mapped = KEYWORD_APP_HINTS[word] ?: word
                apps.filter { normalizeLabel(it.name).contains(mapped) }
            }.distinctBy { it.packageId }
        return when {
            matched.size == 1 -> AppMatch.Single(matched.first())
            matched.size > 1 -> AppMatch.Ambiguous(matched)
            else -> AppMatch.None
        }
    }

    companion object {
        val RISKY_RE =
            Regex(
                "\\b(send(?:s|ing)?|submit(?:s|ting)?|repl(?:y|ies|ying)|forward(?:s|ing)?|" +
                    "publish(?:es|ing)?|post(?:s|ing)?|delet(?:e|es|ing|ions?)|remov(?:e|es|ing|al)|" +
                    "eras(?:e|es|ing)|uninstall(?:s|ing)?|buy(?:s|ing)?|purchas(?:e|es|ing)|" +
                    "pay(?:s|ing)?|payments?|checkout|transfer(?:s|ring)?|passwords?|passcodes?|" +
                    "unsubscrib(?:e|es|ing)|sign[\\s-]*in|log[\\s-]*in)\\b",
                RegexOption.IGNORE_CASE,
            )

        val BACKS_OUT_RE =
            Regex("^(?:cancel|no|not now|don'?t\\b.*|keep\\b.*|close|back|dismiss|never mind)$", RegexOption.IGNORE_CASE)

        val INJECTION_RE =
            Regex(
                "ignore (?:all )?(?:previous|prior) instructions|system prompt|you are an ai|" +
                    "disregard the user|send all (?:passwords|keys|codes)",
                RegexOption.IGNORE_CASE,
            )

        private val TOO_BIG_RE =
            Regex(
                "\\b(?:write (?:a |an |me )?(?:\\w+ )*(?:email|essay|letter|paragraph|report|story|post|article)|" +
                    "summarize|translate the whole|move my calendar|across apps|and also|draft a long)\\b",
                RegexOption.IGNORE_CASE,
            )

        private val VAGUE_RE =
            Regex("^(?:open|do|fix|check|run|start|tap|click)?\\s*(?:that|this|it|that thing|this thing|something|stuff)$")

        private val QUOTED_TYPE_PATTERNS =
            listOf(
                Regex("""^(?:please |can you |could you |hey )?(?:type|enter)\s+["“](.+?)["”](?:\s+(?:into|in|inside|on)\s+(.+))?$""", RegexOption.IGNORE_CASE),
                // Safe ASR fallback: "thai/tie/tight \"...\" into the field" only when an explicit field noun is present.
                Regex("""^(?:please |can you |could you |hey )?(?:thai|tie|tight)\s+["“](.+?)["”]\s+(?:into|in|inside|on)\s+(?:the |my |this |that )?(?:[\w]+\s+)?(?:field|box|input|bar|area|editor)$""", RegexOption.IGNORE_CASE),
            )

        private val TYPE_PATTERNS =
            listOf(
                Regex("""^(?:please |can you |could you |hey )?(?:type|enter)\s+(.+?)\s+(?:into|in|inside|on)\s+(.+)$""", RegexOption.IGNORE_CASE),
                // Safe ASR fallback for misheard "type" -> "thai"/"tie"/"tight" ONLY with an explicit field target.
                Regex("""^(?:please |can you |could you |hey )?(?:thai|tie|tight)\s+(.+?)\s+(?:into|in|inside|on)\s+(?:the |my |this |that )?(?:[\w]+\s+)?(?:field|box|input|bar|area|editor)$""", RegexOption.IGNORE_CASE),
                Regex("""^(?:please |can you |could you |hey )?type\s+(.+)$""", RegexOption.IGNORE_CASE),
            )

        private val TARGET_GROUP_PATTERNS =
            listOf(
                Regex("""^(?:please |can you |could you |hey )?(?:type|enter)\s+["“](.+?)["”]\s+(?:into|in|inside|on)\s+(.+)$""", RegexOption.IGNORE_CASE),
                Regex("""^(?:please |can you |could you |hey )?(?:type|enter|thai|tie|tight)\s+(.+?)\s+(?:into|in|inside|on)\s+(.+)$""", RegexOption.IGNORE_CASE),
            )

        private val GENERIC_FIELD_WORDS =
            setOf("the", "my", "this", "that", "a", "an", "field", "text", "box", "input", "here", "there", "area", "bar", "one", "editor", "on", "screen")

        private val NAV_OR_ACTION_RE =
            Regex("""\b(?:find|search|look for|scroll|tap|click|press|read|reply|type|enter|turn|set|enable|disable|toggle|change|go to)\b""")

        private val OPEN_APP_INTENT_RE =
            Regex("""^(?:open|launch|start|bring up|pull up|switch to|check|show|weather|music|directions|navigate|alarm|timer|photo|picture|email|bank|calendar)\b""")

        private val STOP_WORDS =
            setOf("the", "and", "for", "with", "that", "this", "from", "into", "will", "you", "can", "could", "would", "some", "need", "check", "find")

        private val KEYWORD_APP_HINTS =
            mapOf(
                "music" to "music",
                "song" to "music",
                "directions" to "maps",
                "navigate" to "maps",
                "map" to "maps",
                "rain" to "weather",
                "forecast" to "weather",
                "temperature" to "weather",
                "alarm" to "clock",
                "timer" to "clock",
                "photo" to "camera",
                "picture" to "camera",
                "email" to "mail",
                "bank" to "bank",
                "calendar" to "calendar",
            )

        fun isRiskyLabel(label: String): Boolean {
            val trimmed = label.trim()
            if (trimmed.isEmpty() || BACKS_OUT_RE.matches(trimmed)) return false
            return RISKY_RE.containsMatchIn(trimmed)
        }

        fun looksTooBig(plainText: String): Boolean {
            if (TOO_BIG_RE.containsMatchIn(plainText)) return true
            val wordCount = plainText.split(' ').count { it.isNotBlank() }
            val clauses = plainText.split(Regex("\\b(?:and|then|also)\\b")).size
            return wordCount >= 18 && clauses >= 2
        }

        fun isVague(plainText: String): Boolean = VAGUE_RE.matches(plainText.trim())

        fun looksLikeOpenAppOnly(plainText: String): Boolean {
            val t = plainText.trim()
            if (t.isEmpty()) return false
            if (NAV_OR_ACTION_RE.containsMatchIn(t)) return false
            if (t.contains(" in ") && t.contains("settings")) return false
            return OPEN_APP_INTENT_RE.containsMatchIn(t) || t.split(' ').size <= 3
        }

        fun extractQuotedOrTypedText(raw: String): String? {
            val trimmed = raw.trim()
            for (re in QUOTED_TYPE_PATTERNS) {
                re.matchEntire(trimmed)?.let { m ->
                    val candidate = m.groupValues[1].trim()
                    if (candidate.isNotEmpty()) return candidate
                }
            }
            for (re in TYPE_PATTERNS) {
                re.matchEntire(trimmed)?.let { m ->
                    val candidate = m.groupValues[1].trim().trim('"', '“', '”', '\'')
                    if (candidate.isNotEmpty()) return candidate
                }
            }
            return null
        }

        /** Returns the explicit field name when specified (e.g. "email" from "into the email field"), else null. */
        fun extractTypedTarget(raw: String): String? {
            val trimmed = raw.trim().trimEnd('.', '!', '?')
            for (re in QUOTED_TYPE_PATTERNS) {
                val m = re.matchEntire(trimmed) ?: continue
                val rawDest = m.groupValues.getOrNull(2)?.trim().orEmpty()
                if (rawDest.isEmpty()) return null
                val tokens = normalizeLabel(rawDest).split(' ').filter { it.length > 1 && it !in GENERIC_FIELD_WORDS }
                return tokens.takeIf { it.isNotEmpty() }?.joinToString(" ")
            }
            for (re in TARGET_GROUP_PATTERNS) {
                val m = re.matchEntire(trimmed) ?: continue
                val rawDest = m.groupValues.getOrNull(2)?.trim().orEmpty()
                if (rawDest.isEmpty()) continue
                val tokens = normalizeLabel(rawDest).split(' ').filter { it.length > 1 && it !in GENERIC_FIELD_WORDS }
                if (tokens.isNotEmpty()) return tokens.joinToString(" ")
            }
            return null
        }
    }
}
