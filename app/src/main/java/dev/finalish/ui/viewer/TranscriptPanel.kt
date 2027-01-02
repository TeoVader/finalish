package dev.finalish.ui.viewer

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ClosedCaption
import androidx.compose.material.icons.rounded.ClosedCaptionOff
import androidx.compose.material.icons.rounded.IosShare
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Subtitles
import androidx.compose.material.icons.rounded.Translate
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.finalish.R
import dev.finalish.core.media.TranscriptCue
import dev.finalish.core.media.TranscriptParser
import dev.finalish.core.model.Transcription
import dev.finalish.ui.components.EmptyState
import dev.finalish.ui.components.ErrorState
import dev.finalish.ui.components.SecondaryButton
import dev.finalish.ui.components.pressable
import dev.finalish.ui.theme.Palette
import dev.finalish.ui.theme.TimecodeStyle
import java.util.Locale

@Composable
fun TranscriptPanel(
    state: TranscriptState,
    positionMs: () -> Long,
    timeLabel: (Long) -> String,
    showCaptionsToggle: Boolean,
    canExport: Boolean,
    onQuery: (String) -> Unit,
    onSeek: (TranscriptCue) -> Unit,
    onSelectTrack: (String) -> Unit,
    onSelectLocale: (String?) -> Unit,
    onToggleCaptions: () -> Unit,
    onExport: (TranscriptExportFormat) -> Unit,
    onRefresh: () -> Unit,
    onRetry: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val listState = rememberLazyListState()
    val filteredCues = remember(state.cues, state.query) { state.filteredCues }
    val activeCue by remember(filteredCues) {
        derivedStateOf { TranscriptParser.activeCueAt(filteredCues, positionMs()) }
    }

    // Auto-scroll to the active cue while playing unless the user is searching or manually dragging.
    val followed = remember(filteredCues) { longArrayOf(-1L, -1L) } // cue index, position
    LaunchedEffect(activeCue?.index, state.query) {
        val active = activeCue ?: return@LaunchedEffect
        val at = positionMs()
        val returned = TranscriptParser.returnsToEarlierCue(followed[0].toInt(), followed[1], active.index, at)
        followed[1] = at
        if (returned) return@LaunchedEffect
        followed[0] = active.index.toLong()
        if (state.query.isNotBlank() || listState.isScrollInProgress) return@LaunchedEffect
        val idx = filteredCues.indexOfFirst { it.index == active.index }
        if (idx >= 0) {
            val visible = listState.layoutInfo.visibleItemsInfo
            val isVisible = visible.any { it.index == idx }
            if (!isVisible) listState.animateScrollToItem((idx - 1).coerceAtLeast(0))
        }
    }

    Column(modifier.fillMaxSize()) {
        if (state.hasReadyTracks) {
            TranscriptToolbar(
                state = state,
                showCaptionsToggle = showCaptionsToggle,
                canExport = canExport,
                onSelectTrack = onSelectTrack,
                onSelectLocale = onSelectLocale,
                onToggleCaptions = onToggleCaptions,
                onExport = onExport,
            )
            TranscriptSearchBar(
                query = state.query,
                matchCount = if (state.query.isNotBlank()) filteredCues.size else null,
                onQuery = onQuery,
            )
        }

        when {
            state.isGenerating -> {
                Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        CircularProgressIndicator(Modifier.size(28.dp), color = Palette.Accent, strokeWidth = 2.5.dp)
                        Text(
                            stringResource(R.string.viewer_transcript_generating_title),
                            style = MaterialTheme.typography.titleSmall,
                            color = Palette.Text,
                        )
                        Text(
                            stringResource(R.string.viewer_transcript_generating_body),
                            style = MaterialTheme.typography.bodySmall,
                            color = Palette.TextSecondary,
                        )
                        SecondaryButton(
                            label = stringResource(R.string.viewer_transcript_refresh),
                            onClick = onRefresh,
                            icon = Icons.Rounded.Refresh,
                        )
                    }
                }
            }
            !state.hasReadyTracks && !state.loading -> {
                Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
                    EmptyState(
                        icon = Icons.Rounded.Subtitles,
                        title = stringResource(R.string.viewer_transcript_unavailable_title),
                        message = stringResource(R.string.viewer_transcript_unavailable_body),
                    )
                }
            }
            state.cuesLoading && state.cues.isEmpty() -> {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(Modifier.size(26.dp), color = Palette.Accent, strokeWidth = 2.5.dp)
                }
            }
            state.cuesError != null && state.cues.isEmpty() -> {
                Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
                    ErrorState(state.cuesError, onRetry = onRetry)
                }
            }
            filteredCues.isEmpty() -> {
                Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
                    EmptyState(
                        icon = if (state.query.isNotBlank()) Icons.Rounded.Search else Icons.Rounded.Subtitles,
                        title = stringResource(
                            if (state.query.isNotBlank()) R.string.viewer_transcript_no_matches else R.string.viewer_transcript_empty,
                        ),
                    )
                }
            }
            else -> {
                LazyColumn(
                    state = listState,
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.fillMaxSize(),
                ) {
                    items(filteredCues, key = { it.index }) { cue ->
                        val isActive = activeCue?.index == cue.index
                        TranscriptCueRow(
                            cue = cue,
                            timeText = timeLabel(cue.startMs),
                            active = isActive,
                            onClick = { onSeek(cue) },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun TranscriptToolbar(
    state: TranscriptState,
    showCaptionsToggle: Boolean,
    canExport: Boolean,
    onSelectTrack: (String) -> Unit,
    onSelectLocale: (String?) -> Unit,
    onToggleCaptions: () -> Unit,
    onExport: (TranscriptExportFormat) -> Unit,
) {
    var trackMenu by remember { mutableStateOf(false) }
    var localeMenu by remember { mutableStateOf(false) }
    var exportMenu by remember { mutableStateOf(false) }
    val selected = state.selectedTrack

    Row(
        Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = 12.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (selected != null) {
            Box {
                val trackLabel = selected.displayName.ifBlank { localeDisplayName(selected.locale) }
                Row(
                    Modifier
                        .clip(RoundedCornerShape(10.dp))
                        .background(Palette.Surface2)
                        .pressable({ if (state.readyTracks.size > 1) trackMenu = true }, enabled = state.readyTracks.size > 1, scaleTo = 0.95f)
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(Icons.Rounded.Subtitles, null, tint = Palette.TextSecondary, modifier = Modifier.size(15.dp))
                    Spacer(Modifier.width(5.dp))
                    Text(
                        trackLabel,
                        style = MaterialTheme.typography.labelMedium,
                        color = Palette.Text,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (state.readyTracks.size > 1) {
                        Spacer(Modifier.width(2.dp))
                        Icon(Icons.Rounded.KeyboardArrowDown, null, tint = Palette.TextTertiary, modifier = Modifier.size(15.dp))
                    }
                }
                DropdownMenu(
                    trackMenu,
                    onDismissRequest = { trackMenu = false },
                    shape = dev.finalish.ui.theme.MenuShape,
                    containerColor = Palette.Surface3,
                ) {
                    state.readyTracks.forEach { tr ->
                        DropdownMenuItem(
                            text = {
                                Column {
                                    Text(tr.displayName.ifBlank { localeDisplayName(tr.locale) })
                                    if (tr.locale.isNotBlank()) {
                                        Text(tr.locale, style = MaterialTheme.typography.bodySmall, color = Palette.TextTertiary)
                                    }
                                }
                            },
                            trailingIcon = { if (tr.id == selected.id) Icon(Icons.Rounded.Check, null, tint = Palette.Accent) },
                            onClick = { trackMenu = false; onSelectTrack(tr.id) },
                        )
                    }
                }
            }

            // Translation locale selector
            Box {
                val activeLocaleLabel = state.selectedLocale?.let(::localeDisplayName)
                    ?: stringResource(R.string.viewer_transcript_original_locale)
                val translateDesc = stringResource(R.string.viewer_transcript_translate)
                Row(
                    Modifier
                        .clip(RoundedCornerShape(10.dp))
                        .background(if (state.selectedLocale != null) Palette.AccentContainer else Palette.Surface2)
                        .pressable({ localeMenu = true }, scaleTo = 0.95f)
                        .semantics { contentDescription = translateDesc }
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        Icons.Rounded.Translate,
                        null,
                        tint = if (state.selectedLocale != null) Palette.AccentBright else Palette.TextSecondary,
                        modifier = Modifier.size(15.dp),
                    )
                    Spacer(Modifier.width(5.dp))
                    Text(
                        activeLocaleLabel,
                        style = MaterialTheme.typography.labelMedium,
                        color = if (state.selectedLocale != null) Palette.AccentBright else Palette.TextSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(Modifier.width(2.dp))
                    Icon(Icons.Rounded.KeyboardArrowDown, null, tint = Palette.TextTertiary, modifier = Modifier.size(15.dp))
                }
                DropdownMenu(
                    localeMenu,
                    onDismissRequest = { localeMenu = false },
                    shape = dev.finalish.ui.theme.MenuShape,
                    containerColor = Palette.Surface3,
                ) {
                    DropdownMenuItem(
                        text = {
                            Text(
                                stringResource(
                                    R.string.viewer_transcript_original_locale_detail,
                                    selected.locale.ifBlank { "—" },
                                ),
                            )
                        },
                        trailingIcon = { if (state.selectedLocale == null) Icon(Icons.Rounded.Check, null, tint = Palette.Accent) },
                        onClick = { localeMenu = false; onSelectLocale(null) },
                    )
                    Transcription.SUPPORTED_TRANSLATION_LOCALES.forEach { code ->
                        if (!code.equals(selected.locale, ignoreCase = true)) {
                            DropdownMenuItem(
                                text = { Text(localeDisplayName(code)) },
                                trailingIcon = { if (state.selectedLocale == code) Icon(Icons.Rounded.Check, null, tint = Palette.Accent) },
                                onClick = { localeMenu = false; onSelectLocale(code) },
                            )
                        }
                    }
                }
            }
        }

        if (showCaptionsToggle) {
            val ccOn = state.captionsEnabled
            val ccDesc = stringResource(if (ccOn) R.string.viewer_cc_on else R.string.viewer_cc_off)
            Row(
                Modifier
                    .clip(RoundedCornerShape(10.dp))
                    .background(if (ccOn) Palette.AccentContainer else Palette.Surface2)
                    .pressable(onToggleCaptions, scaleTo = 0.95f)
                    .semantics(mergeDescendants = true) {
                        contentDescription = ccDesc
                        toggleableState = ToggleableState(ccOn)
                    }
                    .padding(horizontal = 10.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    if (ccOn) Icons.Rounded.ClosedCaption else Icons.Rounded.ClosedCaptionOff,
                    null,
                    tint = if (ccOn) Palette.AccentBright else Palette.TextSecondary,
                    modifier = Modifier.size(16.dp),
                )
                Spacer(Modifier.width(4.dp))
                Text(
                    stringResource(R.string.viewer_cc_short),
                    style = MaterialTheme.typography.labelMedium,
                    color = if (ccOn) Palette.AccentBright else Palette.TextSecondary,
                )
            }
        }

        if (canExport && selected != null) {
            Box {
                Row(
                    Modifier
                        .clip(RoundedCornerShape(10.dp))
                        .background(Palette.Surface2)
                        .pressable({ if (!state.exporting) exportMenu = true }, enabled = !state.exporting, scaleTo = 0.95f)
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (state.exporting) {
                        CircularProgressIndicator(Modifier.size(14.dp), color = Palette.Accent, strokeWidth = 2.dp)
                    } else {
                        Icon(Icons.Rounded.IosShare, null, tint = Palette.TextSecondary, modifier = Modifier.size(15.dp))
                    }
                    Spacer(Modifier.width(4.dp))
                    Text(
                        stringResource(R.string.viewer_transcript_export),
                        style = MaterialTheme.typography.labelMedium,
                        color = Palette.TextSecondary,
                    )
                }
                DropdownMenu(
                    exportMenu,
                    onDismissRequest = { exportMenu = false },
                    shape = dev.finalish.ui.theme.MenuShape,
                    containerColor = Palette.Surface3,
                ) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.viewer_transcript_export_srt)) },
                        onClick = { exportMenu = false; onExport(TranscriptExportFormat.Srt) },
                    )
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.viewer_transcript_export_vtt)) },
                        onClick = { exportMenu = false; onExport(TranscriptExportFormat.Vtt) },
                    )
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.viewer_transcript_export_txt)) },
                        onClick = { exportMenu = false; onExport(TranscriptExportFormat.Txt) },
                    )
                }
            }
        }
    }
}

