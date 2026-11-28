// Initial build design compiled by Rob Ashcroft, August 2026
package com.thelightphone.radio

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewModelScope
import com.thelightphone.sdk.LightScreen
import com.thelightphone.sdk.LightViewModel
import com.thelightphone.sdk.SealedLightActivity
import com.thelightphone.sdk.SimpleLightScreen
import com.thelightphone.sdk.rememberKeyboardOptions
import com.thelightphone.sdk.ui.*
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.*
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.*
import io.ktor.http.*
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.net.URLEncoder

/**
 * Data model for the Radio Browser API response.
 */
@Serializable
data class RadioBrowserStation(
    @SerialName("name") val name: String,
    @SerialName("url") val url: String,
    @SerialName("url_resolved") val urlResolved: String? = null,
    @SerialName("country") val country: String? = null,
    @SerialName("tags") val tags: String? = null,
    @SerialName("codec") val codec: String? = null,
    @SerialName("bitrate") val bitrate: Int? = null
)

/**
 * Enum for the Search Hub tabs.
 */
enum class SearchTab {
    Search,
    History
}

/**
 * Enum for the Search modes within the Search tab.
 */
enum class SearchMode {
    Input,
    Results
}

data class EditorRequest(
    val title: String,
    val initialValue: String,
    val autoCapitalize: Boolean = false,
)

class SearchInputEditorScreen(
    sealedActivity: SealedLightActivity,
    private val editorRequest: EditorRequest
) : SimpleLightScreen<String>(sealedActivity) {

    @Composable
    override fun Content() {
        val textState = rememberTextFieldState(editorRequest.initialValue)
        val themeColors by LightThemeController.colors.collectAsState()
        val keyboardOptionsFlow = rememberKeyboardOptions()
        LightTheme(colors = themeColors) {
            LightTextInputEditor(
                title = editorRequest.title,
                state = textState,
                keyboardOptionsFlow = keyboardOptionsFlow,
                onSubmit = { result: CharSequence -> goBack(result.toString()) },
                onBack = { goBack(null) },
                modifier = Modifier.background(LightThemeTokens.colors.background),
                autoCapitalize = editorRequest.autoCapitalize,
            )
        }
    }
}

/**
 * Logic for searching stations and managing search history.
 */
class SearchViewModel(private val filesDir: File) : LightViewModel<Station?>() {
    private val client = HttpClient(OkHttp) {
        install(ContentNegotiation) { json(Json { ignoreUnknownKeys = true }) }
        install(DefaultRequest) { header("User-Agent", "LightPhoneRadioTool/1.0") }
        install(HttpTimeout) {
            requestTimeoutMillis = 10000
            connectTimeoutMillis = 10000
        }
    }

    private val historyFile = File(filesDir, "search_history.json")
    private var currentScreen: SimpleLightScreen<Station?>? = null
    
    val results = MutableStateFlow<List<RadioBrowserStation>>(emptyList())
    val searchHistory = MutableStateFlow<List<String>>(emptyList())
    val isSearching = MutableStateFlow(false)
    val hasPerformedSearch = MutableStateFlow(false)
    val activeQuery = MutableStateFlow("")
    val directUrlResult = MutableStateFlow<Station?>(null)
    val directUrlError = MutableStateFlow<String?>(null)
    val mode = MutableStateFlow(SearchMode.Input)
    val activeTab = MutableStateFlow(SearchTab.Search)

    init {
        loadHistory()
    }

    override fun onScreenShow(screen: SimpleLightScreen<Station?>) {
        currentScreen = screen
        // Always reset to Search tab when entering from Home
        activeTab.value = SearchTab.Search
        if (!hasPerformedSearch.value) {
            mode.value = SearchMode.Input
        }
    }

    private fun loadHistory() {
        if (historyFile.exists()) {
            try {
                searchHistory.value = Json.decodeFromString(historyFile.readText())
            } catch (e: Exception) {}
        }
    }

    private fun saveHistory() {
        try {
            historyFile.writeText(Json.encodeToString(searchHistory.value))
        } catch (e: Exception) {}
    }

    fun addToHistory(query: String) {
        val trimmed = query.trim()
        if (trimmed.length < 2) return
        val newList = searchHistory.value.toMutableList()
        newList.removeAll { it.equals(trimmed, ignoreCase = true) }
        newList.add(0, trimmed)
        if (newList.size > 15) newList.removeAt(newList.size - 1)
        searchHistory.value = newList
        saveHistory()
    }

