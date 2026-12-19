package com.luqman.luckysaver.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.luqman.luckysaver.App
import com.luqman.luckysaver.core.ResolveException
import com.luqman.luckysaver.core.YtLinkParser
import com.luqman.luckysaver.core.YtPlaylistParser
import com.luqman.luckysaver.core.YtChannelParser
import com.luqman.luckysaver.data.WatchedChannel
import com.luqman.luckysaver.youtube.ChannelWatchWorker
import com.luqman.luckysaver.youtube.YtChannel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn
import com.luqman.luckysaver.youtube.YtPlaylist
import com.luqman.luckysaver.youtube.YtDownloadWorker
import com.luqman.luckysaver.youtube.YtFormat
import com.luqman.luckysaver.youtube.YtVideo
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

sealed interface YtLookupState {
    /** A channel found, ready to be watched. */
    data class ChannelReady(val channel: YtChannel, val audioOnly: Boolean, val alreadyWatching: Boolean) : YtLookupState

    /** A playlist read, with the videos ticked for saving. */
    data class PlaylistReady(
        val playlist: YtPlaylist,
        val selected: Set<String>,
        val audioOnly: Boolean,
        val savedVideo: Set<String>,
        val savedAudio: Set<String>,
    ) : YtLookupState {
        val saved: Set<String> get() = if (audioOnly) savedAudio else savedVideo
    }

    data object Idle : YtLookupState
    data object Loading : YtLookupState
    data class Error(val message: String) : YtLookupState
    data class Ready(
        val video: YtVideo,
        val selected: YtFormat,
        /** Keys from [YtDownloadWorker.keyFor] already in the library: video, audio, or both. */
        val saved: Set<String>,
    ) : YtLookupState
}

/** The YouTube paste sheet: look a link up, pick a quality or audio, queue it. */
class YouTubeViewModel(application: Application) : AndroidViewModel(application) {
    private val app = application as App
    private var lookupJob: Job? = null

    private val _input = MutableStateFlow("")
    val input: StateFlow<String> = _input.asStateFlow()

    private val _state = MutableStateFlow<YtLookupState>(YtLookupState.Idle)
    val state: StateFlow<YtLookupState> = _state.asStateFlow()

    private val _sheetOpen = MutableStateFlow(false)
    val sheetOpen: StateFlow<Boolean> = _sheetOpen.asStateFlow()

    private val _message = MutableStateFlow<String?>(null)
    val message: StateFlow<String?> = _message.asStateFlow()

    fun openSheet() { _sheetOpen.value = true }

    /** A link handed over from a share, the clipboard or the Instagram sheet. */
    fun open(link: String) {
        _sheetOpen.value = true
        _input.value = link
        lookup()
    }

    fun closeSheet() {
        _sheetOpen.value = false
        lookupJob?.cancel()
        _state.value = YtLookupState.Idle
        _input.value = ""
    }

    /** Same rule as the Instagram sheet: a paste is looked up at once, typing is not. */
    fun onInput(text: String) {
        val pasted = text.length - _input.value.length >= PASTE_MIN_CHARS
        _input.value = text
        if (pasted && (YtLinkParser.parse(text) != null || YtPlaylistParser.parse(text) != null ||
                YtChannelParser.parse(text) != null)) lookup()
        else if (_state.value !is YtLookupState.Loading) _state.value = YtLookupState.Idle
    }

    fun lookup() {
        val listId = YtPlaylistParser.parse(_input.value)
        if (listId != null && YtLinkParser.parse(_input.value) == null) {
            lookupPlaylist(listId)
            return
        }
        val channelUrl = YtChannelParser.parse(_input.value)
        if (channelUrl != null && YtLinkParser.parse(_input.value) == null) {
            lookupChannel(channelUrl)
            return
        }
        val link = YtLinkParser.parse(_input.value) ?: run {
            _state.value = YtLookupState.Error("That isn't a YouTube video, Short, playlist, channel or YouTube Music link")
            return
        }
        lookupJob?.cancel()
        _state.value = YtLookupState.Loading
        lookupJob = viewModelScope.launch {
            _state.value = try {
                val video = app.youtube.lookup(link)
                val saved = app.db.downloads().presentKeys(
                    listOf(YtDownloadWorker.keyFor(link.videoId, false), YtDownloadWorker.keyFor(link.videoId, true)),
                ).toSet()
                YtLookupState.Ready(video, defaultFormat(video), saved)
            } catch (e: ResolveException) {
                YtLookupState.Error(e.message ?: "Couldn't read that video")
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                YtLookupState.Error(e.message ?: e.javaClass.simpleName)
            }
        }
    }

    /** Channels being watched, for the Settings list. */
    val channels: StateFlow<List<WatchedChannel>> = app.db.channels().observeAll()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    private fun lookupChannel(pageUrl: String) {
        lookupJob?.cancel()
        _state.value = YtLookupState.Loading
        lookupJob = viewModelScope.launch {
            _state.value = try {
                val channel = app.youtube.channel(pageUrl)
                val watching = app.db.channels().all().any { it.channelId == channel.id }
                YtLookupState.ChannelReady(channel, audioOnly = false, alreadyWatching = watching)
            } catch (e: ResolveException) {
                YtLookupState.Error(e.message ?: "Couldn't read that channel")
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                YtLookupState.Error(e.message ?: e.javaClass.simpleName)
            }
        }
    }

