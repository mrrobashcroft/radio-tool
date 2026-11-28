// Initial build design compiled by Rob Ashcroft, August 2026
package com.thelightphone.radio

import android.util.Log
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.thelightphone.sdk.InitialScreen
import com.thelightphone.sdk.LightScreen
import com.thelightphone.sdk.LightViewModel
import com.thelightphone.sdk.SealedLightActivity
import com.thelightphone.sdk.SimpleLightScreen
import com.thelightphone.sdk.audio.DefaultLightAudio
import com.thelightphone.sdk.audio.LightAudioItem
import com.thelightphone.sdk.audio.LightAudioPlayback
import com.thelightphone.sdk.audio.LightAudioPlayer
import com.thelightphone.sdk.audio.LightAudioPlayerAvailability
import com.thelightphone.sdk.audio.LightAudioSource
import com.thelightphone.sdk.audio.LightAudioUsage
import com.thelightphone.sdk.audio.LightMediaCache
import com.thelightphone.sdk.audio.LightMediaMetadata
import com.thelightphone.sdk.audio.LightPlayerSpec
import com.thelightphone.sdk.ui.*
import androidx.compose.ui.tooling.preview.Preview
import androidx.lifecycle.viewModelScope
import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.serializer

/**
 * Data model for a radio station.
 * Marked as @Serializable to allow easy saving/loading to JSON files.
 */
@Serializable
data class Station(val name: String, val url: String)

/**
 * The core logic for the Radio tool.
 * Handles audio playback via Media3, persistence of station data, and screen navigation.
 */
