@file:Suppress("FunctionNaming", "LongMethod", "MagicNumber")

package dev.burooj.cockpitradio.home

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.Build
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.MicOff
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.danielealbano.androidremotecontrolmcp.R
import dev.burooj.cockpitradio.contract.Answer
import dev.burooj.cockpitradio.contract.Question
import java.util.Locale

@Composable
fun RadioHomeScreen(
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier,
    viewModel: RadioHomeViewModel = hiltViewModel(),
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    RadioHomeContent(
        state = state,
        onSelectMode = viewModel::selectMode,
        onSelectBot = viewModel::selectBot,
        onTalkTapped = viewModel::onTalkTapped,
        onSendTyped = viewModel::sendTyped,
        onAnswerQuestion = viewModel::answerQuestion,
        onToggleMute = viewModel::toggleMute,
        onEndSession = viewModel::endSession,
        onOpenSettings = onOpenSettings,
        modifier = modifier,
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RadioHomeContent(
    state: RadioUiState,
    onSelectMode: (String) -> Unit,
    onSelectBot: (String) -> Unit,
    onTalkTapped: () -> Unit,
    onSendTyped: (String) -> Unit,
    onAnswerQuestion: (String, Answer) -> Unit,
    onToggleMute: () -> Unit,
    onEndSession: () -> Unit,
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var typedText by rememberSaveable { mutableStateOf("") }
    var showModeSheet by rememberSaveable { mutableStateOf(false) }

    val sendAction = {
        val text = typedText.trim()
        if (text.isNotEmpty()) {
            typedText = ""
            onSendTyped(text)
        }
    }

    Surface(
        modifier = modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.background,
    ) {
        BoxWithConstraints(
            modifier =
                Modifier
                    .fillMaxSize()
                    .statusBarsPadding()
                    .navigationBarsPadding(),
        ) {
            // Each layout pads for the keyboard itself: opening it must not swap the layout and drop focus.
            val isLandscape = maxWidth > maxHeight || maxHeight < 480.dp
            if (isLandscape) {
                LandscapeLayout(
                    state = state,
                    typedText = typedText,
                    onTypedChange = { typedText = it },
                    onSend = sendAction,
                    onOpenModePicker = { showModeSheet = true },
                    onSelectBot = onSelectBot,
                    onTalkTapped = onTalkTapped,
                    onToggleMute = onToggleMute,
                    onEndSession = onEndSession,
                    onAnswerQuestion = onAnswerQuestion,
                    onOpenSettings = onOpenSettings,
                    availableHeight = maxHeight,
                )
            } else {
                PortraitLayout(
                    state = state,
                    typedText = typedText,
                    onTypedChange = { typedText = it },
                    onSend = sendAction,
                    onOpenModePicker = { showModeSheet = true },
                    onSelectBot = onSelectBot,
                    onTalkTapped = onTalkTapped,
                    onToggleMute = onToggleMute,
                    onEndSession = onEndSession,
                    onAnswerQuestion = onAnswerQuestion,
                    onOpenSettings = onOpenSettings,
                )
            }
        }
    }

    if (showModeSheet) {
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(
            onDismissRequest = { showModeSheet = false },
            sheetState = sheetState,
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        ) {
            ModePickerSheet(
                modes = state.modes,
                selectedModeId = state.selectedModeId,
                onSelect = { id ->
                    onSelectMode(id)
                    showModeSheet = false
                },
            )
        }
    }
}

@Composable
private fun PortraitLayout(
    state: RadioUiState,
    typedText: String,
    onTypedChange: (String) -> Unit,
    onSend: () -> Unit,
    onOpenModePicker: () -> Unit,
    onSelectBot: (String) -> Unit,
    onTalkTapped: () -> Unit,
    onToggleMute: () -> Unit,
    onEndSession: () -> Unit,
    onAnswerQuestion: (String, Answer) -> Unit,
    onOpenSettings: () -> Unit,
) {
    Column(
        modifier =
            Modifier
                .fillMaxSize()
                .imePadding()
                .padding(horizontal = 16.dp),
    ) {
        RadioTopBar(
            selectedMode = state.selectedMode,
            spentUsd = state.spentUsd,
            onOpenModePicker = onOpenModePicker,
            onOpenSettings = onOpenSettings,
            compact = false,
        )

        if (state.bots.isNotEmpty()) {
            BotRow(
                bots = state.bots,
                selectedBotId = state.selectedBotId,
                onSelectBot = onSelectBot,
                modifier = Modifier.padding(bottom = 6.dp),
            )
        }

        AnimatedVisibility(visible = state.question != null, enter = fadeIn(), exit = fadeOut()) {
            state.question?.let { q ->
                QuestionCard(
                    question = q,
                    onAnswer = onAnswerQuestion,
                    modifier = Modifier.padding(vertical = 8.dp),
                )
            }
        }

        ConversationArea(
            entries = state.entries,
            modeReady = state.selectedMode?.ready == true,
            compact = false,
            modifier =
                Modifier
                    .weight(1f)
                    .fillMaxWidth(),
        )

        StatusStrip(
            state = state,
            modifier =
                Modifier
                    .fillMaxWidth()
                    .padding(vertical = 6.dp),
        )

        VoiceDockCard(
            state = state,
            onTalkTapped = onTalkTapped,
            onToggleMute = onToggleMute,
            onEndSession = onEndSession,
        )

        Spacer(modifier = Modifier.height(10.dp))

        TypeComposer(
            value = typedText,
            onValueChange = onTypedChange,
            onSend = onSend,
            compact = false,
            modifier =
                Modifier
                    .fillMaxWidth()
                    .padding(bottom = 12.dp),
        )
    }
}

@Composable
private fun LandscapeLayout(
    state: RadioUiState,
    typedText: String,
    onTypedChange: (String) -> Unit,
    onSend: () -> Unit,
    onOpenModePicker: () -> Unit,
    onSelectBot: (String) -> Unit,
    onTalkTapped: () -> Unit,
    onToggleMute: () -> Unit,
    onEndSession: () -> Unit,
    onAnswerQuestion: (String, Answer) -> Unit,
    onOpenSettings: () -> Unit,
    availableHeight: Dp,
) {
    val tight = availableHeight < 400.dp
    val talkSize = if (tight) 64.dp else 80.dp

    Row(
        modifier =
            Modifier
                .fillMaxSize()
                .imePadding()
                .padding(horizontal = 12.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // Left: mode header, conversation / question, status, and composer.
        Column(
            modifier =
                Modifier
                    .weight(1.4f)
                    .fillMaxHeight(),
        ) {
            RadioTopBar(
                selectedMode = state.selectedMode,
                spentUsd = state.spentUsd,
                onOpenModePicker = onOpenModePicker,
                onOpenSettings = onOpenSettings,
                compact = true,
            )

            if (state.bots.isNotEmpty()) {
                BotRow(
                    bots = state.bots,
                    selectedBotId = state.selectedBotId,
                    onSelectBot = onSelectBot,
                    modifier = Modifier.padding(bottom = 4.dp),
                )
            }

            state.question?.let { q ->
                QuestionCard(
                    question = q,
                    onAnswer = onAnswerQuestion,
                    compact = true,
                    modifier = Modifier.padding(vertical = 4.dp),
                )
            }

            ConversationArea(
                entries = state.entries,
                modeReady = state.selectedMode?.ready == true,
                compact = true,
                modifier =
                    Modifier
                        .weight(1f)
                        .fillMaxWidth(),
            )

            StatusStrip(
                state = state,
                compact = true,
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .padding(vertical = 2.dp),
            )

            TypeComposer(
                value = typedText,
                onValueChange = onTypedChange,
                onSend = onSend,
                compact = true,
                modifier = Modifier.fillMaxWidth(),
            )
        }

        // Right car-mount dock: Talk button + End (both always visible and >= 48dp tall).
        Surface(
            shape = RoundedCornerShape(28.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            modifier =
                Modifier
                    .widthIn(min = 148.dp, max = 192.dp)
                    .fillMaxHeight(),
        ) {
            Column(
                modifier =
                    Modifier
                        .fillMaxSize()
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.SpaceEvenly,
            ) {
                TalkOrbButton(
                    state = state,
                    onClick = onTalkTapped,
                    size = talkSize,
                )

                Text(
                    text = phaseLabel(state.phase),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (state.sessionOpen) {
                        MuteIconButton(
                            muted = state.muted,
                            onClick = onToggleMute,
                        )
                    }
                    EndButton(
                        enabled = state.sessionOpen,
                        onClick = onEndSession,
                        modifier = Modifier.weight(1f, fill = true),
                    )
                }
            }
        }
    }
}

@Composable
private fun RadioTopBar(
    selectedMode: ModeItem?,
    spentUsd: Double?,
    onOpenModePicker: () -> Unit,
    onOpenSettings: () -> Unit,
    compact: Boolean,
) {
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .heightIn(min = if (compact) 48.dp else 56.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = stringResource(R.string.app_name),
            style = if (compact) MaterialTheme.typography.titleMedium else MaterialTheme.typography.headlineSmall,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.semantics { heading() },
        )

        Spacer(modifier = Modifier.width(10.dp))

        val modeLabel = selectedMode?.label ?: stringResource(R.string.radio_mode_command)
        val pickerCd = stringResource(R.string.radio_mode_picker_cd, modeLabel)
        val dotColor =
            when {
                selectedMode == null || !selectedMode.ready -> MaterialTheme.colorScheme.outline
                selectedMode.costsMoney -> LocalRadioAccents.current.live
                else -> LocalRadioAccents.current.ok
            }
        Surface(
            shape = CircleShape,
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            modifier =
                Modifier
                    .heightIn(min = 48.dp)
                    .clip(CircleShape)
                    .clickable(role = Role.Button, onClick = onOpenModePicker)
                    .semantics { contentDescription = pickerCd },
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Box(
                    modifier =
                        Modifier
                            .size(8.dp)
                            .clip(CircleShape)
                            .background(dotColor),
                )
                Text(
                    text = modeLabel,
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Icon(
                    imageVector = Icons.Rounded.KeyboardArrowDown,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(18.dp),
                )
            }
        }

        if (spentUsd != null) {
            Spacer(modifier = Modifier.width(8.dp))
            Text(
                text = String.format(Locale.US, stringResource(R.string.radio_cost_format), spentUsd),
                style = MaterialTheme.typography.labelMedium,
                color = LocalRadioAccents.current.live,
                maxLines = 1,
            )
        }

        Spacer(modifier = Modifier.weight(1f))

        IconButton(
            onClick = onOpenSettings,
            modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp),
        ) {
            Icon(
                imageVector = Icons.Rounded.Settings,
                contentDescription = stringResource(R.string.radio_settings),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun BotRow(
    bots: List<dev.burooj.cockpitradio.contract.Bot>,
    selectedBotId: String?,
    onSelectBot: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    LazyRow(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        items(bots, key = { it.id }) { bot ->
            FilterChip(
                selected = bot.id == selectedBotId,
                onClick = { onSelectBot(bot.id) },
                label = { Text(bot.name, maxLines = 1) },
                modifier = Modifier.heightIn(min = 48.dp),
            )
        }
    }
}

@Composable
private fun ConversationArea(
    entries: List<ConversationEntry>,
    modeReady: Boolean,
    compact: Boolean,
    modifier: Modifier = Modifier,
) {
    val listState = rememberLazyListState()
    LaunchedEffect(entries.size, entries.lastOrNull()?.text?.length) {
        if (entries.isNotEmpty()) {
            listState.animateScrollToItem(entries.lastIndex)
        }
    }

    if (entries.isEmpty()) {
        Box(
            modifier = modifier,
            contentAlignment = Alignment.Center,
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(
                    text =
                        if (modeReady) {
                            stringResource(R.string.radio_empty_title)
                        } else {
                            stringResource(R.string.radio_modes_title)
                        },
                    style = if (compact) MaterialTheme.typography.titleMedium else MaterialTheme.typography.titleLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text =
                        if (modeReady) {
                            stringResource(R.string.radio_empty_body)
                        } else {
                            stringResource(R.string.radio_empty_pick_body)
                        },
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        return
    }

    LazyColumn(
        state = listState,
        modifier = modifier,
        contentPadding = PaddingValues(vertical = if (compact) 4.dp else 8.dp),
        verticalArrangement = Arrangement.spacedBy(if (compact) 6.dp else 8.dp),
    ) {
        items(entries, key = { it.id }) { entry ->
            ConversationRow(entry = entry, compact = compact)
        }
    }
}

@Composable
private fun ConversationRow(
    entry: ConversationEntry,
    compact: Boolean,
) {
    when (entry.role) {
        EntryRole.HIM -> {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                Surface(
                    shape = RoundedCornerShape(20.dp, 20.dp, 6.dp, 20.dp),
                    color = MaterialTheme.colorScheme.primaryContainer,
                    modifier = Modifier.widthIn(max = 320.dp),
                ) {
                    Text(
                        text = entry.text,
                        style = if (compact) MaterialTheme.typography.bodyMedium else MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = if (compact) 8.dp else 10.dp),
                    )
                }
            }
        }

        EntryRole.RADIO -> {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Start) {
                Surface(
                    shape = RoundedCornerShape(20.dp, 20.dp, 20.dp, 6.dp),
                    color = MaterialTheme.colorScheme.surfaceContainer,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    modifier = Modifier.widthIn(max = 340.dp),
                ) {
                    Text(
                        text = entry.text,
                        style = if (compact) MaterialTheme.typography.bodyMedium else MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = if (compact) 8.dp else 10.dp),
                    )
                }
            }
        }

        EntryRole.TOOL -> {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Start) {
                Surface(
                    shape = CircleShape,
                    color = MaterialTheme.colorScheme.secondaryContainer,
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Build,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSecondaryContainer,
                            modifier = Modifier.size(14.dp),
                        )
                        val label =
                            buildString {
                                append(entry.toolName ?: entry.text)
                                if (!entry.status.isNullOrBlank()) {
                                    append(" · ")
                                    append(entry.status)
                                }
                            }
                        Text(
                            text = label,
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSecondaryContainer,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }

        EntryRole.ERROR -> {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Start) {
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.errorContainer,
                ) {
                    Text(
                        text = entry.text,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun StatusStrip(
    state: RadioUiState,
    modifier: Modifier = Modifier,
    compact: Boolean = false,
) {
    val activeModelLine =
        state.selectedMode
            ?.takeIf { it.ready && !it.statusText.isNullOrBlank() }
            ?.statusText
    val line =
        when {
            state.heard.isNotBlank() && state.phase == RadioPhase.LISTENING -> state.heard
            state.doing != null -> state.doing
            state.toolOutput.isNotBlank() -> state.toolOutput
            state.notice != null -> state.notice
            activeModelLine != null -> activeModelLine
            state.sessionOpen -> phaseLabel(state.phase)
            else -> null
        } ?: return

    val color =
        when {
            state.phase == RadioPhase.ERROR -> MaterialTheme.colorScheme.error
            state.selectedMode?.costsMoney == true && !state.sessionOpen -> LocalRadioAccents.current.live
            else -> MaterialTheme.colorScheme.onSurfaceVariant
        }

    Text(
        text = line,
        style = if (compact) MaterialTheme.typography.labelMedium else MaterialTheme.typography.bodyMedium,
        color = color,
        maxLines = if (compact) 1 else 2,
        overflow = TextOverflow.Ellipsis,
        modifier =
            modifier
                .padding(horizontal = 4.dp)
                .semantics { liveRegion = LiveRegionMode.Polite },
    )
}

@Composable
private fun VoiceDockCard(
    state: RadioUiState,
    onTalkTapped: () -> Unit,
    onToggleMute: () -> Unit,
    onEndSession: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(36.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        shadowElevation = 2.dp,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            TalkOrbButton(
                state = state,
                onClick = onTalkTapped,
                size = 68.dp,
            )

            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(if (state.sessionOpen) 0.dp else 4.dp),
            ) {
                if (!state.sessionOpen) {
                    Text(
                        text = stringResource(R.string.radio_talk),
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                    )
                }
                VoiceWaveBars(
                    phase = state.phase,
                    barCount = if (state.sessionOpen) 7 else 12,
                    maxBarHeight = if (state.sessionOpen) 22.dp else 18.dp,
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            if (state.sessionOpen) {
                MuteIconButton(
                    muted = state.muted,
                    onClick = onToggleMute,
                )
                EndButton(
                    enabled = true,
                    onClick = onEndSession,
                )
            }
        }
    }
}

@Composable
private fun TalkOrbButton(
    state: RadioUiState,
    onClick: () -> Unit,
    size: Dp,
) {
    val modeLabel = state.selectedMode?.label ?: stringResource(R.string.radio_mode_command)
    val cd =
        when (state.phase) {
            RadioPhase.LISTENING -> stringResource(R.string.radio_talk_cd_listening)
            RadioPhase.SPEAKING -> stringResource(R.string.radio_talk_cd_speaking)
            RadioPhase.THINKING -> stringResource(R.string.radio_talk_cd_thinking)
            RadioPhase.MUTED -> stringResource(R.string.radio_talk_cd_muted)
            else -> stringResource(R.string.radio_talk_cd_idle, modeLabel)
        }
    val fillColor =
        when {
            state.phase == RadioPhase.ERROR -> MaterialTheme.colorScheme.error
            state.selectedMode?.costsMoney == true -> LocalRadioAccents.current.live
            state.phase == RadioPhase.MUTED -> MaterialTheme.colorScheme.outline
            else -> MaterialTheme.colorScheme.primary
        }
    val eyeColor =
        when {
            state.phase == RadioPhase.ERROR -> MaterialTheme.colorScheme.onError
            state.selectedMode?.costsMoney == true -> Color(0xFF1A1100)
            else -> MaterialTheme.colorScheme.onPrimary
        }

    Surface(
        onClick = onClick,
        shape = CircleShape,
        color = Color.Transparent,
        modifier =
            Modifier
                .size(size.coerceAtLeast(48.dp))
                .semantics { contentDescription = cd },
    ) {
        RadioOrb(
            phase = state.phase,
            fillColor = fillColor,
            eyeColor = eyeColor,
            modifier = Modifier.padding(2.dp),
        )
    }
}

@Composable
private fun MuteIconButton(
    muted: Boolean,
    onClick: () -> Unit,
) {
    val label = stringResource(if (muted) R.string.radio_unmute else R.string.radio_mute)
    FilledIconButton(
        onClick = onClick,
        colors =
            if (muted) {
                IconButtonDefaults.filledIconButtonColors(
                    containerColor = MaterialTheme.colorScheme.onSurface,
                    contentColor = MaterialTheme.colorScheme.surface,
                )
            } else {
                IconButtonDefaults.filledIconButtonColors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                    contentColor = MaterialTheme.colorScheme.onSurface,
                )
            },
        modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp),
    ) {
        Icon(
            imageVector = if (muted) Icons.Rounded.MicOff else Icons.Rounded.Mic,
            contentDescription = label,
        )
    }
}

@Composable
private fun EndButton(
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val endCd = stringResource(R.string.radio_end_cd)
    Button(
        onClick = onClick,
        enabled = enabled,
        shape = CircleShape,
        colors =
            ButtonDefaults.buttonColors(
                containerColor = MaterialTheme.colorScheme.error,
                contentColor = MaterialTheme.colorScheme.onError,
                disabledContainerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                disabledContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
            ),
        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 12.dp),
        modifier =
            modifier
                .heightIn(min = 48.dp)
                .semantics { contentDescription = endCd },
    ) {
        Icon(
            imageVector = Icons.Rounded.Close,
            contentDescription = null,
            modifier = Modifier.size(18.dp),
        )
        Spacer(modifier = Modifier.width(4.dp))
        Text(
            text = stringResource(R.string.radio_end),
            style = MaterialTheme.typography.labelLarge,
            maxLines = 1,
        )
    }
}

@Composable
private fun TypeComposer(
    value: String,
    onValueChange: (String) -> Unit,
    onSend: () -> Unit,
    compact: Boolean,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        OutlinedTextField(
            value = value,
            onValueChange = onValueChange,
            placeholder = {
                Text(
                    text = stringResource(R.string.radio_type_hint),
                    maxLines = 1,
                )
            },
            singleLine = true,
            shape = CircleShape,
            colors =
                OutlinedTextFieldDefaults.colors(
                    focusedContainerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                    unfocusedContainerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                    focusedBorderColor = MaterialTheme.colorScheme.primary,
                    unfocusedBorderColor = MaterialTheme.colorScheme.outlineVariant,
                ),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
            keyboardActions = KeyboardActions(onSend = { onSend() }),
            modifier =
                Modifier
                    .weight(1f)
                    .heightIn(min = if (compact) 48.dp else 52.dp),
        )

        FilledIconButton(
            onClick = onSend,
            enabled = value.isNotBlank(),
            modifier = Modifier.size(48.dp),
        ) {
            Icon(
                imageVector = Icons.AutoMirrored.Rounded.Send,
                contentDescription = stringResource(R.string.radio_send),
            )
        }
    }
}

@Composable
private fun QuestionCard(
    question: Question,
    onAnswer: (String, Answer) -> Unit,
    modifier: Modifier = Modifier,
    compact: Boolean = false,
) {
    var answerText by remember(question.id) { mutableStateOf("") }
    Surface(
        shape = RoundedCornerShape(24.dp),
        color = MaterialTheme.colorScheme.tertiaryContainer,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.25f)),
        modifier = modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(if (compact) 10.dp else 14.dp),
            verticalArrangement = Arrangement.spacedBy(if (compact) 6.dp else 10.dp),
        ) {
            Text(
                text = question.text,
                // A screen reader speaks where others can hear, so it gets what the voice would say
                modifier =
                    Modifier.semantics {
                        liveRegion = LiveRegionMode.Assertive
                        question.aloud?.let { contentDescription = it }
                    },
                style = if (compact) MaterialTheme.typography.titleSmall else MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onTertiaryContainer,
            )

            if (question.options.isNotEmpty()) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    question.options.forEachIndexed { index, option ->
                        if (index == 0) {
                            Button(
                                onClick = { onAnswer(question.id, Answer.Picked(option.id)) },
                                shape = CircleShape,
                                modifier =
                                    Modifier
                                        .weight(1f)
                                        .heightIn(min = 48.dp),
                            ) {
                                Text(option.label, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        } else {
                            OutlinedButton(
                                onClick = { onAnswer(question.id, Answer.Picked(option.id)) },
                                shape = CircleShape,
                                modifier =
                                    Modifier
                                        .weight(1f)
                                        .heightIn(min = 48.dp),
                            ) {
                                Text(option.label, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                }
            }

            if (question.freeText) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    OutlinedTextField(
                        value = answerText,
                        onValueChange = { answerText = it },
                        singleLine = true,
                        visualTransformation =
                            if (question.secret) PasswordVisualTransformation() else VisualTransformation.None,
                        placeholder = {
                            Text(
                                stringResource(
                                    if (question.secret) {
                                        R.string.radio_question_secret_hint
                                    } else {
                                        R.string.radio_question_answer_hint
                                    },
                                ),
                            )
                        },
                        shape = CircleShape,
                        modifier =
                            Modifier
                                .weight(1f)
                                .heightIn(min = 48.dp),
                    )
                    FilledTonalButton(
                        onClick = {
                            val trimmed = answerText.trim()
                            if (trimmed.isNotEmpty()) {
                                onAnswer(question.id, Answer.Text(trimmed))
                                answerText = ""
                            }
                        },
                        enabled = answerText.isNotBlank(),
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) {
                        Text(stringResource(R.string.radio_question_submit))
                    }
                }
            }
        }
    }
}

@Composable
private fun ModePickerSheet(
    modes: List<ModeItem>,
    selectedModeId: String,
    onSelect: (String) -> Unit,
) {
    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .padding(bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(
            text = stringResource(R.string.radio_modes_title),
            style = MaterialTheme.typography.titleLarge,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.padding(bottom = 4.dp),
        )

        modes.forEach { mode ->
            val selected = mode.id == selectedModeId
            val accents = LocalRadioAccents.current
            Surface(
                onClick = { onSelect(mode.id) },
                shape = RoundedCornerShape(20.dp),
                color =
                    if (selected) {
                        MaterialTheme.colorScheme.primaryContainer
                    } else {
                        MaterialTheme.colorScheme.surfaceContainer
                    },
                border =
                    BorderStroke(
                        width = if (selected) 1.5.dp else 1.dp,
                        color =
                            if (selected) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                MaterialTheme.colorScheme.outlineVariant
                            },
                    ),
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .heightIn(min = 64.dp),
            ) {
                Row(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Box(
                        modifier =
                            Modifier
                                .size(10.dp)
                                .clip(CircleShape)
                                .background(
                                    when {
                                        !mode.ready -> MaterialTheme.colorScheme.outline
                                        mode.costsMoney -> accents.live
                                        else -> accents.ok
                                    },
                                ),
                    )

                    Column(modifier = Modifier.weight(1f)) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                text = mode.label,
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            if (mode.costsMoney) {
                                Surface(
                                    shape = CircleShape,
                                    color = accents.liveContainer,
                                ) {
                                    Text(
                                        text = stringResource(R.string.radio_mode_costs_money),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = accents.live,
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                                    )
                                }
                            }
                        }
                        Text(
                            text = mode.description,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        if (!mode.ready && !mode.statusText.isNullOrBlank()) {
                            Text(
                                text = mode.statusText,
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.error,
                                modifier = Modifier.padding(top = 2.dp),
                            )
                        } else if (mode.ready && !mode.statusText.isNullOrBlank()) {
                            Text(
                                text = mode.statusText,
                                style = MaterialTheme.typography.labelMedium,
                                color = accents.ok,
                                modifier = Modifier.padding(top = 2.dp),
                            )
                        }
                    }

                    if (selected) {
                        Icon(
                            imageVector = Icons.Rounded.Check,
                            contentDescription = stringResource(R.string.radio_mode_selected),
                            tint = MaterialTheme.colorScheme.primary,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun phaseLabel(phase: RadioPhase): String =
    when (phase) {
        RadioPhase.IDLE -> stringResource(R.string.radio_talk)
        RadioPhase.LISTENING -> stringResource(R.string.radio_listening)
        RadioPhase.THINKING -> stringResource(R.string.radio_thinking)
        RadioPhase.SPEAKING -> stringResource(R.string.radio_speaking)
        RadioPhase.MUTED -> stringResource(R.string.radio_muted)
        RadioPhase.ERROR -> stringResource(R.string.radio_talk)
    }
