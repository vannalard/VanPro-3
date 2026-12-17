package com.example.ui

import android.app.Application
import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.data.JsonImportExport
import com.example.data.TubeQueueRepository
import com.example.data.local.AppDatabase
import com.example.data.local.SettingsDataStore
import com.example.data.remote.YouTubeRemoteDataSource
import com.example.model.AppLanguage
import com.example.model.VideoItem
import com.example.model.YouTubeUtils
import com.example.player.LocalRemoteControlServer
import com.example.player.BluetoothRemoteServer
import com.example.player.RemotePlaybackState
import com.example.player.RemoteSearchResponse
import com.example.player.YouTubePlayerController
import com.example.ui.i18n.AppStrings
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject

sealed interface SearchStatus {
    data object Idle : SearchStatus
    data object Loading : SearchStatus
    data object Success : SearchStatus
    data object Empty : SearchStatus
    data object MissingApiKey : SearchStatus
    data class Error(val message: String) : SearchStatus
}

data class TubeQueueUiState(
    val queue: List<VideoItem> = emptyList(),
    val currentIndex: Int = -1,
    val isPlaying: Boolean = false,
    val isBuffering: Boolean = false,
    val isExplicitlyPaused: Boolean = false,
    val savedSongs: List<VideoItem> = emptyList(),
    val searchResults: List<VideoItem> = emptyList(),
    val searchStatus: SearchStatus = SearchStatus.Idle,
    val isLoadingMore: Boolean = false,
    val hasMoreResults: Boolean = false,
    val searchQuery: String = "",
    val suggestions: List<String> = emptyList(),
    val showSuggestions: Boolean = false,
    val queueFilter: String = "",
    val savedFilter: String = "",
    val showDeleteButtons: Boolean = false,
    val isLightTheme: Boolean = false,
    val language: AppLanguage = AppLanguage.TH,
    val customApiKey: String = "",
    val toastMessage: String? = null,
    val recentlyAddedVideoId: String? = null,
    val remoteControl: RemoteControlUiState = RemoteControlUiState()
) {
    val activeVideo: VideoItem?
        get() = queue.getOrNull(currentIndex)

    val shouldEnterPip: Boolean
        get() = activeVideo != null && !isExplicitlyPaused

    val strings: AppStrings
        get() = AppStrings.forLanguage(language)
}

data class RemoteControlUiState(
    val url: String? = null,
    val error: String? = null,
    val bluetoothRunning: Boolean = false,
    val bluetoothError: String? = null
)

class TubeQueueViewModel(application: Application) : AndroidViewModel(application) {

    private val repository: TubeQueueRepository = TubeQueueRepository(
        dao = AppDatabase.getInstance(application).tubeQueueDao(),
        settingsDataStore = SettingsDataStore(application),
        remoteDataSource = YouTubeRemoteDataSource()
    )

    private val _uiState = MutableStateFlow(TubeQueueUiState())
    val uiState: StateFlow<TubeQueueUiState> = _uiState.asStateFlow()

    val playerController: YouTubePlayerController = YouTubePlayerController(
        onReadyCallback = { handlePlayerReady() },
        onStateChangeCallback = { state -> handlePlayerStateChange(state) },
        onTimeUpdateCallback = { seconds -> handleTimeUpdate(seconds) },
        onErrorCallback = { handlePlayerError() }
    )

    private var hasRestoredInitialPlayback = false
    private var autoAdvanceOnError = false
    private var nextPageToken: String? = null
    private var currentSearchTerm: String = ""
    private var suggestJob: Job? = null
    private var addedBadgeJob: Job? = null
    private var remoteControlServer: LocalRemoteControlServer? = null
    private var bluetoothRemoteServer: BluetoothRemoteServer? = null

    init {
        observePersistence()
    }

