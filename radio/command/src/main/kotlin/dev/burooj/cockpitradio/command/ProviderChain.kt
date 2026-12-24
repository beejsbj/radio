package dev.burooj.cockpitradio.command

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Walks decision providers in order:
 *   paid hosted (`gemini-paid`, `jev`, `openai-decisions`, `typesafe-direct`)
 *   -> local Mac (`local-ollama`)
 *   -> Google free tier (`gemini-free`, words only!)
 *   -> phone's own rules (`phone-rules`)
 *
 * Fixes:
 * - A9: whole model service cools down together for 60 s on OFFLINE; NO_KEY/NO_CREDIT cool down 5 min.
 * - A10: `activeModel` starts as `"Phone rules"` and only names a hosted/local model after it has
 *   actually answered OR `GET /v1/providers` reported it `"ready"`.
 */
class ProviderChain(
    private val providers: List<CommandDecisionProvider>,
    private val configProvider: () -> CommandConfig,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val httpClient: OkHttpClient = defaultProbeClient(),
) {
    private val json = Json { ignoreUnknownKeys = true }

    @Volatile
    private var modelServiceOfflineUntilMs: Long = 0L
    private val providerCooldownUntilMs = HashMap<String, Long>()
    private var lastConfigKey: String = ""

    private val healthById =
        LinkedHashMap<String, ProviderStatus>().apply {
            for (p in providers) {
                put(
                    p.id,
                    ProviderStatus(
                        id = p.id,
                        label = p.label,
                        enabled = p.id in configProvider().enabledProviders,
                        isHosted = p.isHosted,
                        trainsOnInput = p.trainsOnInput,
                        health = if (p.id == ProviderIds.PHONE_RULES) ProviderHealth.READY else ProviderHealth.UNCHECKED,
                    ),
                )
            }
        }

    private val _statuses = MutableStateFlow(healthById.values.toList())
    val statuses: StateFlow<List<ProviderStatus>> = _statuses.asStateFlow()

    // A10: Never claim a hosted/local model is active until it actually answered or /v1/providers confirmed ready.
    private val _activeModel = MutableStateFlow(PHONE_RULES_LABEL)
    val activeModel: StateFlow<String> = _activeModel.asStateFlow()

    fun refreshFromConfig() {
        val cfg = configProvider()
        val cfgKey = "${cfg.modelServiceUrl}|${cfg.modelServiceKey.hashCode()}|${cfg.ollamaUrl}"
        synchronized(healthById) {
            if (cfgKey != lastConfigKey) {
                modelServiceOfflineUntilMs = 0L
                providerCooldownUntilMs.clear()
                lastConfigKey = cfgKey
            }
            for (p in providers) {
                val enabled = p.id in cfg.enabledProviders
                val prev = healthById[p.id]
                val health =
                    when {
                        !enabled -> ProviderHealth.DISABLED
                        p.isHosted && cfg.keepScreenTextOffHosted && !p.trainsOnInput -> ProviderHealth.SKIPPED_PRIVACY
                        p.id == ProviderIds.PHONE_RULES -> ProviderHealth.READY
                        prev?.health == ProviderHealth.DISABLED || prev?.health == ProviderHealth.SKIPPED_PRIVACY -> ProviderHealth.UNCHECKED
                        else -> prev?.health ?: ProviderHealth.UNCHECKED
                    }
                healthById[p.id] =
                    ProviderStatus(
                        id = p.id,
                        label = p.label,
                        enabled = enabled,
                        isHosted = p.isHosted,
                        trainsOnInput = p.trainsOnInput,
                        health = health,
                        reason = if (!enabled) "off" else prev?.reason,
                        lastLatencyMs = prev?.lastLatencyMs,
                    )
            }
            _statuses.value = healthById.values.toList()
            recomputeActiveModel()
        }
    }

    /** Calls `GET /v1/providers` so the screen immediately shows the real ready model (never a dead one). */
    suspend fun probeModelService() {
        val cfg = configProvider()
        if (cfg.modelServiceKey.isBlank()) {
            synchronized(healthById) {
                for (p in providers.filter { it.id in ProviderIds.MODEL_SERVICE_IDS }) {
                    markLocked(p, p.id in cfg.enabledProviders, ProviderHealth.NO_KEY, "no model service key", null)
                }
                _statuses.value = healthById.values.toList()
                recomputeActiveModel()
            }
            return
        }
        val url = cfg.modelServiceUrl.trimEnd('/') + "/v1/providers"
        val req =
            try {
                Request
                    .Builder()
                    .url(url)
                    .header("Authorization", "Bearer ${cfg.modelServiceKey}")
                    .get()
                    .build()
            } catch (_: IllegalArgumentException) {
                synchronized(healthById) {
                    for (p in providers.filter { it.id in ProviderIds.MODEL_SERVICE_IDS }) {
                        markLocked(p, p.id in cfg.enabledProviders, ProviderHealth.FAILING, "invalid model service URL", null)
                    }
                    _statuses.value = healthById.values.toList()
                    recomputeActiveModel()
                }
                return
            }
        val parsed =
            withContext(Dispatchers.IO) {
                try {
                    httpClient.newCall(req).execute().use { resp ->
                        if (!resp.isSuccessful) return@withContext null
                        runCatching { json.parseToJsonElement(resp.body.string()).jsonObject }.getOrNull()
                    }
                } catch (_: IOException) {
                    null
                }
            }
        val now = clockMs()
        if (parsed == null) {
            synchronized(healthById) {
                modelServiceOfflineUntilMs = now + OFFLINE_COOLDOWN_MS
                for (p in providers.filter { it.id in ProviderIds.MODEL_SERVICE_IDS }) {
                    markLocked(p, p.id in cfg.enabledProviders, ProviderHealth.OFFLINE, "model service unreachable", null)
                }
                _statuses.value = healthById.values.toList()
                recomputeActiveModel()
            }
            return
        }
        val provObj = parsed["providers"]?.jsonObject ?: return
        synchronized(healthById) {
            modelServiceOfflineUntilMs = 0L
            for (p in providers.filter { it.id in ProviderIds.MODEL_SERVICE_IDS }) {
                val entry = provObj[p.id]?.jsonObject ?: continue
                val stateStr = entry["state"]?.jsonPrimitive?.content ?: ""
                val reason = entry["reason"]?.jsonPrimitive?.content
                val health =
                    when (stateStr) {
                        "ready" -> {
                            providerCooldownUntilMs.remove(p.id)
                            ProviderHealth.READY
                        }
                        "no_credit" -> {
                            providerCooldownUntilMs[p.id] = now + AUTH_OR_CREDIT_COOLDOWN_MS
                            ProviderHealth.NO_CREDIT
                        }
                        "no_key" -> {
                            providerCooldownUntilMs[p.id] = now + AUTH_OR_CREDIT_COOLDOWN_MS
                            ProviderHealth.NO_KEY
                        }
                        "failing" -> ProviderHealth.FAILING
                        else -> ProviderHealth.UNCHECKED
                    }
                val enabled = p.id in cfg.enabledProviders
                val effectiveHealth =
                    when {
                        !enabled -> ProviderHealth.DISABLED
                        p.isHosted && cfg.keepScreenTextOffHosted && !p.trainsOnInput -> ProviderHealth.SKIPPED_PRIVACY
                        else -> health
                    }
                val effectiveReason =
                    when (effectiveHealth) {
                        ProviderHealth.SKIPPED_PRIVACY -> "screen privacy on"
                        else -> reason
                    }
                markLocked(
                    p,
                    enabled = enabled,
                    health = effectiveHealth,
                    reason = effectiveReason,
                    latencyMs = null,
                )
            }
            _statuses.value = healthById.values.toList()
            recomputeActiveModel()
        }
    }

    suspend fun decideIntent(request: IntentRequest): IntentDecision {
        val cfg = configProvider()
        val now = clockMs()
        val wantsScreenPrivacy = cfg.keepScreenTextOffHosted
        for (p in providers) {
            if (p.id !in cfg.enabledProviders) {
                mark(p, enabled = false, health = ProviderHealth.DISABLED, reason = "off", latencyMs = null)
                continue
            }
            if (isOnCooldown(p.id, now)) continue
            if (p.isHosted && wantsScreenPrivacy && !request.wordsOnly && !p.trainsOnInput) {
                mark(p, enabled = true, health = ProviderHealth.SKIPPED_PRIVACY, reason = "screen privacy on", latencyMs = null)
                continue
            }
            val effectiveReq = if (p.trainsOnInput) request.copy(apps = emptyList(), wordsOnly = true) else request
            when (val res = p.decideIntent(effectiveReq)) {
                is DecisionResult.Ok -> {
                    recordSuccess(p, res.value.latencyMs, res.value.providerLabel)
                    return if (p.trainsOnInput) withApp(res.value, request) else res.value
                }

                is DecisionResult.Unavailable -> {
                    recordFailure(p, res.health, res.reason, now)
                }
            }
        }
        return OnDeviceRulesProvider().decideIntent(request).let { (it as DecisionResult.Ok).value }.also {
            _activeModel.value = it.providerLabel
        }
    }

    /** The free tier isn't told which apps he has, so the phone finds the app he named. */
    private suspend fun withApp(
        decision: IntentDecision,
        request: IntentRequest,
    ): IntentDecision {
        if (decision.kind != IntentDecision.Kind.SCREEN_TASK && decision.kind != IntentDecision.Kind.ASK) return decision
        val byRules = (OnDeviceRulesProvider().decideIntent(request) as DecisionResult.Ok).value
        val found = byRules.targetPackage != null || byRules.kind in setOf(IntentDecision.Kind.WHICH_APP, IntentDecision.Kind.APP_MISSING)
        if (!found) return decision
        return byRules.copy(providerId = decision.providerId, providerLabel = decision.providerLabel, latencyMs = decision.latencyMs)
    }

    /** Whether his words answer the question Radio is asking. */
    suspend fun readAnswer(request: AnswerRequest): AnswerReading {
        val cfg = configProvider()
        val now = clockMs()
        for (p in providers) {
            if (p.id !in cfg.enabledProviders || isOnCooldown(p.id, now) || !p.allowsScreenText) continue
            if (p.isHosted && cfg.keepScreenTextOffHosted) continue
            when (val res = p.readAnswer(request)) {
                is DecisionResult.Ok -> return res.value
                is DecisionResult.Unavailable -> if (res.health != ProviderHealth.UNCHECKED) recordFailure(p, res.health, res.reason, now)
            }
        }
        return (OnDeviceRulesProvider().readAnswer(request) as DecisionResult.Ok).value
    }

    suspend fun decideStep(request: StepRequest): StepDecision {
        val cfg = configProvider()
        val now = clockMs()
        for (p in providers) {
            if (p.id !in cfg.enabledProviders) {
                mark(p, enabled = false, health = ProviderHealth.DISABLED, reason = "off", latencyMs = null)
                continue
            }
            if (isOnCooldown(p.id, now)) continue
            if (!p.allowsScreenText) {
                mark(p, enabled = true, health = ProviderHealth.SKIPPED_PRIVACY, reason = "words only", latencyMs = null)
                continue
            }
            if (p.isHosted && cfg.keepScreenTextOffHosted) {
                mark(p, enabled = true, health = ProviderHealth.SKIPPED_PRIVACY, reason = "screen privacy on", latencyMs = null)
                continue
            }
            when (val res = p.decideStep(request)) {
                is DecisionResult.Ok -> {
                    recordSuccess(p, res.value.latencyMs, res.value.providerLabel)
                    return res.value
                }

                is DecisionResult.Unavailable -> {
                    recordFailure(p, res.health, res.reason, now)
                }
            }
        }
        return OnDeviceRulesProvider().decideStep(request).let { (it as DecisionResult.Ok).value }.also {
            _activeModel.value = it.providerLabel
        }
    }

    private fun isOnCooldown(
        providerId: String,
        now: Long,
    ): Boolean {
        if (providerId in ProviderIds.MODEL_SERVICE_IDS && now < modelServiceOfflineUntilMs) return true
        val until = providerCooldownUntilMs[providerId] ?: return false
        return now < until
    }

    private fun recordSuccess(
        provider: CommandDecisionProvider,
        latencyMs: Long,
        label: String,
    ) {
        synchronized(healthById) {
            if (provider.id in ProviderIds.MODEL_SERVICE_IDS) modelServiceOfflineUntilMs = 0L
            providerCooldownUntilMs.remove(provider.id)
            markLocked(provider, enabled = true, health = ProviderHealth.READY, reason = "ok", latencyMs = latencyMs)
            _statuses.value = healthById.values.toList()
            _activeModel.value = label
        }
    }

    private fun recordFailure(
        provider: CommandDecisionProvider,
        health: ProviderHealth,
        reason: String,
        now: Long,
    ) {
        synchronized(healthById) {
            if (health == ProviderHealth.OFFLINE) {
                if (provider.id in ProviderIds.MODEL_SERVICE_IDS) {
                    modelServiceOfflineUntilMs = now + OFFLINE_COOLDOWN_MS
                } else {
                    providerCooldownUntilMs[provider.id] = now + OFFLINE_COOLDOWN_MS
                }
            } else if (health == ProviderHealth.NO_KEY || health == ProviderHealth.NO_CREDIT) {
                providerCooldownUntilMs[provider.id] = now + AUTH_OR_CREDIT_COOLDOWN_MS
            }
            markLocked(provider, enabled = true, health = health, reason = reason, latencyMs = null)
            _statuses.value = healthById.values.toList()
            recomputeActiveModel()
        }
    }

    private fun recomputeActiveModel() {
        _activeModel.value =
            healthById.values.firstOrNull { it.enabled && it.health == ProviderHealth.READY && !it.trainsOnInput }?.label
                ?: healthById.values.firstOrNull { it.enabled && it.health == ProviderHealth.READY }?.label
                ?: PHONE_RULES_LABEL
    }

    private fun mark(
        provider: CommandDecisionProvider,
        enabled: Boolean,
        health: ProviderHealth,
        reason: String?,
        latencyMs: Long?,
    ) {
        synchronized(healthById) {
            markLocked(provider, enabled, health, reason, latencyMs)
            _statuses.value = healthById.values.toList()
            recomputeActiveModel()
        }
    }

    private fun markLocked(
        provider: CommandDecisionProvider,
        enabled: Boolean,
        health: ProviderHealth,
        reason: String?,
        latencyMs: Long?,
    ) {
        healthById[provider.id] =
            ProviderStatus(
                id = provider.id,
                label = provider.label,
                enabled = enabled,
                isHosted = provider.isHosted,
                trainsOnInput = provider.trainsOnInput,
                health = health,
                reason = reason,
                lastLatencyMs = latencyMs ?: healthById[provider.id]?.lastLatencyMs,
            )
    }

    companion object {
        const val PHONE_RULES_LABEL = "Phone rules"
        const val OFFLINE_COOLDOWN_MS = 60_000L
        const val AUTH_OR_CREDIT_COOLDOWN_MS = 300_000L

        fun defaultProviders(configProvider: () -> CommandConfig): List<CommandDecisionProvider> =
            listOf(
                ModelServiceProvider(ProviderIds.GEMINI_PAID, "Gemini Decision 2 (paid)", trainsOnInput = false, configProvider = configProvider),
                ModelServiceProvider(ProviderIds.JEV, "Jev 1.13", trainsOnInput = false, configProvider = configProvider),
                ModelServiceProvider(ProviderIds.OPENAI_DECISIONS, "OpenAI Decisions", trainsOnInput = false, configProvider = configProvider),
                ModelServiceProvider(ProviderIds.TYPESAFE_DIRECT, "TypeSafe Jev (direct)", trainsOnInput = false, configProvider = configProvider),
                OllamaProvider(configProvider = configProvider),
                ModelServiceProvider(ProviderIds.GEMINI_FREE, "Gemini Decision 2 (free, words only)", trainsOnInput = true, configProvider = configProvider),
                OnDeviceRulesProvider(),
            )

        private fun defaultProbeClient(): OkHttpClient =
            OkHttpClient
                .Builder()
                .connectTimeout(1_500L, TimeUnit.MILLISECONDS)
                .readTimeout(2_000L, TimeUnit.MILLISECONDS)
                .callTimeout(2_500L, TimeUnit.MILLISECONDS)
                .build()
    }
}