@Composable
private fun TranscriptSearchBar(
    query: String,
    matchCount: Int?,
    onQuery: (String) -> Unit,
) {
    val onTextFocus = LocalViewerTextFocus.current
    val focusToken = remember { Any() }
    DisposableEffect(Unit) {
        onDispose { onTextFocus(focusToken, false) }
    }
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 6.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(Palette.Surface2)
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.Rounded.Search, null, tint = Palette.TextTertiary, modifier = Modifier.size(18.dp))
        Spacer(Modifier.width(8.dp))
        Box(Modifier.weight(1f)) {
            if (query.isEmpty()) {
                Text(
                    stringResource(R.string.viewer_transcript_search_placeholder),
                    style = MaterialTheme.typography.bodyMedium,
                    color = Palette.TextTertiary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            BasicTextField(
                value = query,
                onValueChange = onQuery,
                singleLine = true,
                textStyle = MaterialTheme.typography.bodyMedium.copy(color = Palette.Text),
                cursorBrush = SolidColor(Palette.Accent),
                modifier = Modifier
                    .fillMaxWidth()
                    .onFocusChanged { onTextFocus(focusToken, it.isFocused) },
            )
        }
        if (matchCount != null) {
            Text(
                "$matchCount",
                style = MaterialTheme.typography.labelMedium,
                color = Palette.TextTertiary,
                modifier = Modifier.padding(horizontal = 6.dp),
            )
        }
        if (query.isNotEmpty()) {
            Box(
                Modifier
                    .size(28.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .pressable({ onQuery("") }, scaleTo = 0.85f),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    Icons.Rounded.Close,
                    stringResource(R.string.viewer_transcript_clear_search),
                    tint = Palette.TextSecondary,
                    modifier = Modifier.size(16.dp),
                )
            }
        }
    }
}