    private fun observePersistence() {
        viewModelScope.launch {
            val initialPrefs = repository.getPreferencesSnapshot()
            val initialQueue = repository.getQueueSnapshot()
            val initialIndex = if (initialQueue.isEmpty()) {
                -1
            } else {
                initialPrefs.currentQueueIndex.coerceIn(0, initialQueue.lastIndex)
            }
            _uiState.update { state ->
                state.copy(
                    queue = initialQueue,
                    currentIndex = initialIndex,
                    isLightTheme = initialPrefs.isLightTheme,
                    language = initialPrefs.language,
                    customApiKey = initialPrefs.customApiKey,
                    searchQuery = initialPrefs.lastQuery
                )
            }

            repository.preferencesFlow.collectLatest { prefs ->
                _uiState.update { state ->
                    state.copy(
                        isLightTheme = prefs.isLightTheme,
                        language = prefs.language,
                        customApiKey = prefs.customApiKey
                    )
                }
            }
        }

        viewModelScope.launch {
            repository.queueFlow.collectLatest { queueList ->
                _uiState.update { state ->
                    val adjustedIndex = when {
                        queueList.isEmpty() -> -1
                        state.currentIndex in queueList.indices -> state.currentIndex
                        else -> 0
                    }
                    state.copy(queue = queueList, currentIndex = adjustedIndex)
                }
            }
        }

        viewModelScope.launch {
            repository.savedSongsFlow.collectLatest { saved ->
                _uiState.update { it.copy(savedSongs = saved) }
            }
        }

        viewModelScope.launch {
            repository.cachedSearchFlow.collectLatest { cached ->
                _uiState.update { state ->
                    if (state.searchResults.isEmpty() && cached.isNotEmpty() && state.searchStatus is SearchStatus.Idle) {
                        state.copy(searchResults = cached, searchStatus = SearchStatus.Success)
                    } else {
                        state
                    }
                }
            }
        }
    }

    private fun handlePlayerReady() {
        if (hasRestoredInitialPlayback) return
        hasRestoredInitialPlayback = true
        viewModelScope.launch {
            val prefs = repository.getPreferencesSnapshot()
            val queue = repository.getQueueSnapshot()
            if (queue.isNotEmpty()) {
                val idx = prefs.currentQueueIndex.coerceIn(0, queue.lastIndex)
                _uiState.update { it.copy(queue = queue, currentIndex = idx) }
                repository.setCurrentQueueIndex(idx)
                playerController.loadVideo(queue[idx].videoId, prefs.resumeTimeSeconds)
            }
        }
    }

    private fun handlePlayerStateChange(state: Int) {
        when (state) {
            YouTubePlayerController.STATE_PLAYING -> {
                autoAdvanceOnError = false
                _uiState.update { it.copy(isPlaying = true, isBuffering = false, isExplicitlyPaused = false) }
            }
            YouTubePlayerController.STATE_BUFFERING -> {
                _uiState.update { it.copy(isBuffering = true) }
            }
            YouTubePlayerController.STATE_PAUSED -> {
                _uiState.update { it.copy(isPlaying = false, isBuffering = false, isExplicitlyPaused = true) }
            }
            YouTubePlayerController.STATE_CUED -> {
                _uiState.update { it.copy(isPlaying = false, isBuffering = false) }
            }
            YouTubePlayerController.STATE_ENDED -> {
                _uiState.update { it.copy(isPlaying = false, isBuffering = false) }
                removeActiveSongAndAdvance(wasError = true)
            }
        }
    }

    private fun handleTimeUpdate(seconds: Float) {
        viewModelScope.launch {
            repository.setResumeTimeSeconds(seconds)
        }
    }

    private fun handlePlayerError() {
        _uiState.update { it.copy(isPlaying = false, isBuffering = false) }
        if (autoAdvanceOnError && _uiState.value.queue.isNotEmpty()) {
            removeActiveSongAndAdvance(wasError = true)
        } else {
            autoAdvanceOnError = false
        }
    }

    private fun removeActiveSongAndAdvance(wasError: Boolean) {
        viewModelScope.launch {
            repository.setResumeTimeSeconds(0f)
            val currentQueue = _uiState.value.queue.toMutableList()
            if (currentQueue.isEmpty()) {
                _uiState.update { it.copy(currentIndex = -1, isPlaying = false) }
                repository.setCurrentQueueIndex(-1)
                return@launch
            }

            val targetIdx = _uiState.value.currentIndex.takeIf { it in currentQueue.indices } ?: 0
            currentQueue.removeAt(targetIdx)

            if (currentQueue.isEmpty()) {
                autoAdvanceOnError = false
                _uiState.update { it.copy(queue = emptyList(), currentIndex = -1, isPlaying = false) }
                repository.replaceQueue(emptyList())
                repository.setCurrentQueueIndex(-1)
                playerController.stop()
                return@launch
            }

            val nextIdx = if (targetIdx < currentQueue.size) targetIdx else 0
            autoAdvanceOnError = wasError
            _uiState.update { it.copy(queue = currentQueue, currentIndex = nextIdx, isBuffering = true) }
            repository.replaceQueue(currentQueue)
            repository.setCurrentQueueIndex(nextIdx)
            playerController.loadVideo(currentQueue[nextIdx].videoId, 0f)
        }
    }

