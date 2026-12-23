package com.music.spotui.data.preferences

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import android.net.ConnectivityManager
import com.metrolist.music.constants.AudioQuality

/**
 * User-facing audio quality tiers (Spotify-style). Each maps to the YouTube format
 * selector ([AudioQuality]) and whether to attempt a lossless FLAC source first.
 */
enum class StreamQuality(
    val label: String,
    val detail: String,
    val audioQuality: AudioQuality,
    val lossless: Boolean,
) {
    LOW("Low", "Data saver — smallest size", AudioQuality.LOW, false),
    NORMAL("Normal", "Balanced for the network", AudioQuality.AUTO, false),
    HIGH("High", "Best compressed quality", AudioQuality.HIGH, false),
}

private const val PREF = "settings_prefs"
private const val KEY_WIFI_Q = "stream_quality_wifi"
private const val KEY_CELL_Q = "stream_quality_cellular"
private const val KEY_DL_Q = "download_quality"
private const val KEY_PRELOAD = "preload_enabled"
private const val KEY_CROSSFADE_MS = "crossfade_duration_ms"
private const val KEY_CROSSFADE_DJ = "crossfade_dj_mode"
private const val KEY_WEB_PLAYBACK = "web_playback_enabled"
private const val KEY_VIDEO_FALLBACK = "video_fallback_enabled"
private const val KEY_LIBRARY_GRID = "library_grid_view"
private const val KEY_AUTO_PLAY = "auto_play_startup"
private const val KEY_IGNORE_BATTERY_OPT = "ignore_battery_optimization"
private const val KEY_UPDATE_REPO_URL = "update_repo_url"
private const val KEY_AUDIO_NORMALIZATION = "audio_normalization_enabled"
private const val KEY_AUDIO_NORMALIZATION_MODE = "audio_normalization_mode"
private const val KEY_EQUALIZER_ENABLED = "equalizer_enabled"
private const val KEY_EQUALIZER_PRESET = "equalizer_preset"
private const val KEY_EQUALIZER_BANDS = "equalizer_bands"
private const val KEY_LANGUAGE = "app_language"
private const val KEY_PLAYER_LYRIC_LINE = "player_current_lyric_line"
const val DEFAULT_UPDATE_REPO_URL = "https://github.com/Carlossb02/spotidroid"
internal const val LEGACY_UPDATE_REPO_URL = "https://github.com/Carlossb02/spotui"

/** Off (0s) … 12s. 0 disables crossfade. */
const val CROSSFADE_MIN_MS = 0
const val CROSSFADE_MAX_MS = 12000
const val CROSSFADE_DEFAULT_MS = 6000

private fun prefs(c: Context) = c.getSharedPreferences(PREF, Context.MODE_PRIVATE)

fun isPlayerLyricLineEnabled(c: Context): Boolean = prefs(c).getBoolean(KEY_PLAYER_LYRIC_LINE, true)
fun setPlayerLyricLineEnabled(c: Context, enabled: Boolean) =
    prefs(c).edit().putBoolean(KEY_PLAYER_LYRIC_LINE, enabled).apply()

private fun readQ(c: Context, key: String, def: StreamQuality): StreamQuality =
    runCatching { StreamQuality.valueOf(prefs(c).getString(key, def.name)!!) }.getOrDefault(def)

private fun writeQ(c: Context, key: String, q: StreamQuality) =
    prefs(c).edit().putString(key, q.name).apply()

fun getWifiQuality(c: Context): StreamQuality = readQ(c, KEY_WIFI_Q, StreamQuality.HIGH)
fun setWifiQuality(c: Context, q: StreamQuality) {
    writeQ(c, KEY_WIFI_Q, q)
    com.music.spotui.di.SongPlayer.onQualitySettingChanged(c)
}

fun getCellularQuality(c: Context): StreamQuality = readQ(c, KEY_CELL_Q, StreamQuality.NORMAL)
fun setCellularQuality(c: Context, q: StreamQuality) {
    writeQ(c, KEY_CELL_Q, q)
    com.music.spotui.di.SongPlayer.onQualitySettingChanged(c)
}