@Composable
internal fun TranscriptCueRow(
    cue: TranscriptCue,
    timeText: String,
    active: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val bg = if (active) Palette.AccentContainer.copy(alpha = 0.55f) else Palette.Surface1
    val borderColor = if (active) Palette.Accent.copy(alpha = 0.7f) else Color.Transparent
    Column(
        modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(bg)
            .border(1.dp, borderColor, RoundedCornerShape(12.dp))
            .pressable(onClick, scaleTo = 0.98f)
            .padding(horizontal = 12.dp, vertical = 10.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                text = timeText,
                style = TimecodeStyle,
                color = if (active) Palette.AccentBright else Palette.TextTertiary,
            )
            if (!cue.speaker.isNullOrBlank()) {
                Text(
                    text = cue.speaker,
                    style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                    color = if (active) Palette.Text else Palette.TextSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Spacer(Modifier.height(4.dp))
        Text(
            text = cue.text,
            style = MaterialTheme.typography.bodyMedium,
            color = Palette.Text,
        )
    }
}

internal fun localeDisplayName(bcp47: String): String {
    if (bcp47.isBlank()) return ""
    val loc = Locale.forLanguageTag(bcp47)
    val name = loc.getDisplayName(Locale.getDefault())
    return name.takeIf { it.isNotBlank() && !it.equals(bcp47, ignoreCase = true) }
        ?.replaceFirstChar { it.titlecase(Locale.getDefault()) }
        ?: bcp47
}