    fun onSearchQueryChanged(query: String) {
        _uiState.update { it.copy(searchQuery = query) }
        suggestJob?.cancel()
        val trimmed = query.trim()
        if (trimmed.isEmpty()) {
            _uiState.update { it.copy(suggestions = emptyList(), showSuggestions = false) }
            return
        }
        suggestJob = viewModelScope.launch {
            delay(250)
            val results = repository.fetchSuggestions(trimmed)
            _uiState.update { state ->
                if (state.searchQuery.trim() == trimmed) {
                    state.copy(suggestions = results, showSuggestions = results.isNotEmpty())
                } else {
                    state
                }
            }
        }
    }

    fun dismissSuggestions() {
        _uiState.update { it.copy(showSuggestions = false) }
    }

    fun selectSuggestion(suggestion: String) {
        _uiState.update {
            it.copy(searchQuery = suggestion, showSuggestions = false, suggestions = emptyList())
        }
        searchVideos()
    }

    fun searchVideos() {
        val query = _uiState.value.searchQuery.trim()
        dismissSuggestions()

        if (query.isEmpty()) {
            _uiState.update { it.copy(searchStatus = SearchStatus.Empty) }
            showToast(_uiState.value.strings.emptyQueryMsg)
            return
        }

        // Direct YouTube URL or 11-char ID support (works even without API Key)
        val directId = YouTubeUtils.extractVideoId(query)
        if (directId.isNotEmpty()) {
            val item = VideoItem(
                videoId = directId,
                title = "YouTube ($directId)",
                thumbUrl = YouTubeUtils.getThumbUrl(directId)
            )
            addToQueue(item, playImmediately = true, saveToLibrary = true)
            _uiState.update {
                it.copy(
                    searchResults = listOf(item),
                    searchStatus = SearchStatus.Success,
                    hasMoreResults = false
                )
            }
            return
        }

        val effectiveKey = repository.resolveEffectiveApiKey(_uiState.value.customApiKey)
        if (effectiveKey.isEmpty()) {
            _uiState.update { it.copy(searchStatus = SearchStatus.MissingApiKey) }
            return
        }

        currentSearchTerm = query
        nextPageToken = null
        _uiState.update {
            it.copy(
                searchStatus = SearchStatus.Loading,
                isLoadingMore = false,
                hasMoreResults = false
            )
        }

        viewModelScope.launch {
            val result = repository.searchVideos(query = query, apiKey = effectiveKey, pageToken = null)
            result.onSuccess { page ->
                nextPageToken = page.nextPageToken
                if (page.items.isEmpty()) {
                    _uiState.update {
                        it.copy(
                            searchResults = emptyList(),
                            searchStatus = SearchStatus.Empty,
                            hasMoreResults = false
                        )
                    }
                } else {
                    repository.setLastQuery(query)
                    repository.replaceCachedSearch(page.items)
                    _uiState.update {
                        it.copy(
                            searchResults = page.items,
                            searchStatus = SearchStatus.Success,
                            hasMoreResults = nextPageToken != null
                        )
                    }
                }
            }.onFailure { err ->
                val msg = err.message ?: _uiState.value.strings.connectionErrorMsg
                _uiState.update {
                    it.copy(searchStatus = SearchStatus.Error(msg))
                }
            }
        }
    }

