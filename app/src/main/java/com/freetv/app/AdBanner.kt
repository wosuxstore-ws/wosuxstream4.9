package com.freetv.app

import android.content.Context
import coil.imageLoader
import coil.request.CachePolicy
import coil.request.ImageRequest
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI

/**
 * Top banners for the shop products. The pictures / videos and a small list file (banners.json) sit on your own web hosting (cPanel).
 * The app talks to that hosting directly: no Firebase, no ad network, no other service.
 */
object AdConfig {
    /** CHANGE THIS: the full address of your banners.json on your cPanel hosting (see README, "Banners from your cPanel"). */
    const val FEED_URL = "https://wosux.com/ads/banners.json"

    /** Seconds a picture stays on screen when banners.json gives no "seconds". */
    const val DEFAULT_SECONDS = 6

    /** At most this many banners are used. */
    const val MAX_BANNERS = 10

    /** Home asks the server again for the list after this many milliseconds (when Home is shown again). */
    const val REFRESH_MS = 5 * 60 * 1000L

    /** False while FEED_URL still is the placeholder: then the app does not call any server and shows no banner. */
    val isConfigured: Boolean
        get() = FEED_URL.startsWith("http") && !FEED_URL.contains("yourdomain.com")
}

/** One banner. [src] is a full address of a picture or video. [link] (http / https only) opens in the phone's browser when the banner is clicked. */
data class AdBanner(
    val src: String,
    val link: String?,
    val isVideo: Boolean,
    val seconds: Int,
    /** A picture inside the app (drawable id), used instead of [src]. 0 = none. */
    val localRes: Int = 0
)

object AdRepository {

    /** Shown while the server cannot be reached (no internet, server down). The picture is inside the APK. */
    val OFFLINE: List<AdBanner> = listOf(
        AdBanner("", "https://wosux.com", false, AdConfig.DEFAULT_SECONDS, R.drawable.offline_banner)
    )

    private val VIDEO_EXT = listOf(".mp4", ".webm", ".m3u8", ".mkv", ".3gp", ".mov")

    // The last good banners.json is kept on the phone, so the next app start shows the real banners at once (no wait for the server)
    private var sp: android.content.SharedPreferences? = null
    private const val KEY_FEED = "feed"

    fun init(context: Context) {
        sp = context.applicationContext.getSharedPreferences("freetv_ads", Context.MODE_PRIVATE)
    }

    /** The banners of the last successful download (instant, no network), or null when there is none yet. */
    fun cached(): List<AdBanner>? {
        val text = sp?.getString(KEY_FEED, null) ?: return null
        return try { parse(text)?.takeIf { it.isNotEmpty() } } catch (e: Exception) { null }
    }

    /**
     * Loads the banner pictures into Coil's memory cache (and the disk cache) ahead of time, so they are on screen the moment they are shown.
     * [refresh] = true downloads them again (a picture replaced on your hosting is picked up) while the old copy keeps being shown meanwhile.
     */
    fun preload(context: Context, list: List<AdBanner>, refresh: Boolean) {
        val loader = context.applicationContext.imageLoader
        for (b in list) {
            if (b.isVideo || b.localRes != 0 || b.src.isEmpty()) continue
            loader.enqueue(request(context, b.src, refresh))
        }
    }

    /**
     * App start: downloads banners.json and ALL banner pictures right away on a background thread, in parallel with the splash screen,
     * so on the very first open the pictures are already in the cache when Home appears.
     */
    fun warmUp(context: Context) {
        if (!AdConfig.isConfigured) return
        val app = context.applicationContext
        Thread({
            val list = fetch() ?: return@Thread
            preload(app, list, refresh = false)
        }, "ads-warmup").apply { isDaemon = true; start() }
    }

