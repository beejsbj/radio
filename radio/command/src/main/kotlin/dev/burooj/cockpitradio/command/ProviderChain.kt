package dev.burooj.cockpitradio.command

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Walks decision providers in order:
 *   paid hosted (`gemini-paid`, `jev`, `openai-decisions`, `typesafe-direct`)
 *   -> local Mac (`local-ollama`)
 *   -> Google free tier (`gemini-free`, words only!)
 *   -> phone's own rules (`phone-rules`)
 */
class ProviderChain(
    private val providers: List<CommandDecisionProvider>,
    private val configProvider: () -> CommandConfig,
) {
    private val healthById =
        LinkedHashMap<String, ProviderStatus>().apply {
            for (p in providers) {
                put(
                    p.id,
                    ProviderStatus(
                        id = p.id,
                        label = p.label,
                        enabled = true,
                        isHosted = p.isHosted,
                        trainsOnInput = p.trainsOnInput,
                        health = ProviderHealth.READY,
                    ),
                )
            }
        }

    private val _statuses = MutableStateFlow(healthById.values.toList())
    val statuses: StateFlow<List<ProviderStatus>> = _statuses.asStateFlow()

    private val _activeModel = MutableStateFlow(defaultLabel())
    val activeModel: StateFlow<String> = _activeModel.asStateFlow()

    private fun defaultLabel(): String {
        val cfg = configProvider()
        val first = providers.firstOrNull { it.id in cfg.enabledProviders } ?: providers.lastOrNull()
        return first?.label ?: "Phone rules"
    }

    fun refreshFromConfig() {
        val cfg = configProvider()
        synchronized(healthById) {
            for (p in providers) {
                val enabled = p.id in cfg.enabledProviders
                val prev = healthById[p.id]
                val health =
                    when {
                        !enabled -> ProviderHealth.DISABLED
                        p.isHosted && cfg.keepScreenTextOffHosted && !p.trainsOnInput -> ProviderHealth.SKIPPED_PRIVACY
                        prev?.health == ProviderHealth.DISABLED || prev?.health == ProviderHealth.SKIPPED_PRIVACY -> ProviderHealth.READY
                        else -> prev?.health ?: ProviderHealth.READY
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
            _activeModel.value =
                healthById.values.firstOrNull { it.enabled && it.health == ProviderHealth.READY }?.label
                    ?: "Phone rules"
        }
    }

    suspend fun decideIntent(request: IntentRequest): IntentDecision {
        val cfg = configProvider()
        val wantsScreenPrivacy = cfg.keepScreenTextOffHosted
        for (p in providers) {
            if (p.id !in cfg.enabledProviders) {
                mark(p, enabled = false, health = ProviderHealth.DISABLED, reason = "off", latencyMs = null)
                continue
            }
            if (p.isHosted && wantsScreenPrivacy && !request.wordsOnly && !p.trainsOnInput) {
                mark(p, enabled = true, health = ProviderHealth.SKIPPED_PRIVACY, reason = "screen privacy on", latencyMs = null)
                continue
            }
            val effectiveReq = if (p.trainsOnInput) request.copy(apps = emptyList(), wordsOnly = true) else request
            when (val res = p.decideIntent(effectiveReq)) {
                is DecisionResult.Ok -> {
                    mark(p, enabled = true, health = ProviderHealth.READY, reason = "ok", latencyMs = res.value.latencyMs)
                    _activeModel.value = res.value.providerLabel
                    return res.value
                }

                is DecisionResult.Unavailable -> {
                    mark(p, enabled = true, health = res.health, reason = res.reason, latencyMs = null)
                }
            }
        }
        return OnDeviceRulesProvider().decideIntent(request).let { (it as DecisionResult.Ok).value }.also {
            _activeModel.value = it.providerLabel
        }
    }

    suspend fun decideStep(request: StepRequest): StepDecision {
        val cfg = configProvider()
        for (p in providers) {
            if (p.id !in cfg.enabledProviders) {
                mark(p, enabled = false, health = ProviderHealth.DISABLED, reason = "off", latencyMs = null)
                continue
            }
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
                    mark(p, enabled = true, health = ProviderHealth.READY, reason = "ok", latencyMs = res.value.latencyMs)
                    _activeModel.value = res.value.providerLabel
                    return res.value
                }

                is DecisionResult.Unavailable -> {
                    mark(p, enabled = true, health = res.health, reason = res.reason, latencyMs = null)
                }
            }
        }
        return OnDeviceRulesProvider().decideStep(request).let { (it as DecisionResult.Ok).value }.also {
            _activeModel.value = it.providerLabel
        }
    }

    private fun mark(
        provider: CommandDecisionProvider,
        enabled: Boolean,
        health: ProviderHealth,
        reason: String?,
        latencyMs: Long?,
    ) {
        synchronized(healthById) {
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
            _statuses.value = healthById.values.toList()
        }
    }

    companion object {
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
    }
}