    fun loadMoreVideos() {
        val token = nextPageToken ?: return
        if (_uiState.value.isLoadingMore || currentSearchTerm.isBlank()) return
        val effectiveKey = repository.resolveEffectiveApiKey(_uiState.value.customApiKey)
        if (effectiveKey.isEmpty()) return

        _uiState.update { it.copy(isLoadingMore = true) }

        viewModelScope.launch {
            val result = repository.searchVideos(
                query = currentSearchTerm,
                apiKey = effectiveKey,
                pageToken = token
            )
            result.onSuccess { page ->
                nextPageToken = page.nextPageToken
                val existingIds = _uiState.value.searchResults.mapTo(HashSet()) { it.videoId }
                val uniqueNew = page.items.filter { existingIds.add(it.videoId) }
                val combined = _uiState.value.searchResults + uniqueNew
                if (uniqueNew.isNotEmpty()) {
                    repository.replaceCachedSearch(combined)
                }
                _uiState.update {
                    it.copy(
                        searchResults = combined,
                        isLoadingMore = false,
                        hasMoreResults = nextPageToken != null
                    )
                }
            }.onFailure {
                _uiState.update { it.copy(isLoadingMore = false) }
            }
        }
    }

    fun addToQueue(
        item: VideoItem,
        playImmediately: Boolean,
        saveToLibrary: Boolean
    ) {
        viewModelScope.launch {
            val updatedQueue = _uiState.value.queue + item
            val addedIndex = updatedQueue.lastIndex

            repository.replaceQueue(updatedQueue)
            if (saveToLibrary) {
                repository.saveSongToLibraryIfNew(item)
            }

            if (playImmediately || updatedQueue.size == 1) {
                autoAdvanceOnError = false
                repository.setCurrentQueueIndex(addedIndex)
                repository.setResumeTimeSeconds(0f)
                _uiState.update {
                    it.copy(
                        queue = updatedQueue,
                        currentIndex = addedIndex,
                        isBuffering = true,
                        isExplicitlyPaused = false
                    )
                }
                playerController.loadVideo(item.videoId, 0f)
            } else {
                _uiState.update { it.copy(queue = updatedQueue) }
                showAddedBadge(item.videoId)
            }
        }
    }

    private fun showAddedBadge(videoId: String) {
        addedBadgeJob?.cancel()
        _uiState.update { it.copy(recentlyAddedVideoId = videoId) }
        addedBadgeJob = viewModelScope.launch {
            delay(950)
            _uiState.update { it.copy(recentlyAddedVideoId = null) }
        }
    }

    fun playFromQueue(index: Int) {
        val currentQueue = _uiState.value.queue
        if (index !in currentQueue.indices) return
        viewModelScope.launch {
            autoAdvanceOnError = false
            repository.setCurrentQueueIndex(index)
            repository.setResumeTimeSeconds(0f)
            _uiState.update { it.copy(currentIndex = index, isBuffering = true, isExplicitlyPaused = false) }
            playerController.loadVideo(currentQueue[index].videoId, 0f)
        }
    }

    fun removeFromQueue(index: Int) {
        val currentQueue = _uiState.value.queue.toMutableList()
        if (index !in currentQueue.indices) return

        val oldCurrentIndex = _uiState.value.currentIndex
        currentQueue.removeAt(index)

        viewModelScope.launch {
            repository.replaceQueue(currentQueue)
            when {
                currentQueue.isEmpty() -> {
                    repository.setCurrentQueueIndex(-1)
                    repository.setResumeTimeSeconds(0f)
                    _uiState.update {
                        it.copy(queue = emptyList(), currentIndex = -1, isPlaying = false, isBuffering = false)
                    }
                    playerController.stop()
                }
                index < oldCurrentIndex -> {
                    val newIdx = oldCurrentIndex - 1
                    repository.setCurrentQueueIndex(newIdx)
                    _uiState.update { it.copy(queue = currentQueue, currentIndex = newIdx) }
                }
                index == oldCurrentIndex -> {
                    val newIdx = oldCurrentIndex.coerceAtMost(currentQueue.lastIndex)
                    repository.setCurrentQueueIndex(newIdx)
                    repository.setResumeTimeSeconds(0f)
                    _uiState.update { it.copy(queue = currentQueue, currentIndex = newIdx, isBuffering = true) }
                    playerController.loadVideo(currentQueue[newIdx].videoId, 0f)
                }
                else -> {
                    _uiState.update { it.copy(queue = currentQueue) }
                }
            }
        }
    }