    fun removeFromHistory(query: String) {
        val newList = searchHistory.value.toMutableList()
        newList.remove(query)
        searchHistory.value = newList
        saveHistory()
    }

    fun search(query: CharSequence) {
        val name = query.toString().trim()
        if (name.length < 2) return
        
        activeQuery.value = name
        hasPerformedSearch.value = true
        mode.value = SearchMode.Results
        activeTab.value = SearchTab.Search
        addToHistory(name)
        
        viewModelScope.launch {
            try {
                isSearching.value = true
                results.value = emptyList()
                directUrlResult.value = null
                directUrlError.value = null

                val isLikelyAddress = name.contains(".") && !name.contains(" ")

                if (isLikelyAddress) {
                    val hostWithoutProtocol = name
                        .removePrefix("http://")
                        .removePrefix("https://")
                        .removeSuffix("/")
                        .removeSuffix(";")

                    val candidates = mutableListOf<String>()
                    candidates.add("https://$hostWithoutProtocol/;")
                    candidates.add("https://$hostWithoutProtocol;")
                    candidates.add("https://$hostWithoutProtocol")
                    candidates.add("http://$hostWithoutProtocol/;")
                    candidates.add("http://$hostWithoutProtocol;")
                    candidates.add("http://$hostWithoutProtocol")

                    val sanitizedHttp = sanitizeUrl(name)
                    candidates.add(sanitizedHttp)
                    candidates.add(sanitizedHttp.replace("http://", "https://"))
                    if (!sanitizedHttp.endsWith(";")) {
                        candidates.add(if (sanitizedHttp.endsWith("/")) "${sanitizedHttp};" else "${sanitizedHttp}/;")
                        candidates.add(if (sanitizedHttp.endsWith("/")) "${sanitizedHttp.replace("http://", "https://")};" else "${sanitizedHttp.replace("http://", "https://")}/;")
                    }

                    var validUrl: String? = null
                    for (candidate in candidates.distinct()) {
                        if (validateStreamUrl(candidate)) {
                            validUrl = candidate
                            break
                        }
                    }

                    if (validUrl != null) {
                        directUrlResult.value = Station(name = "Untitled", url = validUrl)
                        return@launch
                    } else {
                        directUrlError.value = "No results found"
                        return@launch
                    }
                }

                try {
                    val searchWords = name.split(" ").filter { it.isNotBlank() }
                    
                    val encodedName = URLEncoder.encode(name, "UTF-8")
                    val standardUrl = "https://de1.api.radio-browser.info/json/stations/search?name=$encodedName&limit=50&hidebroken=true&order=clickcount&reverse=true"
                    val standardResponse: List<RadioBrowserStation> = client.get(standardUrl).body()
                    
                    if (standardResponse.size >= 5) {
                        results.value = standardResponse
                    } else {
                        val significantWord = searchWords.maxByOrNull { it.length } ?: name
                        val encodedWord = URLEncoder.encode(significantWord, "UTF-8")
                        val broadUrl = "https://de1.api.radio-browser.info/json/stations/search?name=$encodedWord&limit=100&hidebroken=true&order=clickcount&reverse=true"
                        val broadResponse: List<RadioBrowserStation> = client.get(broadUrl).body()
                        
                        val filtered = broadResponse.filter { station ->
                            searchWords.all { word -> 
                                station.name.contains(word, ignoreCase = true) || 
                                (station.tags?.contains(word, ignoreCase = true) == true)
                            }
                        }
                        
                        results.value = (standardResponse + filtered).distinctBy { it.url }
                    }
                } catch (e: Exception) {
                    results.value = emptyList()
                }
            } finally {
                isSearching.value = false
            }
        }
    }

    private suspend fun validateStreamUrl(urlString: String): Boolean {
        return try {
            client.prepareRequest {
                url(urlString)
                method = HttpMethod.Get
                header("Icy-MetaData", "1")
                header("User-Agent", "LightPhoneRadioTool/1.0")
                timeout {
                    requestTimeoutMillis = 5000
                    connectTimeoutMillis = 5000
                    socketTimeoutMillis = 5000
                }
            }.execute { response ->
                val status = response.status
                if (status.isSuccess() || status == HttpStatusCode.MovedPermanently || status == HttpStatusCode.Found) {
                    val contentType = response.contentType()?.toString()?.lowercase() ?: ""
                    contentType.contains("audio") || 
                    contentType.contains("mpegurl") || 
                    contentType.contains("application/ogg") ||
                    contentType.contains("application/vnd.apple.mpegurl") ||
                    contentType.contains("application/x-mpegurl") ||
                    contentType.contains("octet-stream")
                } else {
                    false
                }
            }
        } catch (e: Exception) {
            false
        }
    }



    private fun sanitizeUrl(input: String): String {
        var url = input.trim()
        if (url.isBlank()) return url
        if (!url.startsWith("http://") && !url.startsWith("https://")) url = "http://$url"
        if (url.contains(";") || url.lowercase().contains(".m3u8")) return url
        val protocolEnd = url.indexOf("://") + 3
        val firstSlash = url.indexOf("/", protocolEnd)
        if (firstSlash == -1 || firstSlash == url.length - 1) {
            val hostPart = if (firstSlash == -1) url.substring(protocolEnd) else url.substring(protocolEnd, firstSlash)
            val isLegacy = hostPart.firstOrNull()?.isDigit() == true || hostPart.contains(":")
            if (isLegacy) return if (url.endsWith("/")) "${url};" else "${url}/;"
        }
        val hostPartEnd = if (firstSlash == -1) url.length else firstSlash
        val hostPart = url.substring(protocolEnd, hostPartEnd)
        val isLegacyPort = hostPart.contains(":8000") || hostPart.contains(":18442") || hostPart.contains(":8002") || hostPart.contains(":8005") || hostPart.contains(":7000")
        if (isLegacyPort) return "${url};"
        return url
    }

    fun selectStation(station: RadioBrowserStation) {
        val name = if (station.name == "Untitled") "Untitled" else station.name
        val streamUrl = if (station.urlResolved?.contains(".") == true && !station.urlResolved.endsWith(".")) station.urlResolved else station.url
        currentScreen?.goBack(Station(name, streamUrl))
    }

    fun setActiveTab(tab: SearchTab) { activeTab.value = tab }

    override fun onCleared() {
        client.close()
        super.onCleared()
    }
}

/**
 * Tabbed Search Hub implementation.
 */
class SearchScreen(private val sealedActivity: SealedLightActivity) : LightScreen<Station?, SearchViewModel>(sealedActivity) {
    override val viewModelClass = SearchViewModel::class.java
    override fun createViewModel() = SearchViewModel(lightContext.filesDir)