    fun setChannelAudio(audioOnly: Boolean) = _state.update { s ->
        if (s is YtLookupState.ChannelReady) s.copy(audioOnly = audioOnly) else s
    }

    fun watchChannel() {
        val s = _state.value as? YtLookupState.ChannelReady ?: return
        if (s.alreadyWatching) return
        viewModelScope.launch {
            app.db.channels().upsert(
                WatchedChannel(
                    channelId = s.channel.id, name = s.channel.name, avatarUrl = s.channel.avatarUrl,
                    audioOnly = s.audioOnly, addedAt = System.currentTimeMillis(),
                )
            )
            ChannelWatchWorker.sync(getApplication(), watching = true)
            _message.value = "Watching " + s.channel.name + ". New uploads save on their own from now on."
            closeSheet()
        }
    }

    fun stopWatching(channelId: String) {
        viewModelScope.launch {
            app.db.channels().delete(channelId)
            if (app.db.channels().count() == 0) ChannelWatchWorker.sync(getApplication(), watching = false)
        }
    }

    private fun lookupPlaylist(listId: String) {
        lookupJob?.cancel()
        _state.value = YtLookupState.Loading
        lookupJob = viewModelScope.launch {
            _state.value = try {
                val playlist = app.youtube.playlist(listId)
                val ids = playlist.entries.map { it.link.videoId }
                val present = app.db.downloads().presentKeys(
                    ids.map { YtDownloadWorker.keyFor(it, false) } + ids.map { YtDownloadWorker.keyFor(it, true) },
                ).toSet()
                val savedVideo = ids.filter { YtDownloadWorker.keyFor(it, false) in present }.toSet()
                val savedAudio = ids.filter { YtDownloadWorker.keyFor(it, true) in present }.toSet()
                YtLookupState.PlaylistReady(
                    playlist, selected = ids.toSet() - savedVideo, audioOnly = false,
                    savedVideo = savedVideo, savedAudio = savedAudio,
                )
            } catch (e: ResolveException) {
                YtLookupState.Error(e.message ?: "Couldn't read that playlist")
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                YtLookupState.Error(e.message ?: e.javaClass.simpleName)
            }
        }
    }

    fun togglePlaylistItem(videoId: String) = _state.update { s ->
        if (s !is YtLookupState.PlaylistReady) s
        else s.copy(selected = if (videoId in s.selected) s.selected - videoId else s.selected + videoId)
    }

    /** All on ticks every video not already saved in the chosen form; off clears the lot. */
    fun selectAllPlaylist(all: Boolean) = _state.update { s ->
        if (s !is YtLookupState.PlaylistReady) s
        else s.copy(selected = if (all) s.playlist.entries.map { it.link.videoId }.toSet() - s.saved else emptySet())
    }

    /** Switching between video and audio resets the ticks, since what counts as saved differs. */
    fun setPlaylistAudio(audioOnly: Boolean) = _state.update { s ->
        if (s !is YtLookupState.PlaylistReady || s.audioOnly == audioOnly) s
        else {
            val saved = if (audioOnly) s.savedAudio else s.savedVideo
            s.copy(audioOnly = audioOnly, selected = s.playlist.entries.map { it.link.videoId }.toSet() - saved)
        }
    }

    fun downloadPlaylist() {
        val s = _state.value as? YtLookupState.PlaylistReady ?: return
        val picked = s.playlist.entries.filter { it.link.videoId in s.selected }
        if (picked.isEmpty()) return
        val queued = YtDownloadWorker.enqueuePlaylist(
            getApplication(), s.playlist.id, picked, s.audioOnly, app.settings.current.ytMaxHeight,
        )
        _message.value = "Queued " + queued + (if (queued == 1) " video" else " videos") + " from " + s.playlist.title + ", one at a time"
        closeSheet()
    }

    fun select(format: YtFormat) = _state.update { s ->
        if (s is YtLookupState.Ready) s.copy(selected = format) else s
    }

    fun download() {
        val s = _state.value as? YtLookupState.Ready ?: return
        val f = s.selected
        YtDownloadWorker.enqueue(
            getApplication(), s.video.link, audioOnly = f.audioOnly, maxHeight = f.height.takeIf { it > 0 } ?: 1080,
            title = s.video.title,
        )
        _message.value = if (f.audioOnly) "Saving audio: ${s.video.title}" else "Downloading ${f.label}: ${s.video.title}"
        closeSheet()
    }

    fun consumeMessage() { _message.value = null }

    /** Music links start on audio when the setting says so; videos on the highest height within the cap. */
    private fun defaultFormat(video: YtVideo): YtFormat {
        val audio = video.formats.firstOrNull { it.audioOnly }
        if (audio != null && YtDownloadWorker.defaultIsAudio(getApplication(), video.link)) return audio
        val cap = app.settings.current.ytMaxHeight
        val videos = video.formats.filter { !it.audioOnly }
        return videos.firstOrNull { it.height <= cap } ?: videos.lastOrNull() ?: audio ?: video.formats.first()
    }

    private companion object {
        const val PASTE_MIN_CHARS = 12
    }
}