    fun clearQueueKeepingCurrent() {
        val currentQueue = _uiState.value.queue
        val idx = _uiState.value.currentIndex
        val active = currentQueue.getOrNull(idx)
        val newQueue = if (active != null) listOf(active) else emptyList()
        val newIdx = if (active != null) 0 else -1

        autoAdvanceOnError = false
        viewModelScope.launch {
            repository.replaceQueue(newQueue)
            repository.setCurrentQueueIndex(newIdx)
            if (active == null) {
                repository.setResumeTimeSeconds(0f)
                playerController.stop()
            }
            _uiState.update {
                it.copy(
                    queue = newQueue,
                    currentIndex = newIdx,
                    isPlaying = if (active == null) false else it.isPlaying
                )
            }
        }
    }

    fun togglePlayPause() {
        val state = _uiState.value
        if (state.queue.isEmpty()) {
            showToast(state.strings.toastNoQueueSongs)
            return
        }
        if (state.isPlaying) {
            _uiState.update { it.copy(isExplicitlyPaused = true) }
            playerController.pause()
        } else {
            val targetIdx = if (state.currentIndex in state.queue.indices) state.currentIndex else 0
            if (state.currentIndex != targetIdx) {
                playFromQueue(targetIdx)
            } else {
                _uiState.update { it.copy(isExplicitlyPaused = false) }
                playerController.play()
            }
        }
    }

    fun nextSong() {
        val state = _uiState.value
        if (state.queue.isEmpty()) {
            showToast(state.strings.toastNoQueueSongs)
            return
        }
        val startIdx = if (state.currentIndex in state.queue.indices) state.currentIndex else 0
        val nextIdx = (startIdx + 1) % state.queue.size
        playFromQueue(nextIdx)
    }

    fun startRemoteControl() {
        if (remoteControlServer != null) return
        try {
            val server = LocalRemoteControlServer.start(
                onTogglePlayback = ::togglePlayPause,
                onNext = ::nextSong,
                onPlayVideo = ::playRemoteVideo,
                onEnqueueVideo = ::enqueueRemoteVideo,
                onPlayQueueItem = ::playFromQueue,
                searchVideos = ::searchRemoteVideos,
                searchSuggestions = ::searchRemoteSuggestions,
                playbackState = {
                    val state = _uiState.value
                    RemotePlaybackState(
                        title = state.activeVideo?.title,
                        isPlaying = state.isPlaying,
                        queue = state.queue,
                        currentIndex = state.currentIndex
                    )
                }
            )
            remoteControlServer = server
            _uiState.update {
                it.copy(remoteControl = RemoteControlUiState(url = server.url))
            }
        } catch (error: java.io.IOException) {
            _uiState.update {
                it.copy(
                    remoteControl = RemoteControlUiState(
                        error = error.message ?: "Could not start the Wi-Fi remote."
                    )
                )
            }
        } catch (error: SecurityException) {
            _uiState.update {
                it.copy(
                    remoteControl = RemoteControlUiState(
                        error = error.message ?: "Wi-Fi access is not available."
                    )
                )
            }
        }
    }

    fun startBluetoothRemote() {
        if (bluetoothRemoteServer != null) return
        try {
            if (
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                getApplication<Application>().checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                throw SecurityException("อนุญาต Nearby devices เพื่อเปิดรีโมต Bluetooth")
            }
            bluetoothRemoteServer = BluetoothRemoteServer.start(
                context = getApplication(),
                handleCommand = ::handleBluetoothRemoteCommand
            )
            _uiState.update {
                it.copy(remoteControl = it.remoteControl.copy(bluetoothRunning = true, bluetoothError = null))
            }
        } catch (error: java.io.IOException) {
            _uiState.update {
                it.copy(
                    remoteControl = it.remoteControl.copy(
                        bluetoothRunning = false,
                        bluetoothError = error.message ?: "เปิด Bluetooth remote ไม่สำเร็จ"
                    )
                )
            }
        } catch (error: SecurityException) {
            _uiState.update {
                it.copy(
                    remoteControl = it.remoteControl.copy(
                        bluetoothRunning = false,
                        bluetoothError = error.message ?: "กรุณาอนุญาต Nearby devices"
                    )
                )
            }
        }
    }