    private fun openEditor(initialValue: String) {
        val editorRequest = EditorRequest(
            title = "Search",
            initialValue = initialValue,
            autoCapitalize = false,
        )
        navigateTo(
            screenFactory = { SearchInputEditorScreen(it, editorRequest) },
            resultCallback = { query ->
                if (query.isNotBlank()) {
                    viewModel.search(query)
                }
            }
        )
    }

    @Composable
    override fun Content() {
        val results by viewModel.results.collectAsState()
        val directUrl by viewModel.directUrlResult.collectAsState()
        val directError by viewModel.directUrlError.collectAsState()
        val history by viewModel.searchHistory.collectAsState()
        val searching by viewModel.isSearching.collectAsState()
        val hasSearched by viewModel.hasPerformedSearch.collectAsState()
        val activeQuery by viewModel.activeQuery.collectAsState()
        val mode by viewModel.mode.collectAsState()
        val activeTab by viewModel.activeTab.collectAsState()

        LightTheme(colors = LightThemeColors.Dark) {
            val colors = LightThemeTokens.colors
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .background(colors.background)
            ) {
                // 1. TOP BAR
                LightTopBar(
                    leftButton = LightBarButton.LightIcon(LightIcons.BACK, onClick = { goBack() }),
                    center = LightTopBarCenter.Text("Find stations"),
                    rightButton = null
                )

                // 2. TABS
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 24.dp, vertical = 16.dp),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    TabItem("Search", activeTab == SearchTab.Search) { viewModel.setActiveTab(SearchTab.Search) }
                    TabItem("History", activeTab == SearchTab.History) { viewModel.setActiveTab(SearchTab.History) }
                }

