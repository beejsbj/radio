package dev.burooj.cockpitradio.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AssistChip
import androidx.compose.material3.AssistChipDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LargeFlexibleTopAppBar
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.produceState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.burooj.cockpitradio.R
import dev.burooj.cockpitradio.backend.Bot
import dev.burooj.cockpitradio.conversation.BotsState
import dev.burooj.cockpitradio.conversation.RadioViewModel
import dev.burooj.cockpitradio.store.BotSummary
import dev.burooj.cockpitradio.update.UpdateState
import java.time.Instant
import java.time.ZoneId
import kotlinx.coroutines.delay
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.time.temporal.ChronoUnit
import java.util.Locale

/**
 * Radio's home (T-269 wave 2): the bots, each with its face, its newest line, when that was, and what is
 * new: a count of unread replies in the bot's colour, or "Needs you" when a card waits for Burooj. The
 * title is large and collapses as the list scrolls (Material 3 Expressive's flexible top app bar); its
 * subtitle says the state of everything at once.
 */
@Composable
fun BotListScreen(
    model: RadioViewModel,
    hasKey: Boolean,
    onOpen: (String) -> Unit,
    updateState: UpdateState = UpdateState.Idle,
    updates: UpdateActions? = null,
    showSetupHint: Boolean = false,
    onSetup: () -> Unit = {},
    onFeel: () -> Unit = {},
    /** Opens a bot's Bot Chat (T-268); shown on the bots that have one. */
    onOpenBotChat: (String) -> Unit = {},
    /** Starts a call with a bot: the button at the bottom calls the default bot (T-291). */
    onCall: (Bot) -> Unit,
) {
    val state by model.bots.collectAsStateWithLifecycle()
    val summaries by model.summaries.collectAsStateWithLifecycle()
    // The time labels roll over ("Yesterday" at midnight) without waiting for something else to recompose.
    val now by produceState(ZonedDateTime.now()) {
        while (true) {
            delay(60_000L - System.currentTimeMillis() % 60_000L)
            value = ZonedDateTime.now()
        }
    }
    BotListContent(
        state = state,
        summaries = summaries,
        hasKey = hasKey,
        onOpen = onOpen,
        onRetry = model::refreshBots,
        updateState = updateState,
        updates = updates,
        showSetupHint = showSetupHint,
        onSetup = onSetup,
        onFeel = onFeel,
        now = now,
        onOpenBotChat = onOpenBotChat,
        onCall = onCall,
    )
}