    private fun handleBluetoothRemoteCommand(request: JSONObject): JSONObject {
        return when (request.optString("command")) {
            "state" -> {
                val state = _uiState.value
                BluetoothRemoteServer.stateJson(
                    title = state.activeVideo?.title,
                    isPlaying = state.isPlaying,
                    queue = state.queue,
                    currentIndex = state.currentIndex
                )
            }
            "toggle" -> {
                viewModelScope.launch { togglePlayPause() }
                JSONObject().put("ok", true)
            }
            "next" -> {
                viewModelScope.launch { nextSong() }
                JSONObject().put("ok", true)
            }
            "search" -> {
                val query = request.optString("query").trim()
                if (query.isBlank() || query.length > 200) {
                    JSONObject().put("error", "กรุณาพิมพ์คำค้นหา (ไม่เกิน 200 ตัวอักษร)")
                } else {
                    val result = searchRemoteVideos(query, request.optString("pageToken").takeIf { it.isNotBlank() })
                    val items = JSONArray()
                    result.items.take(50).forEach { item ->
                        items.put(
                            JSONObject()
                                .put("videoId", item.videoId)
                                .put("title", item.title)
                                .put("thumbnail", item.thumbUrl)
                        )
                    }
                    JSONObject()
                        .put("items", items)
                        .put("error", result.error ?: JSONObject.NULL)
                        .put("nextPageToken", result.nextPageToken ?: JSONObject.NULL)
                }
            }
            "suggestions" -> {
                val query = request.optString("query").trim()
                if (query.isBlank() || query.length > 200) {
                    JSONObject().put("items", JSONArray())
                } else {
                    JSONObject().put("items", JSONArray(searchRemoteSuggestions(query).take(8)))
                }
            }
            "play", "enqueue" -> {
                val videoId = YouTubeUtils.extractVideoId(request.optString("videoId"))
                if (videoId.isEmpty()) {
                    JSONObject().put("error", "ลิงก์วิดีโอไม่ถูกต้อง")
                } else {
                    val title = request.optString("title").take(300)
                        .ifBlank { "YouTube ($videoId)" }
                    val item = VideoItem(videoId, title, YouTubeUtils.getThumbUrl(videoId))
                    addToQueue(item, playImmediately = request.optString("command") == "play", saveToLibrary = true)
                    JSONObject().put("ok", true)
                }
            }
            "playQueue" -> {
                val index = request.optInt("index", -1)
                if (index !in _uiState.value.queue.indices) {
                    JSONObject().put("error", "ไม่พบเพลงในคิว")
                } else {
                    playFromQueue(index)
                    JSONObject().put("ok", true)
                }
            }
            "removeQueue" -> {
                val index = request.optInt("index", -1)
                if (index !in _uiState.value.queue.indices) {
                    JSONObject().put("error", "ไม่พบเพลงในคิว")
                } else {
                    removeFromQueue(index)
                    JSONObject().put("ok", true)
                }
            }
            "clearQueue" -> {
                clearQueueKeepingCurrent()
                JSONObject().put("ok", true)
            }
            else -> JSONObject().put("error", "ไม่รองรับคำสั่งนี้")
        }
    }

    fun stopBluetoothRemote() {
        bluetoothRemoteServer?.close()
        bluetoothRemoteServer = null
        _uiState.update {
            it.copy(remoteControl = it.remoteControl.copy(bluetoothRunning = false, bluetoothError = null))
        }
    }

    private fun searchRemoteVideos(query: String, pageToken: String?): RemoteSearchResponse {
        val directId = YouTubeUtils.extractVideoId(query)
        if (directId.isNotEmpty()) {
            return RemoteSearchResponse(
                items = listOf(
                    VideoItem(
                        videoId = directId,
                        title = "YouTube ($directId)",
                        thumbUrl = YouTubeUtils.getThumbUrl(directId)
                    )
                )
            )
        }

        val apiKey = repository.resolveEffectiveApiKey(_uiState.value.customApiKey)
        if (apiKey.isEmpty()) {
            return RemoteSearchResponse(error = "กรุณาตั้งค่า YouTube API key ในแอป VanPro ก่อนค้นหา")
        }

        return runBlocking {
            repository.searchVideos(query = query, apiKey = apiKey, pageToken = pageToken)
                .fold(
                    onSuccess = { page ->
                        RemoteSearchResponse(items = page.items, nextPageToken = page.nextPageToken)
                    },
                    onFailure = { error ->
                        RemoteSearchResponse(
                            error = error.message ?: "ค้นหาไม่สำเร็จ กรุณาลองอีกครั้ง"
                        )
                    }
                )
        }
    }