                Column(modifier = Modifier.weight(1f)) {
                    if (activeTab == SearchTab.Search) {
                        if (mode == SearchMode.Input) {
                            // 3. LIGHT TEXT FIELD INPUT SCREEN
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 24.dp, vertical = 16.dp)
                            ) {
                                LightTextField(
                                    label = "Search:",
                                    value = activeQuery,
                                    placeholder = "keywords, station, or IP",
                                    onClick = { openEditor(activeQuery) },
                                    modifier = Modifier.fillMaxWidth()
                                )
                            }
                        } else {
                            ResultsListView(results, directUrl, directError, searching, hasSearched, activeQuery)
                        }
                    } else {
                        HistoryListView(history)
                    }
                }

                // Bottom bar for Results mode ("NEW SEARCH" button matching SUBMIT style)
                if (activeTab == SearchTab.Search && mode == SearchMode.Results) {
                    LightBottomBar(
                        items = listOf(
                            LightBarButton.Text(
                                text = "NEW SEARCH",
                                onClick = { openEditor("") }
                            )
                        )
                    )
                }
            }
        }
    }

    @Composable
    private fun RowScope.TabItem(text: String, isActive: Boolean, onClick: () -> Unit) {
        val colors = LightThemeTokens.colors
        Column(
            modifier = Modifier
                .weight(1f)
                .lightClickable(onClick = onClick),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            LightText(
                text = text,
                variant = LightTextVariant.Subheading,
            )
            if (isActive) {
                Box(
                    modifier = Modifier
                        .padding(top = 4.dp)
                        .fillMaxWidth(0.6f)
                        .height(2.dp)
                        .background(colors.content)
                )
            }
        }
    }

    @Composable
    private fun ResultsListView(results: List<RadioBrowserStation>, directUrl: Station?, directError: String?, searching: Boolean, hasSearched: Boolean, activeQuery: String) {
        Column(modifier = Modifier.fillMaxSize().padding(horizontal = 24.dp)) {
            if (searching) {
                LightText("Searching for \"$activeQuery\"...", variant = LightTextVariant.Detail, modifier = Modifier.padding(vertical = 16.dp))
            } else if (hasSearched && results.isEmpty() && directUrl == null) {
                LightText(directError ?: "No results found", variant = LightTextVariant.Detail, modifier = Modifier.padding(vertical = 16.dp))
            } else {
                LightText("Results for \"$activeQuery\"", variant = LightTextVariant.Detail, modifier = Modifier.padding(vertical = 16.dp))
            }
            LightScrollView(modifier = Modifier.weight(1f)) {
                Column {
                    directUrl?.let { station ->
                        SearchResultRow(RadioBrowserStation(station.name, station.url), isDirect = true) {
                            viewModel.selectStation(RadioBrowserStation(station.name, station.url))
                        }
                    }
                    results.forEach { station -> SearchResultRow(station) { viewModel.selectStation(station) } }
                }
            }
        }
    }

    @Composable
    private fun HistoryListView(history: List<String>) {
        Column(modifier = Modifier.fillMaxSize().padding(horizontal = 24.dp)) {
            if (history.isEmpty()) {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    LightText("No recent searches", variant = LightTextVariant.Copy)
                }
            } else {
                LightScrollView(modifier = Modifier.weight(1f)) {
                    Column(modifier = Modifier.padding(top = 16.dp)) {
                        history.forEach { item ->
                            HistoryRow(query = item, onSelect = { 
                                openEditor(item)
                            }, onDelete = { viewModel.removeFromHistory(item) })
                        }
                    }
                }
            }
        }
    }

    @Composable
    private fun SearchResultRow(station: RadioBrowserStation, isDirect: Boolean = false, onClick: () -> Unit) {
        Column(modifier = Modifier.fillMaxWidth().lightClickable(onClick = onClick).padding(vertical = 12.dp)) {
            LightText(text = station.name.ifBlank { station.url }, variant = LightTextVariant.Copy)
            LightText(text = if (isDirect) "Verified direct stream" else station.url, variant = LightTextVariant.Fine, maxLines = 1)
        }
    }

    @Composable
    private fun HistoryRow(query: String, onSelect: () -> Unit, onDelete: () -> Unit) {
        Row(modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Spacer(modifier = Modifier.width(34.dp))
            Box(modifier = Modifier.weight(1f).lightClickable(onClick = onSelect)) {
                LightText(text = query, variant = LightTextVariant.Copy)
            }
            Box(
                modifier = Modifier
                    .padding(start = 16.dp)
                    .lightClickable(onClick = onDelete)
            ) {
                LightIcon(
                    icon = LightIcons.CLOSE,
                    modifier = Modifier.padding(8.dp),
                    size = 1.5f
                )
            }
        }
    }
}