/** The home screen without its view model, so it can be drawn from fixtures (the screenshot proof). */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun BotListContent(
    state: BotsState,
    summaries: Map<String, BotSummary>,
    hasKey: Boolean,
    onOpen: (String) -> Unit,
    onRetry: () -> Unit,
    modifier: Modifier = Modifier,
    updateState: UpdateState = UpdateState.Idle,
    updates: UpdateActions? = null,
    showSetupHint: Boolean = false,
    onSetup: () -> Unit = {},
    onFeel: () -> Unit = {},
    now: ZonedDateTime = ZonedDateTime.now(),
    /** Opens a bot's Bot Chat (T-268); offered on the bots that have one. */
    onOpenBotChat: (String) -> Unit = {},
    /** Starts a call with a bot. The button at the bottom calls the default bot with it; with none, there is no button. */
    onCall: ((Bot) -> Unit)? = null,
) {
    var menuOpen by remember { mutableStateOf(false) }
    // The search field opens from the top bar once there are enough bots to need it (T-291).
    var searching by rememberSaveable { mutableStateOf(false) }
    var query by rememberSaveable { mutableStateOf("") }
    val closeSearch = {
        searching = false
        query = ""
    }
    BackHandler(enabled = searching, onBack = closeSearch)
    val listState = rememberLazyListState()
    // Rows keep their place by key, so a list narrowed to Klaw and widened again would stay scrolled to Klaw: back to the
    // top when the search or its text changes. Not on the first run, or a rotation, a theme switch or a font change
    // (which recreate the activity) would send a scrolled list to the top: the restored state is the first value.
    // (An effect after composition, not a snapshotFlow: it must run once the filtered rows are in place.)
    val firstRun = remember { booleanArrayOf(true) }
    LaunchedEffect(searching, query) { if (firstRun[0]) firstRun[0] = false else listState.scrollToItem(0) }
    val botCount = (state as? BotsState.Loaded)?.bots?.size ?: 0
    // The call button: the default bot, once the list is there. It steps aside while Burooj searches.
    val callBot = if (onCall != null && !searching) (state as? BotsState.Loaded)?.bots?.firstOrNull { it.isDefault } else null
    // Collapsed to its icon while the list is read downward; open at the top and on any scroll back up.
    val callExpanded by remember { derivedStateOf { !listState.canScrollBackward || listState.lastScrolledBackward } }
    // A long press on a bot opens its face picker.
    var picking by remember { mutableStateOf<Bot?>(null) }
    picking?.let { bot -> FacePickerSheet(bot, onDismiss = { picking = null }) }
    val scroll = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    Scaffold(
        modifier = modifier.nestedScroll(scroll.nestedScrollConnection),
        containerColor = MaterialTheme.colorScheme.surface,
        topBar = {
            LargeFlexibleTopAppBar(
                title = { Text("Radio") },
                subtitle = { Text(homeSubtitle(state, summaries), color = MaterialTheme.colorScheme.onSurfaceVariant) },
                scrollBehavior = scroll,
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surface,
                    scrolledContainerColor = MaterialTheme.colorScheme.surfaceContainer,
                ),
                actions = {
                    if (botCount >= SEARCH_MIN_BOTS || searching) {
                        // One control that opens and closes the field, so the other icons don't shift.
                        IconButton(onClick = { if (searching) closeSearch() else searching = true }) {
                            Icon(
                                painterResource(if (searching) R.drawable.ic_close else R.drawable.ic_search),
                                contentDescription = if (searching) "Close search" else "Search bots",
                            )
                        }
                    }
                    IconButton(onClick = onFeel) { Icon(painterResource(R.drawable.ic_tune), contentDescription = "Feel") }
                    // Setup lives in this menu, not behind a bell that said "Notifications" and showed none (T-288).
                    Box {
                        IconButton(onClick = { menuOpen = true }) { Icon(painterResource(R.drawable.ic_more), contentDescription = "More") }
                        DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                            DropdownMenuItem(
                                text = { Text("Notifications and battery") },
                                onClick = {
                                    menuOpen = false
                                    onSetup()
                                },
                            )
                            if (updates != null) {
                                DropdownMenuItem(
                                    text = { Text("Check for updates") },
                                    onClick = {
                                        menuOpen = false
                                        updates.onCheck()
                                    },
                                )
                                DropdownMenuItem(
                                    text = { Text("Radio ${updates.installedVersion}", color = MaterialTheme.colorScheme.onSurfaceVariant) },
                                    enabled = false,
                                    onClick = {},
                                )
                            }
                        }
                    }
                },
            )
        },
        floatingActionButton = {
            if (callBot != null && onCall != null) CallButton(callBot, callExpanded, onClick = { onCall(callBot) })
        },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            if (updates != null) UpdateBanner(updateState, updates)
            if (searching) BotSearchField(query, onQueryChange = { query = it })
            Box(Modifier.fillMaxWidth().weight(1f)) {
                when (state) {
                    BotsState.Loading -> ShellLoading("Finding your bots…")
                    is BotsState.Failed -> ShellProblem(
                        heading = if (hasKey) "Can't reach your bots" else "Radio isn't set up yet",
                        body = if (hasKey) state.reason else "Radio has no device key yet. Provision it from bjslab (app/install-on-phone.sh).",
                        onRetry = onRetry,
                    )
                    is BotsState.Loaded -> if (state.bots.isEmpty()) EmptyBots() else {
                        val needle = if (searching) query.trim() else ""
                        val shown = if (needle.isEmpty()) state.bots else state.bots.filter { it.name.contains(needle, ignoreCase = true) }
                        LazyColumn(
                            Modifier.fillMaxSize().testTag("bots"),
                            state = listState,
                            // The last row, and the setup card on a short list, stay clear of the call button.
                            contentPadding = PaddingValues(
                                start = 16.dp, end = 16.dp, top = 4.dp,
                                bottom = if (callBot != null) CALL_BUTTON_CLEARANCE else 24.dp,
                            ),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            if (state.offline && needle.isEmpty()) {
                                item(key = "offline") { CenteredOfflineNotice("Offline · showing saved bots", Modifier.padding(bottom = 12.dp), onRetry = onRetry) }
                            }
                            if (showSetupHint && needle.isEmpty()) {
                                item(key = "setup-hint") { SetupHint(onSetup, Modifier.padding(bottom = 14.dp)) }
                            }
                            if (shown.isEmpty()) {
                                item(key = "no-match") {
                                    Text(
                                        "No bot named “$needle”",
                                        style = MaterialTheme.typography.bodyLarge,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.fillMaxWidth().padding(vertical = 32.dp),
                                        textAlign = TextAlign.Center,
                                    )
                                }
                            }
                            itemsIndexed(shown, key = { _, bot -> bot.id }) { index, bot ->
                                BotRow(
                                    bot,
                                    summaries[bot.id] ?: BotSummary(),
                                    now = now,
                                    offline = state.offline,
                                    shape = segmentShape(index, shown.size),
                                    onClick = { onOpen(bot.id) },
                                    onLongClick = { picking = bot },
                                    onBotChat = { onOpenBotChat(bot.id) },
                                    modifier = Modifier.animateItem(),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

/** The bots from which the list is long enough to need search; before that, a field is clutter. */
internal const val SEARCH_MIN_BOTS = 9

/** The list's bottom padding while the call button is up: its 16 dp margin, its 56 dp height and the usual 24 dp. */
private val CALL_BUTTON_CLEARANCE = 96.dp

/**
 * "Call Otto" at thumb height (T-291; PICK.md: "search and 'Call Otto' at thumb height at the bottom"): a call
 * with the default bot is the most common thing Burooj does, and the top bar is out of a one-handed reach. It
 * collapses to its phone icon while the list is read downward, so it doesn't sit over the rows. Collapsed or
 * not it keeps one TalkBack name, and its target is the FAB's 56 dp.
 */
@Composable
private fun CallButton(bot: Bot, expanded: Boolean, onClick: () -> Unit) {
    ExtendedFloatingActionButton(
        onClick = onClick,
        expanded = expanded,
        // The filled accent, not the page-coloured tonal default: it is the one action meant to be found at a glance, and
        // the setup card above it is already primaryContainer.
        containerColor = MaterialTheme.colorScheme.primary,
        contentColor = MaterialTheme.colorScheme.onPrimary,
        icon = { Icon(painterResource(R.drawable.ic_call), contentDescription = null) },
        text = { Text("Call ${bot.name}", maxLines = 1, overflow = TextOverflow.Ellipsis) },
        modifier = Modifier.semantics { contentDescription = "Call ${bot.name}" },
    )
}

/** The search field under the top bar: a full-width pill that takes the keyboard when it opens. */
@Composable
private fun BotSearchField(query: String, onQueryChange: (String) -> Unit, modifier: Modifier = Modifier) {
    val focus = remember { FocusRequester() }
    val focusManager = LocalFocusManager.current
    LaunchedEffect(Unit) { focus.requestFocus() }
    TextField(
        value = query,
        onValueChange = onQueryChange,
        singleLine = true,
        placeholder = { Text("Search bots") },
        leadingIcon = { Icon(painterResource(R.drawable.ic_search), contentDescription = null) },
        shape = CircleShape,
        colors = TextFieldDefaults.colors(
            focusedContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
            unfocusedContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
            focusedIndicatorColor = Color.Transparent,
            unfocusedIndicatorColor = Color.Transparent,
            disabledIndicatorColor = Color.Transparent,
        ),
        // A bot's name is a name: no auto-capital, no autocorrect. Search closes the keyboard, not the field.
        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false, imeAction = ImeAction.Search),
        keyboardActions = KeyboardActions(onSearch = { focusManager.clearFocus() }),
        modifier = modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp).focusRequester(focus).testTag("bot-search"),
    )
}

/** What a bot's face shows on the list: a waiting card first, since it waits on Burooj; else grey while offline. */
internal fun rowPresence(summary: BotSummary, offline: Boolean): BotPresence = when {
    summary.needsYou -> BotPresence.Waiting
    offline -> BotPresence.Offline
    else -> BotPresence.Idle
}

/** One line for the whole list: who needs Burooj, else how much is new, else that all is read. Offline is the pill's to say. */
internal fun homeSubtitle(state: BotsState, summaries: Map<String, BotSummary>): String {
    val bots = (state as? BotsState.Loaded)?.bots ?: return when (state) {
        BotsState.Loading -> "Finding your bots…"
        else -> "Not connected"
    }
    val waiting = bots.filter { summaries[it.id]?.needsYou == true }
    if (waiting.size == 1) return "${waiting.single().name} needs you"
    if (waiting.size > 1) return "${waiting.size} bots need you"
    val unread = bots.sumOf { summaries[it.id]?.unread ?: 0 }
    if (unread > 0) return if (unread == 1) "1 new reply" else "$unread new replies"
    return when (bots.size) {
        1 -> "1 bot · all caught up"
        else -> "${bots.size} bots · all caught up"
    }
}

/**
 * Material 3 Expressive's segmented list: the rows sit in one rounded group, 2 dp apart, the group's outer
 * corners large and the inner ones small.
 */
internal fun segmentShape(index: Int, count: Int): RoundedCornerShape {
    val outer = 24.dp
    val inner = 6.dp
    return RoundedCornerShape(
        topStart = if (index == 0) outer else inner,
        topEnd = if (index == 0) outer else inner,
        bottomStart = if (index == count - 1) outer else inner,
        bottomEnd = if (index == count - 1) outer else inner,
    )
}

@Composable
private fun BotRow(
    bot: Bot,
    summary: BotSummary,
    now: ZonedDateTime,
    offline: Boolean,
    shape: RoundedCornerShape,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    onBotChat: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val unread = summary.unread > 0
    val scheme = MaterialTheme.colorScheme
    // Toned against the row's own surface, once per bot colour rather than on every recomposition.
    val accented = remember(scheme, bot.id, bot.color) { scheme.withAccent(botColor(bot)) }
    val accent = accented.primary
    val presence = rowPresence(summary, offline)
    Surface(
        shape = shape,
        color = MaterialTheme.colorScheme.surfaceContainer,
        modifier = modifier.fillMaxWidth(),
    ) {
        Row(
            // One node for TalkBack: the tap, the long press and what the row says are the same stop.
            Modifier
                .combinedClickable(onClick = onClick, onLongClick = onLongClick, onLongClickLabel = "Change face")
                .semantics { contentDescription = rowDescription(bot, summary, presence) }
                .padding(horizontal = 16.dp, vertical = 14.dp)
                .animateContentSize(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            BotFace(bot, size = 52, presence = presence, decorative = true)
            Spacer(Modifier.width(16.dp))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            bot.name,
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = if (unread || summary.needsYou) FontWeight.Bold else FontWeight.Medium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        if (bot.isDefault) {
                            Spacer(Modifier.width(8.dp))
                            Tag("Default", MaterialTheme.colorScheme.secondaryContainer, MaterialTheme.colorScheme.onSecondaryContainer)
                        }
                    }
                    timeLabel(summary.lastAt, now)?.let { time ->
                        Text(
                            time,
                            style = MaterialTheme.typography.labelMedium,
                            color = if (unread) accent else MaterialTheme.colorScheme.onSurfaceVariant,
                            fontWeight = if (unread) FontWeight.Bold else FontWeight.Normal,
                            modifier = Modifier.padding(start = 8.dp),
                        )
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        lastLineText(bot, summary),
                        style = MaterialTheme.typography.bodyMedium,
                        color = if (unread) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                        // With nothing said, the line is who the bot is, not something it said (T-288).
                        fontStyle = if (summary.lastLine == null) FontStyle.Italic else null,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    when {
                        summary.needsYou -> Tag("Needs you", accent, accented.onPrimary, Modifier.padding(start = 8.dp))
                        unread -> UnreadBadge(summary.unread, accent, accented.onPrimary, Modifier.padding(start = 8.dp))
                    }
                }
                // The bot's Bot Chat (T-268), its own conversation: a second stop beside the row's own. It sits
                // under the last line, not in the trailing slot, where it took ~120 dp of the name and the line.
                // Every row may offer one, so a screen reader hears whose it is.  (T-286, T-288)
                if (bot.botChat) {
                    AssistChip(
                        onClick = onBotChat,
                        label = { Text("Bot Chat") },
                        colors = AssistChipDefaults.assistChipColors(
                            containerColor = MaterialTheme.colorScheme.secondaryContainer,
                            labelColor = MaterialTheme.colorScheme.onSecondaryContainer,
                        ),
                        border = null,
                        modifier = Modifier.semantics { contentDescription = "Bot Chat with ${bot.name}" },
                    )
                }
            }
        }
    }
}

@Composable
private fun lastLineText(bot: Bot, summary: BotSummary) = buildAnnotatedString {
    val line = summary.lastLine
    if (line == null) {
        append(bot.description?.takeIf { it.isNotBlank() } ?: "No messages yet")
        return@buildAnnotatedString
    }
    if (summary.lastFromBurooj) withStyle(androidx.compose.ui.text.SpanStyle(fontWeight = FontWeight.Medium)) { append("You: ") }
    append(line)
}

private fun rowDescription(bot: Bot, summary: BotSummary, presence: BotPresence): String = buildString {
    append(bot.name)
    // "Needs you" already says the bot is waiting.
    if (presence != BotPresence.Waiting) append(", ${presence.spoken.lowercase().removeSuffix("…")}")
    if (summary.needsYou) append(", needs you")
    if (summary.unread > 0) append(", ${summary.unread} unread")
}

@Composable
private fun Tag(text: String, container: Color, content: Color, modifier: Modifier = Modifier) {
    Surface(shape = CircleShape, color = container, contentColor = content, modifier = modifier) {
        Text(text, style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold, modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp))
    }
}

@Composable
private fun UnreadBadge(count: Int, container: Color, content: Color, modifier: Modifier = Modifier) {
    Surface(shape = CircleShape, color = container, contentColor = content, modifier = modifier.defaultMinSize(minWidth = 22.dp, minHeight = 22.dp)) {
        Box(contentAlignment = Alignment.Center, modifier = Modifier.padding(horizontal = 6.dp)) {
            Text(if (count > 99) "99+" else "$count", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold)
        }
    }
}

/** The card that asks Burooj to set up notifications, until he has. */
@Composable
private fun SetupHint(onSetup: () -> Unit, modifier: Modifier = Modifier) {
    Surface(
        shape = MaterialTheme.shapes.extraLarge,
        color = MaterialTheme.colorScheme.primaryContainer,
        contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
        modifier = modifier.fillMaxWidth(),
    ) {
        Row(Modifier.clickable(onClick = onSetup).padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
            Surface(shape = CircleShape, color = MaterialTheme.colorScheme.primary, contentColor = MaterialTheme.colorScheme.onPrimary) {
                Icon(painterResource(R.drawable.ic_notifications), contentDescription = null, Modifier.padding(10.dp).size(20.dp))
            }
            Spacer(Modifier.width(16.dp))
            Column {
                Text("Get replies when Radio is closed", style = MaterialTheme.typography.titleSmall)
                Text("Set up notifications and the battery settings that keep them coming.", style = MaterialTheme.typography.bodyMedium)
            }
        }
    }
}

/**
 * When the newest line was said, as short as it can be: the time today, "Yesterday", the weekday within a
 * week, else the date. Null when the stored time can't be read.
 */
internal fun timeLabel(at: String?, now: ZonedDateTime, locale: Locale = Locale.getDefault()): String? {
    val instant = at?.let { runCatching { Instant.parse(it) }.getOrNull() } ?: return null
    val zone: ZoneId = now.zone
    val then = instant.atZone(zone).toLocalDate()
    val today = now.toLocalDate()
    val days = ChronoUnit.DAYS.between(then, today)
    return when {
        days <= 0L -> DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT).withLocale(locale).format(instant.atZone(zone))
        days == 1L -> "Yesterday"
        days < 7L -> DateTimeFormatter.ofPattern("EEE", locale).format(then)
        else -> DateTimeFormatter.ofPattern("d MMM", locale).format(then)
    }
}