    private fun searchRemoteSuggestions(query: String): List<String> =
        runBlocking { repository.fetchSuggestions(query) }

    private fun playRemoteVideo(videoId: String, title: String) {
        val validId = YouTubeUtils.extractVideoId(videoId)
        if (validId.isEmpty()) return
        addToQueue(
            item = VideoItem(validId, title, YouTubeUtils.getThumbUrl(validId)),
            playImmediately = true,
            saveToLibrary = true
        )
    }

    private fun enqueueRemoteVideo(videoId: String, title: String) {
        val validId = YouTubeUtils.extractVideoId(videoId)
        if (validId.isEmpty()) return
        addToQueue(
            item = VideoItem(validId, title, YouTubeUtils.getThumbUrl(validId)),
            playImmediately = false,
            saveToLibrary = true
        )
    }

    fun stopRemoteControl() {
        remoteControlServer?.close()
        remoteControlServer = null
        _uiState.update { it.copy(remoteControl = RemoteControlUiState()) }
    }

    fun onQueueFilterChanged(value: String) {
        _uiState.update { it.copy(queueFilter = value) }
    }

    fun onSavedFilterChanged(value: String) {
        _uiState.update { it.copy(savedFilter = value) }
    }

    fun toggleDeleteButtons() {
        _uiState.update { it.copy(showDeleteButtons = !it.showDeleteButtons) }
    }

    fun deleteSavedSong(videoId: String) {
        viewModelScope.launch {
            repository.deleteSavedSong(videoId)
            showToast(_uiState.value.strings.toastSongDeleted)
        }
    }

    fun toggleTheme() {
        val nextLight = !_uiState.value.isLightTheme
        viewModelScope.launch {
            repository.setLightTheme(nextLight)
        }
    }

    fun setLanguage(language: AppLanguage) {
        viewModelScope.launch {
            repository.setLanguage(language)
            showToast(AppStrings.forLanguage(language).toastLangChanged)
        }
    }

    fun saveCustomApiKey(apiKey: String) {
        viewModelScope.launch {
            repository.setCustomApiKey(apiKey)
            showToast(_uiState.value.strings.toastApiKeySaved)
        }
    }

    fun buildExportJsonOrNull(): String? {
        val state = _uiState.value
        val data = state.savedSongs.ifEmpty { state.queue }
        if (data.isEmpty()) {
            showToast(state.strings.toastNoExportData)
            return null
        }
        return JsonImportExport.exportSongsToJson(data)
    }

    fun notifyExportSuccess() {
        showToast(_uiState.value.strings.toastExportSuccess)
    }

    fun importSongsFromJsonText(rawText: String) {
        val strings = _uiState.value.strings
        val trimmed = rawText.trim()
        if (trimmed.isEmpty()) {
            showToast(strings.toastImportEmpty)
            return
        }
        viewModelScope.launch {
            try {
                val parsed = JsonImportExport.importSongsFromJson(trimmed)
                if (parsed.isEmpty()) {
                    showToast(strings.toastImportNoSongs)
                    return@launch
                }
                val added = repository.importSongsToLibrary(parsed)
                showToast(strings.toastImportedCount(added, parsed.size))
            } catch (_: Exception) {
                showToast(strings.toastImportReadFail)
            }
        }
    }

    fun persistPlaybackSnapshot() {
        playerController.requestCurrentTime()
    }

    fun showToast(message: String) {
        _uiState.update { it.copy(toastMessage = message) }
    }

    fun clearToast() {
        _uiState.update { it.copy(toastMessage = null) }
    }

    override fun onCleared() {
        remoteControlServer?.close()
        remoteControlServer = null
        bluetoothRemoteServer?.close()
        bluetoothRemoteServer = null
        playerController.release()
        super.onCleared()
    }
}
