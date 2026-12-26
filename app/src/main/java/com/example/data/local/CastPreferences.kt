package com.example.data.local

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.example.browser.BrowserBookmark
import com.example.browser.BrowserBookmarkStore
import com.example.browser.BrowserHistoryEntry
import com.example.browser.BrowserHistoryStore
import com.example.browser.BrowserTabState
import com.example.browser.BrowserTabStore
import com.example.stremio.StremioAddon
import com.example.stremio.StremioAddonStore
import com.example.update.GitHubUpdateChecker
import com.example.vlc.CastEngineSettings
import com.example.vlc.ChromecastVideoMode
import com.example.vlc.HwDecodeMode
import com.example.vlc.KodiDeviceStore
import com.example.vlc.RecentCastDevice
import com.example.vlc.RecentCastDeviceStore
import com.example.vlc.SavedKodiDevice
import com.example.vlc.ThemeMode
import com.example.vlc.TranscodeQuality
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.castDataStore: DataStore<Preferences> by preferencesDataStore(name = "castbeam_prefs")

class CastPreferences(private val context: Context) {

    private object Keys {
        val QUALITY = intPreferencesKey("transcode_quality")
        val AUDIO_PASSTHROUGH = booleanPreferencesKey("audio_passthrough")
        val AUTO_TRANSCODE = booleanPreferencesKey("auto_transcode_containers")
        val HW_DECODE = stringPreferencesKey("hw_decode_mode")
        val NETWORK_CACHE_MS = intPreferencesKey("network_cache_ms")
        val THEME_MODE = stringPreferencesKey("theme_mode")
        val STREMIO_ADDONS = stringPreferencesKey("stremio_addons_json")
        val BROWSER_BOOKMARKS = stringPreferencesKey("browser_bookmarks_json")
        val BROWSER_HISTORY = stringPreferencesKey("browser_history_json")
        val BROWSER_TABS = stringPreferencesKey("browser_tabs_json")
        val RECENT_CAST_DEVICES = stringPreferencesKey("recent_cast_devices_json")
        val AD_BLOCK_ENABLED = booleanPreferencesKey("adblock_enabled")
        val CHROMECAST_VIDEO_MODE = stringPreferencesKey("chromecast_video_mode")
        val SAVED_KODI_DEVICES = stringPreferencesKey("saved_kodi_devices_json")
        val GITHUB_UPDATE_REPO = stringPreferencesKey("github_update_repo")
    }

    val engineSettings: Flow<CastEngineSettings> = context.castDataStore.data.map { prefs ->
        CastEngineSettings(
            quality = TranscodeQuality.fromVlcValue(
                prefs[Keys.QUALITY] ?: TranscodeQuality.HIGH.vlcValue
            ),
            audioPassthrough = prefs[Keys.AUDIO_PASSTHROUGH] ?: false,
            autoTranscodeContainers = prefs[Keys.AUTO_TRANSCODE] ?: true,
            hwDecodeMode = prefs[Keys.HW_DECODE]
                ?.let { runCatching { HwDecodeMode.valueOf(it) }.getOrNull() }
                ?: HwDecodeMode.AUTO,
            networkCachingMs = (prefs[Keys.NETWORK_CACHE_MS] ?: 1500).coerceIn(300, 5000),
            chromecastVideoMode = prefs[Keys.CHROMECAST_VIDEO_MODE]
                ?.let { runCatching { ChromecastVideoMode.valueOf(it) }.getOrNull() }
                ?: ChromecastVideoMode.AUTO
        )
    }

    val themeMode: Flow<ThemeMode> = context.castDataStore.data.map { prefs ->
        prefs[Keys.THEME_MODE]
            ?.let { runCatching { ThemeMode.valueOf(it) }.getOrNull() }
            ?: ThemeMode.DARK
    }

    val stremioAddons: Flow<List<StremioAddon>> = context.castDataStore.data.map { prefs ->
        StremioAddonStore.decode(prefs[Keys.STREMIO_ADDONS])
    }

    val browserBookmarks: Flow<List<BrowserBookmark>> = context.castDataStore.data.map { prefs ->
        BrowserBookmarkStore.decode(prefs[Keys.BROWSER_BOOKMARKS])
    }