fun getDownloadQuality(c: Context): StreamQuality = readQ(c, KEY_DL_Q, StreamQuality.HIGH)
fun setDownloadQuality(c: Context, q: StreamQuality) {
    writeQ(c, KEY_DL_Q, q)
    com.music.spotui.di.SongPlayer.onQualitySettingChanged(c)
}


/** Library layout: false = rows (default), true = Spotify-style 3-column grid. */
fun isLibraryGridView(c: Context): Boolean = prefs(c).getBoolean(KEY_LIBRARY_GRID, false)
fun setLibraryGridView(c: Context, v: Boolean) = prefs(c).edit().putBoolean(KEY_LIBRARY_GRID, v).apply()

private const val USE_SONG_LINKS = "use_synced_song_links"
internal fun useSongLinks(context: Context): Boolean = prefs(context).getBoolean(USE_SONG_LINKS, true)
internal fun setUseSongLinks(context: Context, enabled: Boolean) =
    prefs(context).edit().putBoolean(USE_SONG_LINKS, enabled).apply()

private const val SHOW_PRELOAD = "show_preload_progress"
fun setShowPreload(context: Context, enabled: Boolean) =
    prefs(context).edit().putBoolean(SHOW_PRELOAD, enabled).apply()

@androidx.compose.runtime.Composable
internal fun showPreloadProgress(): Boolean {
    val context = androidx.compose.ui.platform.LocalContext.current
    val settings = androidx.compose.runtime.remember(context) { prefs(context) }
    var enabled by androidx.compose.runtime.remember(settings) {
        androidx.compose.runtime.mutableStateOf(settings.getBoolean(SHOW_PRELOAD, false))
    }
    // A tablet can keep the player mounted while the settings pane is open.
    androidx.compose.runtime.DisposableEffect(settings) {
        val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { preferences, key ->
            if (key == SHOW_PRELOAD || key == null) enabled = preferences.getBoolean(SHOW_PRELOAD, false)
        }
        settings.registerOnSharedPreferenceChangeListener(listener)
        onDispose { settings.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    return enabled
}

fun isPreloadEnabled(c: Context): Boolean = prefs(c).getBoolean(KEY_PRELOAD, true)
fun setPreloadEnabled(c: Context, v: Boolean) = prefs(c).edit().putBoolean(KEY_PRELOAD, v).apply()
fun getPreloadSongCount(c:Context)=prefs(c).getInt("preload_next_count",3).coerceIn(1,5)
fun setPreloadSongCount(c:Context,value:Int)=prefs(c).edit().putInt("preload_next_count",value.coerceIn(1,5)).apply()
fun isPreloadWifiOnly(c:Context)=prefs(c).getBoolean("preload_wifi_only",false)
fun setPreloadWifiOnly(c:Context,value:Boolean)=prefs(c).edit().putBoolean("preload_wifi_only",value).apply()

/**
 * YouTube account cookie (captured from an in-app WebView login). Passed to the
 * InnerTube client so age-restricted / login-required videos resolve. Empty when
 * not signed in — the app then uses anonymous YouTube access.
 */
private const val KEY_YT_COOKIE = "youtube_cookie"
fun getYoutubeCookie(c: Context): String = prefs(c).getString(KEY_YT_COOKIE, "").orEmpty()
fun setYoutubeCookie(c: Context, v: String) = prefs(c).edit().putString(KEY_YT_COOKIE, v).apply()
fun isYoutubeLoggedIn(c: Context): Boolean = getYoutubeCookie(c).contains("SAPISID")

/**
 * Play audio through Spotify's own web player in a hidden WebView (real Spotify
 * streaming, no decryption/bypass). DEFAULT OFF (and hidden from Settings) — the
 * YouTube/FLAC engine is the primary source; this path is real-time only with no
 * download/crossfade support.
 */
fun isWebPlaybackEnabled(c: Context): Boolean = prefs(c).getBoolean(KEY_WEB_PLAYBACK, false)
fun setWebPlaybackEnabled(c: Context, v: Boolean) = prefs(c).edit().putBoolean(KEY_WEB_PLAYBACK, v).apply()

fun isAutoPlayEnabled(c: Context): Boolean = prefs(c).getBoolean(KEY_AUTO_PLAY, false)
fun setAutoPlayEnabled(c: Context, v: Boolean) = prefs(c).edit().putBoolean(KEY_AUTO_PLAY, v).apply()

fun isVideoFallbackEnabled(c: Context): Boolean = prefs(c).getBoolean(KEY_VIDEO_FALLBACK, true)
fun setVideoFallbackEnabled(c: Context, v: Boolean) =
    prefs(c).edit().putBoolean(KEY_VIDEO_FALLBACK, v).apply()

/**
 * Crossfade overlap length in ms (0 = off). When > 0, the end of each track is blended
 * into the start of the next over this window.
 */
fun getCrossfadeMs(c: Context): Int = prefs(c).getInt(KEY_CROSSFADE_MS, 0)
fun setCrossfadeMs(c: Context, ms: Int) =
    prefs(c).edit().putInt(KEY_CROSSFADE_MS, ms.coerceIn(CROSSFADE_MIN_MS, CROSSFADE_MAX_MS)).apply()

fun isCrossfadeEnabled(c: Context): Boolean = getCrossfadeMs(c) > 0

/** DJ-style mixing: low-pass the outgoing track and high-pass the incoming one during the blend. */
fun isCrossfadeDjMode(c: Context): Boolean = prefs(c).getBoolean(KEY_CROSSFADE_DJ, false)
fun setCrossfadeDjMode(c: Context, v: Boolean) = prefs(c).edit().putBoolean(KEY_CROSSFADE_DJ, v).apply()

fun isIgnoreBatteryOptimization(c: Context): Boolean = prefs(c).getBoolean(KEY_IGNORE_BATTERY_OPT, false)
fun setIgnoreBatteryOptimization(c: Context, v: Boolean) = prefs(c).edit().putBoolean(KEY_IGNORE_BATTERY_OPT, v).apply()

fun getUpdateRepoUrl(c: Context): String {
    val stored = prefs(c).getString(KEY_UPDATE_REPO_URL, DEFAULT_UPDATE_REPO_URL).orEmpty()
    val repository = stored.trim().trimEnd('/').removeSuffix("/releases/latest")
        .removeSuffix("/releases").removeSuffix(".git")
    return if (stored.isBlank() || !stored.contains("Carlossb02", ignoreCase = true) ||
        repository.equals(LEGACY_UPDATE_REPO_URL, ignoreCase = true) ||
        repository.equals(DEFAULT_UPDATE_REPO_URL, ignoreCase = true)
    ) DEFAULT_UPDATE_REPO_URL else stored
}

fun setUpdateRepoUrl(c: Context, url: String) =
    prefs(c).edit().putString(KEY_UPDATE_REPO_URL, url).apply()

fun resetUpdateRepoUrl(c: Context) =
    prefs(c).edit().remove(KEY_UPDATE_REPO_URL).apply()

/**
 * The streaming quality to use for the *current* active network: the cellular setting
 * on a metered connection (mobile data / metered hotspot), the Wi-Fi setting otherwise.
 */
fun currentStreamingQuality(c: Context): StreamQuality {
    val cm = c.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    return if (cm.isActiveNetworkMetered) getCellularQuality(c) else getWifiQuality(c)
}


enum class AudioProviderOrderItem(val id: String, val displayName: String) {
    AMAZON("amazon", "Amazon Music"),
    QOBUZ("qobuz", "Qobuz"),
    TIDAL("tidal", "TIDAL"),
    DEEZER("deezer", "Deezer"),
    SPOTIFLAC("spotiflac", "SpotiFLAC (Community)"),
    SOUNDCLOUD("soundcloud", "SoundCloud"),
    YOUTUBE_MUSIC("youtube", "YouTube Music"),
}

private const val KEY_AUDIO_PROVIDER_ORDER = "audio_provider_order"

fun getAudioProviderOrder(c: Context): List<AudioProviderOrderItem> {
    val defaultList = listOf(
        AudioProviderOrderItem.DEEZER,
        AudioProviderOrderItem.SPOTIFLAC,
        AudioProviderOrderItem.AMAZON,
        AudioProviderOrderItem.QOBUZ,
        AudioProviderOrderItem.TIDAL,
        AudioProviderOrderItem.SOUNDCLOUD,
        AudioProviderOrderItem.YOUTUBE_MUSIC,
    )
    val raw = prefs(c).getString(KEY_AUDIO_PROVIDER_ORDER, null)
    if (raw.isNullOrBlank()) {
        return defaultList
    }
    val parsed = runCatching {
        raw.split(",").mapNotNull { name ->
            AudioProviderOrderItem.values().firstOrNull { it.id == name || it.name == name }
        }
    }.getOrDefault(defaultList)

    val missing = AudioProviderOrderItem.values().filter { it !in parsed }
    return if (missing.isNotEmpty()) {
        val complete = (parsed + missing).distinct()
        setAudioProviderOrder(c, complete)
        complete
    } else {
        parsed
    }
}

fun setAudioProviderOrder(c: Context, order: List<AudioProviderOrderItem>) {
    prefs(c).edit().putString(KEY_AUDIO_PROVIDER_ORDER, order.joinToString(",") { it.id }).apply()
    com.music.spotui.di.SongPlayer.onQualitySettingChanged(c)
}

private const val KEY_DISABLED_AUDIO_PROVIDERS = "disabled_audio_providers"

fun getDisabledAudioProviders(c: Context): Set<String> {
    val all = AudioProviderOrderItem.values().filter { it != AudioProviderOrderItem.YOUTUBE_MUSIC }.map { it.id }.toSet()
    return prefs(c).getStringSet(KEY_DISABLED_AUDIO_PROVIDERS, all) ?: all
}

fun isAudioProviderEnabled(c: Context, providerId: String): Boolean {
    if (providerId == AudioProviderOrderItem.YOUTUBE_MUSIC.id || providerId == AudioProviderOrderItem.YOUTUBE_MUSIC.name) return true
    return false
}

fun setAudioProviderEnabled(c: Context, providerId: String, enabled: Boolean) {
    if (providerId == AudioProviderOrderItem.YOUTUBE_MUSIC.id || providerId == AudioProviderOrderItem.YOUTUBE_MUSIC.name) return
    val disabled = getDisabledAudioProviders(c).toMutableSet()
    if (enabled) {
        disabled.remove(providerId)
    } else {
        disabled.add(providerId)
    }
    prefs(c).edit().putStringSet(KEY_DISABLED_AUDIO_PROVIDERS, disabled).apply()
    com.music.spotui.di.SongPlayer.onQualitySettingChanged(c)
}

fun getEnabledAudioProviderOrder(c: Context): List<AudioProviderOrderItem> {
    return getAudioProviderOrder(c).filter { isAudioProviderEnabled(c, it.id) }
}

enum class NormalizationMode(val id: String) {
    OFF("off"),
    SUAVE("suave"),
    BALANCED_BETA("balanced_beta"),
    YOUTUBE_METADATA("youtube_metadata"),
}

fun getAudioNormalizationMode(c: Context): NormalizationMode {
    val raw = prefs(c).getString(KEY_AUDIO_NORMALIZATION_MODE, null)
    if (raw != null) {
        return when (raw) {
            NormalizationMode.SUAVE.id, NormalizationMode.BALANCED_BETA.id -> NormalizationMode.SUAVE
            NormalizationMode.YOUTUBE_METADATA.id -> NormalizationMode.YOUTUBE_METADATA
            else -> NormalizationMode.OFF
        }
    }
    val legacyEnabled = prefs(c).getBoolean(KEY_AUDIO_NORMALIZATION, false)
    return if (legacyEnabled) NormalizationMode.SUAVE else NormalizationMode.OFF
}

fun setAudioNormalizationMode(c: Context, mode: NormalizationMode) {
    val supportedMode = if (mode == NormalizationMode.BALANCED_BETA) NormalizationMode.SUAVE else mode
    prefs(c).edit()
        .putString(KEY_AUDIO_NORMALIZATION_MODE, supportedMode.id)
        .putBoolean(KEY_AUDIO_NORMALIZATION, supportedMode != NormalizationMode.OFF)
        .apply()
    com.music.spotui.di.SongPlayer.onNormalizationSettingChanged(c)
}

fun isAudioNormalizationEnabled(c: Context): Boolean =
    getAudioNormalizationMode(c) != NormalizationMode.OFF

fun setAudioNormalizationEnabled(c: Context, v: Boolean) {
    val newMode = if (v) NormalizationMode.SUAVE else NormalizationMode.OFF
    setAudioNormalizationMode(c, newMode)
}

fun isEqualizerEnabled(c: Context): Boolean = prefs(c).getBoolean(KEY_EQUALIZER_ENABLED, false)
fun setEqualizerEnabled(c: Context, v: Boolean) {
    prefs(c).edit().putBoolean(KEY_EQUALIZER_ENABLED, v).apply()
    com.music.spotui.di.SongPlayer.onEqualizerSettingChanged(c)
}

fun getEqualizerPreset(c: Context): String = prefs(c).getString(KEY_EQUALIZER_PRESET, "Flat") ?: "Flat"
fun setEqualizerPreset(c: Context, preset: String) {
    prefs(c).edit().putString(KEY_EQUALIZER_PRESET, preset).apply()
    com.music.spotui.di.SongPlayer.onEqualizerSettingChanged(c)
}

private const val KEY_CUSTOM_EQUALIZER_BANDS = "custom_equalizer_bands"

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
fun getEqualizerBandGains(c: Context): FloatArray {
    val preset = getEqualizerPreset(c)
    if (preset != "Custom") {
        return com.music.spotui.audio.EqualizerAudioProcessor.PRESETS[preset]
            ?: FloatArray(com.music.spotui.audio.EqualizerAudioProcessor.BAND_COUNT) { 0f }
    }
    val raw = prefs(c).getString(KEY_CUSTOM_EQUALIZER_BANDS, "") ?: ""
    if (raw.isBlank()) {
        return com.music.spotui.audio.EqualizerAudioProcessor.PRESETS["Flat"]
            ?: FloatArray(com.music.spotui.audio.EqualizerAudioProcessor.BAND_COUNT) { 0f }
    }
    return try {
        val parts = raw.split(",").map { it.toFloat() }
        when (parts.size) {
            com.music.spotui.audio.EqualizerAudioProcessor.BAND_COUNT -> parts.toFloatArray()
            5 -> floatArrayOf(
                parts[0],
                parts[0] * 0.6f + parts[1] * 0.4f,
                parts[1] * 0.5f + parts[2] * 0.5f,
                parts[2],
                parts[3],
                parts[4]
            )
            else -> FloatArray(com.music.spotui.audio.EqualizerAudioProcessor.BAND_COUNT) { 0f }
        }
    } catch (e: Exception) {
        FloatArray(com.music.spotui.audio.EqualizerAudioProcessor.BAND_COUNT) { 0f }
    }
}

fun setEqualizerBandGains(c: Context, gains: FloatArray) {
    val str = gains.joinToString(",") { it.toString() }
    prefs(c).edit().putString(KEY_CUSTOM_EQUALIZER_BANDS, str).apply()
    setEqualizerPreset(c, "Custom")
    com.music.spotui.di.SongPlayer.onEqualizerSettingChanged(c)
}

fun getAppLanguage(c: Context): String = prefs(c).getString(KEY_LANGUAGE, "es") ?: "es"

/** Live language preference; Compose observes it at the root and in legacy UI strings. */
object SpotidroidLanguage {
    var current by androidx.compose.runtime.mutableStateOf("es")
        private set

    fun initialize(context: Context) { current = getAppLanguage(context) }

    fun change(context: Context, language: String) {
        val normalized = if (language == "en") "en" else "es"
        prefs(context).edit().putString(KEY_LANGUAGE, normalized).apply()
        current = normalized
    }
}

fun setAppLanguage(c: Context, lang: String) {
    SpotidroidLanguage.change(c, lang)
}