class RadioViewModel(
    filesDir: File,
    private val sealedActivity: SealedLightActivity
) : LightViewModel<Unit>() {
    // SDK provided audio player wrapper
    private val audio = DefaultLightAudio(sealedActivity)
    private val player: LightAudioPlayer = audio.newPlayer(
        LightPlayerSpec(
            usage = LightAudioUsage.Speech,
            playback = LightAudioPlayback.Detached,
            cache = null
        )
    )
    
    // File paths for local persistence
    private val stationsFile = File(filesDir, "stations.json")
    private val recentPlayedFile = File(filesDir, "recent_played.json")
    private val lastPlayedFile = File(filesDir, "last_played.json")

    private var currentScreen: SimpleLightScreen<Unit>? = null
    
    // Observable state for the UI
    val streamUrl = MutableStateFlow("https://stream.radiokps.nz/")
    val stationName = MutableStateFlow("Radio")
    val stations = MutableStateFlow<List<Station>>(emptyList())
    val recentStations = MutableStateFlow<List<Station>>(emptyList())
    
    // Playback state forwarded from the SDK player
    val isPlaying = player.isPlaying
    val availability = player.availability
    val error = player.error
    val isFavourite = MutableStateFlow(false)
    val canSeek = player.durationMs.map { it > 0 }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = false
    )

    enum class RadioPlaybackState {
        Playing,
        Paused,
        Stopped
    }

    val playbackState = MutableStateFlow<RadioPlaybackState>(RadioPlaybackState.Stopped)
    
    // Tracks a station that has been selected but hasn't started playing yet
    private var pendingRecentStation: Station? = null

    init {
        // Initial setup: load saved data and find what we were playing last
        loadStations()
        loadRecentStations()
        loadLastPlayed()
        updateFavouriteState()
        
        // Start watching the player state for "Proof of Play"
        observePlaybackForHistory()
    }

    private var urlVariants = listOf<String>()
    private var currentVariantIndex = 0

    private fun prepareVariants(url: String) {
        val trimmed = url.trim()
        val hostWithoutProtocol = trimmed
            .removePrefix("http://")
            .removePrefix("https://")
            .removeSuffix("/")
            .removeSuffix(";")

        val list = mutableListOf<String>()
        list.add(trimmed)
        list.add("https://$hostWithoutProtocol/;")
        list.add("https://$hostWithoutProtocol")
        list.add("http://$hostWithoutProtocol/;")
        list.add("http://$hostWithoutProtocol")
        
        val sanitized = sanitizeUrl(trimmed)
        list.add(sanitized)
        list.add(sanitized.replace("http://", "https://"))
        if (!sanitized.endsWith(";")) {
            list.add(if (sanitized.endsWith("/")) "${sanitized};" else "${sanitized}/;")
            list.add(if (sanitized.endsWith("/")) "${sanitized.replace("http://", "https://")};" else "${sanitized.replace("http://", "https://")}/;")
        }
        urlVariants = list.distinct()
        currentVariantIndex = 0
    }

    private fun playCurrentVariant(name: String) {
        if (currentVariantIndex >= urlVariants.size) return
        val url = urlVariants[currentVariantIndex]
        val sanitizedStation = Station(name, url)
        
        Log.d("RadioViewModel", "Playing variant [$currentVariantIndex/${urlVariants.size}] for $name | URL: $url")
        stationName.value = name
        streamUrl.value = url
        
        val item = LightAudioItem(
            source = LightAudioSource.UrlSource(url),
            metadata = LightMediaMetadata(title = name)
        )
        pendingRecentStation = sanitizedStation
        
        player.setMediaQueue(listOf(item))
        player.play()
        saveLastPlayed()
        updateFavouriteState()
        playbackState.value = RadioPlaybackState.Playing
    }

    /** 
     * Watches the player's "isPlaying" state and error stream. 
     * Once a station actually starts playing, we move it from 'pending' to history.
     * When there is an error loading the stream, we automatically try the next variant URL.
     */
    private fun observePlaybackForHistory() {
        viewModelScope.launch {
            isPlaying.collect { playing ->
                if (playing) {
                    playbackState.value = RadioPlaybackState.Playing
                    pendingRecentStation?.let { station ->
                        Log.d("RadioViewModel", "Proof of Play received for: ${station.name}. Adding to history.")
                        addToRecent(station)
                        pendingRecentStation = null
                    }
                } else {
                    if (playbackState.value == RadioPlaybackState.Playing) {
                        playbackState.value = RadioPlaybackState.Paused
                    }
                }
            }
        }
        viewModelScope.launch {
            error.collect { err ->
                if (err != null && currentVariantIndex < urlVariants.size - 1) {
                    Log.w("RadioViewModel", "Playback error encountered for variant $currentVariantIndex ($streamUrl). Trying next variant...")
                    currentVariantIndex++
                    playCurrentVariant(stationName.value)
                }
            }
        }
    }

    override fun onScreenShow(screen: SimpleLightScreen<Unit>) {
        currentScreen = screen
        // Reload stations and recent list whenever returning to home to stay in sync with Library
        loadStations()
        loadRecentStations()
        updateFavouriteState()
    }

    /** Updates the boolean state used to show a solid or outline star. */
    private fun updateFavouriteState() {
        isFavourite.value = stations.value.any { it.url == streamUrl.value }
    }

    /** Loads the list of user-favorited stations from disk. */
    private fun loadStations() {
        if (stationsFile.exists()) {
            try {
                val json = stationsFile.readText()
                stations.value = Json.decodeFromString(json)
            } catch (e: Exception) {
                android.util.Log.e("RadioViewModel", "Failed to load favourites", e)
            }
        }
    }

    /** Loads the history of played stations from disk with duplicate prevention. */
    private fun loadRecentStations() {
        if (recentPlayedFile.exists()) {
            try {
                val json = recentPlayedFile.readText()
                val list = Json.decodeFromString<List<Station>>(json)
                val seen = mutableSetOf<String>()
                val uniqueList = mutableListOf<Station>()
                for (station in list) {
                    val normUrl = normalizeUrlForComparison(station.url)
                    val normName = station.name.trim().lowercase()
                    val key = if (normUrl.isNotBlank()) normUrl else normName
                    if (key.isNotBlank() && seen.add(key)) {
                        uniqueList.add(station)
                    }
                }
                recentStations.value = uniqueList
            } catch (e: Exception) {
                android.util.Log.e("RadioViewModel", "Failed to load recent", e)
            }
        }
    }

    /** Loads the station metadata that was active when the app was last closed. */
    private fun loadLastPlayed() {
        if (lastPlayedFile.exists()) {
            try {
                val json = lastPlayedFile.readText()
                val station = Json.decodeFromString<Station>(json)
                stationName.value = station.name
                streamUrl.value = sanitizeUrl(station.url)
            } catch (e: Exception) {
                android.util.Log.e("RadioViewModel", "Failed to load last played", e)
            }
        }
    }

    /** Saves current favorites to disk. */
    private fun saveStations() {
        try {
            val json = Json.encodeToString(stations.value)
            stationsFile.writeText(json)
        } catch (e: Exception) {}
    }

    /** Saves play history to disk. */
    private fun saveRecentStations() {
        try {
            val json = Json.encodeToString(recentStations.value)
            recentPlayedFile.writeText(json)
        } catch (e: Exception) {}
    }

    /** Saves currently active station metadata to disk. */
    private fun saveLastPlayed() {
        try {
            val station = Station(stationName.value, streamUrl.value)
            val json = Json.encodeToString(station)
            lastPlayedFile.writeText(json)
        } catch (e: Exception) {}
    }

    /** Adds a station to the top of the history list, maintaining a unique list and max of 15 items. */
    private fun addToRecent(station: Station) {
        loadRecentStations() // Ensure we have the latest list from disk before modifying
        val newList = recentStations.value.toMutableList()
        val normalizedNewUrl = normalizeUrlForComparison(station.url)
        val trimmedNewName = station.name.trim()

        newList.removeAll { existing ->
            normalizeUrlForComparison(existing.url) == normalizedNewUrl ||
            existing.name.trim().equals(trimmedNewName, ignoreCase = true)
        }
        newList.add(0, station)
        if (newList.size > 15) {
            newList.removeAt(newList.size - 1)
        }
        recentStations.value = newList
        saveRecentStations()
    }

    private fun normalizeUrlForComparison(url: String): String {
        var u = url.trim().lowercase()
        if (!u.startsWith("http://") && !u.startsWith("https://")) {
            u = "http://$u"
        }
        u = u.removePrefix("https://").removePrefix("http://")
        while (u.endsWith("/") || u.endsWith(";")) {
            u = u.removeSuffix("/").removeSuffix(";")
        }
        return u
    }

    fun play() {
        prepareVariants(streamUrl.value)
        playCurrentVariant(stationName.value)
    }

    fun pause() {
        player.pause()
        playbackState.value = RadioPlaybackState.Paused
    }

    fun stopPlayback() {
        player.stop()
        playbackState.value = RadioPlaybackState.Stopped
    }

    fun skipBack15() {
        val currentPos = player.positionMs.value
        player.seekTo(maxOf(0L, currentPos - 15_000))
    }

    fun skipForward15() {
        val currentPos = player.positionMs.value
        player.seekTo(currentPos + 15_000)
    }

    /** Adds or removes the current station from the user's curated Favorites list. */
    fun toggleFavourite() {
        loadStations() // Ensure we have the latest list from disk before modifying
        val sanitizedUrl = sanitizeUrl(streamUrl.value)
        val currentStation = Station(stationName.value, sanitizedUrl)
        val newList = stations.value.toMutableList()
        val alreadyFavourite = newList.any { it.url == currentStation.url }
        
        if (alreadyFavourite) {
            newList.removeAll { it.url == currentStation.url }
        } else {
            newList.add(0, currentStation)
        }
        
        stations.value = newList
        saveStations()
        updateFavouriteState()
    }

    /** Transitions the player to a new station and starts playback immediately. */
    fun playStation(station: Station) {
        Log.d("RadioViewModel", "Playing station request: ${station.name} | URL: ${station.url}")
        prepareVariants(station.url)
        playCurrentVariant(station.name)
    }

    /**
     * Ensures URLs have a protocol and selectively appends SHOUTcast ';' suffix.
     * We only add the suffix for raw IP addresses or URLs without a path,
     * ensuring we don't break modern domain-based streams (like Radio NZ).
     */
    private fun sanitizeUrl(input: String): String {
        var url = input.trim()
        if (url.isBlank()) return url
        
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            url = "http://$url"
        }
        
        // If it's already got a semicolon or is an HLS playlist, don't touch it
        if (url.contains(";") || url.lowercase().contains(".m3u8")) {
            return url
        }

        val protocolEnd = url.indexOf("://") + 3
        val firstSlash = url.indexOf("/", protocolEnd)
        
        // 1. No path at all OR just a trailing slash -> force SHOUTcast mode
        // (e.g. http://server:port or http://domain.com/)
        if (firstSlash == -1 || firstSlash == url.length - 1) {
            return if (url.endsWith("/")) "${url};" else "${url}/;"
        }

        // 2. Has a path, but is it an IP address or known SHOUTcast port?
        val hostPart = url.substring(protocolEnd, firstSlash)
        val isLikelyLegacyServer = hostPart.firstOrNull()?.isDigit() == true || 
                                  hostPart.contains(":8000") || 
                                  hostPart.contains(":18442") ||
                                  hostPart.contains(":8002")
        
        if (isLikelyLegacyServer) {
            // Append ; to the end of the URL to force stream over status page
            return if (url.endsWith("/")) "${url};" else "${url};"
        }
        
        // 3. Standard domain with a path (e.g. Radio NZ) -> leave as-is
        return url
    }

    /** Navigation handlers for sub-screens */
    
    fun openSearch() {
        currentScreen?.navigateTo({ SearchScreen(it) }) { selectedStation ->
            selectedStation?.let {
                playStation(it)
            }
        }
    }

    fun openLibrary() {
        currentScreen?.navigateTo({ LibraryScreen(it) }) { selectedStation ->
            selectedStation?.let { playStation(it) }
        }
    }

    fun openRename() {
        val currentName = stationName.value
        currentScreen?.navigateTo({ RenameScreen(it, currentName) }) { newName ->
            if (newName is String && newName.isNotBlank() && newName != currentName) {
                updateStationName(newName)
            }
        }
    }

    private fun updateStationName(newName: String) {
        val oldUrl = streamUrl.value
        stationName.value = newName
        
        loadStations()
        loadRecentStations()
        
        // Update in Favourites if present
        // We use sanitizeUrl for comparison because the list might contain either raw or sanitized URLs
        val favs = stations.value.toMutableList()
        val favIndex = favs.indexOfFirst { sanitizeUrl(it.url) == oldUrl }
        if (favIndex != -1) {
            favs[favIndex] = Station(newName, favs[favIndex].url)
            stations.value = favs
            saveStations()
        }

        // Update in Recent if present
        val recents = recentStations.value.toMutableList()
        val oldNormalized = normalizeUrlForComparison(oldUrl)
        val recentIndex = recents.indexOfFirst { normalizeUrlForComparison(it.url) == oldNormalized }
        if (recentIndex != -1) {
            recents[recentIndex] = Station(newName, recents[recentIndex].url)
            recentStations.value = recents
            saveRecentStations()
        }
        
        saveLastPlayed()
    }



    override fun onBackPressed(): Boolean {
        return false
    }

    override fun onCleared() {
        // Clean up resources when the app is fully closed
        player.release()
        super.onCleared()
    }
}