    val browserHistory: Flow<List<BrowserHistoryEntry>> = context.castDataStore.data.map { prefs ->
        BrowserHistoryStore.decode(prefs[Keys.BROWSER_HISTORY])
    }

    val browserTabs: Flow<Pair<List<BrowserTabState>, String?>> = context.castDataStore.data.map { prefs ->
        BrowserTabStore.decode(prefs[Keys.BROWSER_TABS])
    }

    val recentCastDevices: Flow<List<RecentCastDevice>> = context.castDataStore.data.map { prefs ->
        RecentCastDeviceStore.decode(prefs[Keys.RECENT_CAST_DEVICES])
    }

    val adBlockEnabled: Flow<Boolean> = context.castDataStore.data.map { prefs ->
        prefs[Keys.AD_BLOCK_ENABLED] ?: true
    }

    val savedKodiDevices: Flow<List<SavedKodiDevice>> = context.castDataStore.data.map { prefs ->
        KodiDeviceStore.decode(prefs[Keys.SAVED_KODI_DEVICES])
    }

    val githubUpdateRepo: Flow<String> = context.castDataStore.data.map { prefs ->
        prefs[Keys.GITHUB_UPDATE_REPO]?.takeIf { it.isNotBlank() } ?: GitHubUpdateChecker.DEFAULT_REPO
    }

    suspend fun setQuality(quality: TranscodeQuality) {
        context.castDataStore.edit { it[Keys.QUALITY] = quality.vlcValue }
    }

    suspend fun setAudioPassthrough(enabled: Boolean) {
        context.castDataStore.edit { it[Keys.AUDIO_PASSTHROUGH] = enabled }
    }

    suspend fun setAutoTranscode(enabled: Boolean) {
        context.castDataStore.edit { it[Keys.AUTO_TRANSCODE] = enabled }
    }

    suspend fun setHwDecodeMode(mode: HwDecodeMode) {
        context.castDataStore.edit { it[Keys.HW_DECODE] = mode.name }
    }

    suspend fun setNetworkCachingMs(ms: Int) {
        context.castDataStore.edit { it[Keys.NETWORK_CACHE_MS] = ms.coerceIn(300, 5000) }
    }

    suspend fun setThemeMode(mode: ThemeMode) {
        context.castDataStore.edit { it[Keys.THEME_MODE] = mode.name }
    }

    suspend fun saveStremioAddons(addons: List<StremioAddon>) {
        val encoded = StremioAddonStore.encode(addons)
        context.castDataStore.edit { it[Keys.STREMIO_ADDONS] = encoded }
    }

    suspend fun saveBrowserBookmarks(bookmarks: List<BrowserBookmark>) {
        val encoded = BrowserBookmarkStore.encode(bookmarks)
        context.castDataStore.edit { it[Keys.BROWSER_BOOKMARKS] = encoded }
    }

    suspend fun saveBrowserHistory(entries: List<BrowserHistoryEntry>) {
        val encoded = BrowserHistoryStore.encode(entries)
        context.castDataStore.edit { it[Keys.BROWSER_HISTORY] = encoded }
    }

    suspend fun saveBrowserTabs(tabs: List<BrowserTabState>, activeTabId: String?) {
        val encoded = BrowserTabStore.encode(tabs, activeTabId)
        context.castDataStore.edit { it[Keys.BROWSER_TABS] = encoded }
    }

    suspend fun saveRecentCastDevices(devices: List<RecentCastDevice>) {
        val encoded = RecentCastDeviceStore.encode(devices)
        context.castDataStore.edit { it[Keys.RECENT_CAST_DEVICES] = encoded }
    }

    suspend fun setAdBlockEnabled(enabled: Boolean) {
        context.castDataStore.edit { it[Keys.AD_BLOCK_ENABLED] = enabled }
    }

    suspend fun setChromecastVideoMode(mode: ChromecastVideoMode) {
        context.castDataStore.edit { it[Keys.CHROMECAST_VIDEO_MODE] = mode.name }
    }

    suspend fun saveKodiDevices(devices: List<SavedKodiDevice>) {
        val encoded = KodiDeviceStore.encode(devices)
        context.castDataStore.edit { it[Keys.SAVED_KODI_DEVICES] = encoded }
    }

    suspend fun setGithubUpdateRepo(repo: String) {
        context.castDataStore.edit { it[Keys.GITHUB_UPDATE_REPO] = repo.trim() }
    }
}
