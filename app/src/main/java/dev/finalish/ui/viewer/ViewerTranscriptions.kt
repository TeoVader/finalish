package dev.finalish.ui.viewer

import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import dev.finalish.R
import dev.finalish.core.media.TranscriptCue
import dev.finalish.core.media.TranscriptParser
import dev.finalish.core.model.Transcription
import dev.finalish.core.network.userMessage
import dev.finalish.core.transfer.isTransient
import dev.finalish.core.util.Format
import dev.finalish.core.util.runCatchingCancellable
import java.io.File
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Loads and manages transcription tracks, closed captions, search, seek, and export for the
 * currently opened file in [ViewerViewModel].
 */
internal class ViewerTranscriptions(
    private val session: ViewerSession,
    /** Waits before asking again for the tracks, after a failure that may pass. */
    private val retryDelaysMs: List<Long> = listOf(5_000, 20_000, 60_000, 180_000),
) {
    private var tracksJob: Job? = null
    private var cuesJob: Job? = null
    private var exportJob: Job? = null
    private var loadedFileId: String? = null
    private var loadedCuesKey: String? = null

    fun reset() {
        tracksJob?.cancel()
        cuesJob?.cancel()
        exportJob?.cancel()
        loadedFileId = null
        loadedCuesKey = null
        session.state.update { s ->
            s.copy(
                transcript = TranscriptState(),
                tab = if (s.tab == PanelTab.Transcript) PanelTab.Comments else s.tab,
            )
        }
    }

    /** Loads transcription track metadata for [fileId] if not already loaded. */
    fun load(fileId: String, force: Boolean = false) {
        if (!force && loadedFileId == fileId) return
        loadedFileId = fileId
        tracksJob?.cancel()
        cuesJob?.cancel()
        loadedCuesKey = null
        session.state.update { it.copy(transcript = it.transcript.copy(loading = true)) }
        tracksJob = session.scope.launch {
            suspend fun read() = runCatchingCancellable { session.repo.transcriptions(session.account, fileId) }
            var result = read()
            // Without tracks there is no button to retry from, and the file is read only once or twice.
            for (wait in retryDelaysMs) {
                if (result.exceptionOrNull()?.isTransient() != true || loadedFileId != fileId) break
                session.state.update { it.copy(transcript = it.transcript.copy(loading = false)) }
                // Back online, the next read of the file needn't wait for this. After an answer from
                // the server it must: the file is read every few seconds while it is being prepared.
                if (result.exceptionOrNull() is IOException) loadedFileId = null
                delay(wait)
                loadedFileId = fileId
                result = read()
            }
            if (loadedFileId != fileId) return@launch
            result.onSuccess { tracks ->
                val prev = session.state.value.transcript
                val ready = tracks.filter { it.isReady }
                val selectedId = if (ready.isNotEmpty()) {
                    prev.selectedTrackId?.takeIf { id -> ready.any { it.id == id } } ?: ready.first().id
                } else {
                    prev.selectedTrackId?.takeIf { id -> tracks.any { it.id == id } } ?: tracks.firstOrNull()?.id
                }
                session.state.update {
                    it.copy(
                        tab = if (tracks.isEmpty() && it.tab == PanelTab.Transcript) PanelTab.Comments else it.tab,
                        transcript = it.transcript.copy(
                            tracks = tracks,
                            loading = false,
                            selectedTrackId = selectedId,
                            // A translation and its text belong to the track they were picked on.
                            cues = if (selectedId == prev.selectedTrackId) it.transcript.cues else emptyList(),
                            selectedLocale = it.transcript.selectedLocale.takeIf { selectedId == prev.selectedTrackId },
                            captionsEnabled = it.transcript.captionsEnabled && ready.isNotEmpty(),
                        ),
                    )
                }
                val now = session.state.value
                if (now.transcript.captionsEnabled || now.tab == PanelTab.Transcript) {
                    ensureCuesLoaded()
                }
            }.onFailure { err ->
                // Experimental endpoint may be unavailable on some accounts/plans: degrade quietly.
                // Never reached the server: the next read of the file tries again. A refusal, or a server
                // that kept failing, stays as it is until the viewer is opened again or refreshed.
                if (err is IOException) loadedFileId = null
                dev.finalish.core.util.AppLog.i("Transcriptions unavailable for $fileId: ${err.javaClass.simpleName}")
                session.state.update {
                    it.copy(transcript = it.transcript.copy(loading = false))
                }
            }
        }
    }

    fun refresh() {
        val fileId = session.state.value.file?.id ?: return
        load(fileId, force = true)
    }

    fun ensureCuesLoaded(force: Boolean = false) {
        val t = session.state.value.transcript
        val track = t.selectedTrack?.takeIf { it.isReady } ?: return
        val locale = t.selectedLocale?.takeIf { !it.equals(track.locale, ignoreCase = true) }
        val key = "${track.id}:${locale.orEmpty()}:${track.updatedAt.orEmpty()}"
        if (!force && loadedCuesKey == key && (t.cues.isNotEmpty() || t.cuesLoading)) return
        loadedCuesKey = key
        cuesJob?.cancel()
        session.state.update {
            it.copy(transcript = it.transcript.copy(cuesLoading = true, cuesError = null))
        }
        cuesJob = session.scope.launch {
            val result = runCatchingCancellable {
                val raw = session.repo.downloadTranscriptionText(
                    account = session.account,
                    transcriptionId = track.id,
                    format = "vtt",
                    locale = locale,
                    versionStamp = track.updatedAt,
                )
                withContext(Dispatchers.Default) {
                    TranscriptParser.parseWebVtt(raw)
                }
            }
            if (loadedCuesKey != key) return@launch
            result.onSuccess { cues ->
                session.state.update {
                    it.copy(transcript = it.transcript.copy(cues = cues, cuesLoading = false, cuesError = null))
                }
            }.onFailure { err ->
                loadedCuesKey = null
                val message = err.userMessage(session.app)
                // The CC button would stay on with nothing on screen: say why and turn it off.
                val captionsWereOn = session.state.value.transcript.captionsEnabled
                session.state.update {
                    it.copy(
                        transcript = it.transcript.copy(
                            captionsEnabled = false,
                            cuesLoading = false,
                            cuesError = message,
                        ),
                    )
                }
                if (captionsWereOn) session.messages.tryEmit(message)
            }
        }
    }

    fun toggleCaptions() {
        setCaptionsEnabled(!session.state.value.transcript.captionsEnabled)
    }

    fun setCaptionsEnabled(enabled: Boolean) {
        val t = session.state.value.transcript
        if (enabled && !t.hasReadyTracks) return
        val selectedId = t.selectedTrackId ?: t.readyTracks.firstOrNull()?.id
        session.state.update {
            it.copy(transcript = it.transcript.copy(captionsEnabled = enabled, selectedTrackId = selectedId))
        }
        if (enabled) ensureCuesLoaded()
    }

    fun selectTrack(trackId: String, enableCaptions: Boolean? = null) {
        val t = session.state.value.transcript
        if (t.tracks.none { it.id == trackId }) return
        loadedCuesKey = null
        session.state.update {
            it.copy(
                transcript = it.transcript.copy(
                    selectedTrackId = trackId,
                    selectedLocale = null,
                    cues = emptyList(),
                    cuesError = null,
                    captionsEnabled = enableCaptions ?: it.transcript.captionsEnabled,
                ),
            )
        }
        ensureCuesLoaded(force = true)
    }

    fun selectLocale(locale: String?) {
        val t = session.state.value.transcript
        val track = t.selectedTrack ?: return
        val effective = locale?.takeIf { !it.equals(track.locale, ignoreCase = true) }
        if (effective == t.selectedLocale) return
        loadedCuesKey = null
        session.state.update {
            it.copy(
                transcript = it.transcript.copy(
                    selectedLocale = effective,
                    cues = emptyList(),
                    cuesError = null,
                ),
            )
        }
        ensureCuesLoaded(force = true)
    }

    fun setQuery(query: String) {
        session.state.update { it.copy(transcript = it.transcript.copy(query = query)) }
    }

    fun seekToCue(cue: TranscriptCue) {
        session.player.seekTo(cue.startMs)
    }

    fun export(format: TranscriptExportFormat) {
        val s = session.state.value
        if (!s.access.download || s.file?.mediaLinks?.original?.hasDownload != true) return
        val track = s.transcript.selectedTrack?.takeIf { it.isReady } ?: return
        val locale = s.transcript.selectedLocale?.takeIf { !it.equals(track.locale, ignoreCase = true) }
        exportJob?.cancel()
        session.state.update { it.copy(transcript = it.transcript.copy(exporting = true)) }
        exportJob = session.scope.launch {
            val result = runCatchingCancellable {
                val content = session.repo.downloadTranscriptionText(
                    account = session.account,
                    transcriptionId = track.id,
                    format = format.apiFormat,
                    locale = locale,
                    versionStamp = track.updatedAt,
                )
                val langSuffix = (locale ?: track.locale).takeIf { it.isNotBlank() }?.let { "_$it" }.orEmpty()
                prepareTranscriptExportIntent(session.app, s.displayName, langSuffix, format, content)
            }
            session.state.update { it.copy(transcript = it.transcript.copy(exporting = false)) }
            result.onSuccess { chooser ->
                session.app.startActivity(chooser)
            }.onFailure { err ->
                session.messages.tryEmit(err.userMessage(session.app))
            }
        }
    }
}

internal suspend fun prepareTranscriptExportIntent(
    context: Context,
    fileName: String,
    langSuffix: String,
    format: TranscriptExportFormat,
    content: String,
): Intent {
    // Cleaned on its own and kept whole: a long file name must not push the language out.
    val suffix = Format.safeFileName("t$langSuffix").drop(1).take(40)
    val base = Format.safeFileName(fileName.substringBeforeLast('.'), "transcript").take(120 - suffix.length).trimEnd('.', ' ')
    val outName = "$base$suffix.${format.extension}"
    val uri = withContext(Dispatchers.IO) {
        val dir = File(context.cacheDir, "exports").apply { mkdirs() }
        val out = File(dir, outName)
        out.writeText(content)
        runCatching {
            FileProvider.getUriForFile(context, context.packageName + ".files", out)
        }.getOrNull()
    }
    val intent = if (uri != null) {
        Intent(Intent.ACTION_SEND).apply {
            type = format.mimeType
            putExtra(Intent.EXTRA_SUBJECT, outName)
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    } else {
        Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, outName)
            putExtra(Intent.EXTRA_TEXT, content)
        }
    }
    val title = context.getString(R.string.viewer_transcript_export)
    return Intent.createChooser(intent, title).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
}