/**
 * The main "Now Playing" screen of the Radio tool.
 * Annotated with @InitialScreen so the SDK knows to launch this first.
 */
@InitialScreen
class HomeScreen(private val sealedActivity: SealedLightActivity) : LightScreen<Unit, RadioViewModel>(sealedActivity) {

    override val viewModelClass: Class<RadioViewModel> = RadioViewModel::class.java

    override fun createViewModel(): RadioViewModel = RadioViewModel(lightContext.filesDir, sealedActivity)

    @Composable
    override fun Content() {
        // Collect observable state from the ViewModel
        val name by viewModel.stationName.collectAsState()
        val state by viewModel.playbackState.collectAsState()
        val availability by viewModel.availability.collectAsState()
        val error by viewModel.error.collectAsState()
        val isFavourite by viewModel.isFavourite.collectAsState()
        val canSeek by viewModel.canSeek.collectAsState()
        val themeColors by LightThemeController.colors.collectAsState()

        // Derive user-friendly status text
        val statusText = when {
            error != null -> "Error loading stream"
            state == RadioViewModel.RadioPlaybackState.Playing -> "Playing Live Stream..."
            state == RadioViewModel.RadioPlaybackState.Paused -> "Paused"
            availability == LightAudioPlayerAvailability.Initializing -> "Connecting..."
            else -> "Stopped"
        }

        // Apply the standard Light Phone theme (follows system-wide Light/Dark mode)
        LightTheme(colors = themeColors) {
            val colors = LightThemeTokens.colors
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .background(colors.background)
            ) {
                // Top Bar with standard back button and tool title
                LightTopBar(
                    leftButton = LightBarButton.LightIcon(LightIcons.BACK, onClick = { goBack() }),
                    center = LightTopBarCenter.Text("Radio")
                )

                // Main "Now Playing" area centered on screen
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .padding(horizontal = 24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center
                ) {
                    // Station Title Row with Favourite Star
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(bottom = 16.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        LightText(
                            text = name,
                            variant = LightTextVariant.Heading,
                            align = TextAlign.Center,
                            maxLines = 3,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier
                                .padding(horizontal = 40.dp)
                                .lightClickable { viewModel.openRename() }
                        )
                        
                        Box(
                            modifier = Modifier
                                .align(Alignment.CenterEnd)
                                .lightClickable { viewModel.toggleFavourite() }
                        ) {
                            com.thelightphone.sdk.ui.LightIcon(
                                icon = if (isFavourite) LightIcons.STAR else LightIcons.STAR_OUTLINE,
                                size = 1.5f
                            )
                        }
                    }

                    // Playback Status Indicator
                    LightText(
                        text = statusText,
                        variant = LightTextVariant.Detail,
                        modifier = Modifier.padding(bottom = 32.dp)
                    )

                    // Media Controls based on state (fixed height container prevents vertical jumping)
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(64.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        when (state) {
                            RadioViewModel.RadioPlaybackState.Stopped -> {
                                Box(
                                    modifier = Modifier
                                        .lightClickable { viewModel.play() }
                                        .padding(12.dp)
                                ) {
                                    LightIcon(
                                        icon = LightIcons.PLAY,
                                        size = 1.8f
                                    )
                                }
                            }
                            RadioViewModel.RadioPlaybackState.Playing -> {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceEvenly,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    if (canSeek) {
                                        Box(
                                            modifier = Modifier
                                                .lightClickable { viewModel.skipBack15() }
                                                .padding(12.dp)
                                        ) {
                                            LightIcon(icon = LightIcons.SKIP_BACKWARD_FIFTEEN, size = 1.8f)
                                        }
                                    } else {
                                        Box(modifier = Modifier.padding(12.dp)) {
                                            Spacer(modifier = Modifier.size(24.dp))
                                        }
                                    }
                                    Box(
                                        modifier = Modifier
                                            .lightClickable { viewModel.stopPlayback() }
                                            .padding(12.dp)
                                    ) {
                                        LightIcon(icon = LightIcons.STOP, size = 1.8f)
                                    }
                                    Box(
                                        modifier = Modifier
                                            .lightClickable { viewModel.pause() }
                                            .padding(12.dp)
                                    ) {
                                        LightIcon(icon = LightIcons.PAUSE, size = 1.8f)
                                    }
                                    if (canSeek) {
                                        Box(
                                            modifier = Modifier
                                                .lightClickable { viewModel.skipForward15() }
                                                .padding(12.dp)
                                        ) {
                                            LightIcon(icon = LightIcons.SKIP_FORWARD_FIFTEEN, size = 1.8f)
                                        }
                                    } else {
                                        Box(modifier = Modifier.padding(12.dp)) {
                                            Spacer(modifier = Modifier.size(24.dp))
                                        }
                                    }
                                }
                            }
                            RadioViewModel.RadioPlaybackState.Paused -> {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceEvenly,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    if (canSeek) {
                                        Box(
                                            modifier = Modifier
                                                .lightClickable { viewModel.skipBack15() }
                                                .padding(12.dp)
                                        ) {
                                            LightIcon(icon = LightIcons.SKIP_BACKWARD_FIFTEEN, size = 1.8f)
                                        }
                                    } else {
                                        Box(modifier = Modifier.padding(12.dp)) {
                                            Spacer(modifier = Modifier.size(24.dp))
                                        }
                                    }
                                    Box(
                                        modifier = Modifier
                                            .lightClickable { viewModel.stopPlayback() }
                                            .padding(12.dp)
                                    ) {
                                        LightIcon(icon = LightIcons.STOP, size = 1.8f)
                                    }
                                    Box(
                                        modifier = Modifier
                                            .lightClickable { viewModel.play() }
                                            .padding(12.dp)
                                    ) {
                                        LightIcon(icon = LightIcons.PLAY, size = 1.8f)
                                    }
                                    if (canSeek) {
                                        Box(
                                            modifier = Modifier
                                                .lightClickable { viewModel.skipForward15() }
                                                .padding(12.dp)
                                        ) {
                                            LightIcon(icon = LightIcons.SKIP_FORWARD_FIFTEEN, size = 1.8f)
                                        }
                                    } else {
                                        Box(modifier = Modifier.padding(12.dp)) {
                                            Spacer(modifier = Modifier.size(24.dp))
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                // Standard LightOS Bottom Navigation Bar (Unified Search)
                LightBottomBar(
                    items = listOf(
                        LightBarButton.LightIcon(LightIcons.SEARCH, onClick = viewModel::openSearch),
                        LightBarButton.LightIcon(LightIcons.LIST, onClick = viewModel::openLibrary)
                    )
                )
            }
        }
    }
}

/**
 * Screen for renaming a station using the standard full-screen editor style.
 */
class RenameScreen(
    private val sealedActivity: SealedLightActivity,
    private val initialName: String
) : LightScreen<String?, SimpleEntryViewModel<String?>>(sealedActivity) {

    override val viewModelClass: Class<SimpleEntryViewModel<String?>> = SimpleEntryViewModel::class.java as Class<SimpleEntryViewModel<String?>>
    override fun createViewModel(): SimpleEntryViewModel<String?> = SimpleEntryViewModel()

    @Composable
    override fun Content() {
        val state = rememberTextFieldState(initialName)
        
        LightTheme(colors = LightThemeColors.Dark) {
            LightTextInputEditor(
                title = "Rename",
                state = state,
                keyboardOptionsFlow = kotlinx.coroutines.flow.MutableStateFlow(defaultKeyboardOptions()),
                onSubmit = { 
                    val trimmed = it.toString().trim()
                    if (trimmed.isNotBlank()) {
                        goBack(trimmed)
                    }
                },
                onBack = { goBack(null) },
                submitLabel = "SAVE",
                singleLine = false 
            )
        }
    }
}

/**
 * Simple concrete ViewModel for text entry screens.
 */
class SimpleEntryViewModel<T> : LightViewModel<T>()