    /** For a new / changed list: waits (3 s at most) until the first picture is loaded, then loads the others in the background. */
    suspend fun preloadFirst(context: Context, list: List<AdBanner>) {
        val loader = context.applicationContext.imageLoader
        val first = list.firstOrNull()
        if (first != null && !first.isVideo && first.localRes == 0 && first.src.isNotEmpty()) {
            kotlinx.coroutines.withTimeoutOrNull(3000L) { loader.execute(request(context, first.src)) }
        }
        preload(context, list, refresh = false)
    }

    /** Same request for showing and for preloading, so both use the same cache entry. */
    fun request(context: Context, data: Any, refresh: Boolean = false): ImageRequest =
        ImageRequest.Builder(context.applicationContext)
            .data(data)
            .size(1920, 1920) // sharp on large screens, even if the box was smaller when loading started
            .memoryCachePolicy(CachePolicy.ENABLED)
            .diskCachePolicy(if (refresh) CachePolicy.WRITE_ONLY else CachePolicy.ENABLED)
            .build()

    /**
     * Downloads and reads banners.json. Blocking: call it on a background thread.
     * Returns null when the server cannot be reached or the file is not valid (the caller then keeps what it already shows).
     * Returns an empty list when the file is fine but has no banners.
     */
    fun fetch(): List<AdBanner>? {
        if (!AdConfig.isConfigured) return null
        return try {
            val req = Request.Builder()
                .url(AdConfig.FEED_URL)
                .header("Cache-Control", "no-cache")
                .build()
            Net.client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val text = resp.body?.string() ?: return null
                val list = parse(text)
                if (list != null) sp?.edit()?.putString(KEY_FEED, text)?.apply() // keep it for the next start
                list
            }
        } catch (e: Exception) {
            null
        }
    }

    private fun parse(text: String): List<AdBanner>? {
        val trimmed = text.trim().removePrefix("\uFEFF") // a BOM at the start is common in files saved by Windows editors
        val defaultSeconds: Int
        val arr: JSONArray
        if (trimmed.startsWith("[")) {
            arr = JSONArray(trimmed)
            defaultSeconds = AdConfig.DEFAULT_SECONDS
        } else {
            val root = JSONObject(trimmed)
            arr = root.optJSONArray("banners") ?: return null
            defaultSeconds = root.optInt("seconds", AdConfig.DEFAULT_SECONDS).coerceIn(2, 120)
        }
        val base = URI(AdConfig.FEED_URL)
        val out = ArrayList<AdBanner>()
        for (i in 0 until arr.length()) {
            if (out.size >= AdConfig.MAX_BANNERS) break
            val o = arr.optJSONObject(i) ?: continue
            if (o.optBoolean("disabled", false)) continue   // lets you pause one banner without deleting it
            val rawSrc = o.optString("src").trim()
            if (rawSrc.isEmpty()) continue
            val src = resolveHttp(base, rawSrc) ?: continue  // "ad1.jpg" = next to banners.json; a full address works too
            val link = o.optString("link").trim().takeIf { it.isNotEmpty() }?.let { resolveHttp(null, it) }
            val type = o.optString("type").lowercase()
            val isVideo = when (type) {
                "video" -> true
                "image" -> false
                else -> {
                    val path = src.substringBefore('?').lowercase()
                    VIDEO_EXT.any { path.endsWith(it) }
                }
            }
            val seconds = o.optInt("seconds", defaultSeconds).coerceIn(2, 120)
            out.add(AdBanner(src, link, isVideo, seconds))
        }
        return out
    }

    /** Full http / https address, or null. Anything else (file:, intent:, javascript: ...) is refused. */
    private fun resolveHttp(base: URI?, value: String): String? =
        try {
            val uri = if (base != null) base.resolve(value.replace(" ", "%20")) else URI(value.replace(" ", "%20"))
            val scheme = uri.scheme?.lowercase()
            if ((scheme == "http" || scheme == "https") && !uri.host.isNullOrEmpty()) uri.toString() else null
        } catch (e: Exception) {
            null
        }
}
