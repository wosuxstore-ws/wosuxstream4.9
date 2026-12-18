package com.freetv.app

import okhttp3.Request
import org.json.JSONObject
import java.io.File

/**
 * Which channels the app hides and which ones it shows first. You set both in the admin page (admin.php, tab "Channels").
 * The page saves channels.json in the SAME folder as banners.json, so the app needs no second address.
 *
 *   {"hidden": ["<stream url>", ...], "priority": ["<stream url of number 1>", "<number 2>", ...]}
 *
 *  - hidden: the channel is removed from Home, Browse, search and Continue watching.
 *  - priority: these channels come first, in this order. Home gets a "Featured" row with them at the very top, the hero is the
 *    first of them that has a logo, and inside every row they are listed before the other channels.
 *
 * The last answer of the server is saved on the phone, so the very first screen after opening the app already uses it
 * (also offline). Until channels.json exists (or while it is empty) the app looks and behaves exactly as before.
 * Thread-safe: the two fields are replaced as a whole (volatile), never changed in place.
 */
object ChannelControl {

    const val NO_RANK = Int.MAX_VALUE

    /** channels.json next to banners.json (derived from [AdConfig.FEED_URL]). */
    val CONTROL_URL: String
        get() = AdConfig.FEED_URL.substringBeforeLast('/') + "/channels.json"

    private const val SAVED_NAME = "channel_control.json"

    @Volatile private var hidden: Set<String> = emptySet()
    @Volatile private var rank: Map<String, Int> = emptyMap()   // stream url -> 0 for number 1, 1 for number 2, ...
    @Volatile private var loadedSaved = false

    fun isHidden(url: String): Boolean = hidden.contains(url)

    /** 0 = priority number 1, 1 = number 2 ... [NO_RANK] = no priority. */
    fun rankOf(url: String): Int = rank[url] ?: NO_RANK

    fun isPriority(url: String): Boolean = rank.containsKey(url)

    /** Reads the copy saved by the last [refresh]. Once per app start; blocking file read: call it on a background thread. */
    fun loadSaved(dir: File) {
        if (loadedSaved) return
        try {
            val f = File(dir, SAVED_NAME)
            if (f.exists()) parse(f.readText())?.let { apply(it) }
        } catch (e: Exception) {
            // an unreadable saved copy is the same as none
        }
        loadedSaved = true
    }

    /**
     * Downloads channels.json. Blocking: call it on a background thread.
     * Returns true when what the app hides / puts first CHANGED (the caller then rebuilds its channel list).
     * A server that cannot be reached, or a file that is not valid, changes nothing (the saved copy stays in use).
     * "No file" (404) means the settings were cleared: everything shows again in the normal order.
     */
    fun refresh(dir: File): Boolean {
        if (!AdConfig.isConfigured) return false
        return try {
            val req = Request.Builder()
                .url(CONTROL_URL + "?t=" + System.currentTimeMillis()) // the time makes sure no server / proxy hands out an old copy
                .header("Cache-Control", "no-cache")
                .build()
            Net.client.newCall(req).execute().use { resp ->
                if (resp.code == 404) {
                    File(dir, SAVED_NAME).delete()
                    return replace(Parsed(emptySet(), emptyMap()))
                }
                if (!resp.isSuccessful) return false
                val text = resp.body?.string() ?: return false
                val parsed = parse(text) ?: return false
                File(dir, SAVED_NAME).writeText(text)
                replace(parsed)
            }
        } catch (e: Exception) {
            false
        }
    }

    /** Hidden channels removed, priority channels first (in their number order), all others in their old order. */
    fun apply(list: List<Channel>): List<Channel> {
        val hide = hidden
        val rk = rank
        if (hide.isEmpty() && rk.isEmpty()) return list
        val visible = if (hide.isEmpty()) list else list.filter { !hide.contains(it.url) }
        if (rk.isEmpty()) return visible
        val first = ArrayList<Channel>()
        val rest = ArrayList<Channel>(visible.size)
        for (c in visible) if (rk.containsKey(c.url)) first.add(c) else rest.add(c)
        if (first.isEmpty()) return visible
        first.sortBy { rk[it.url] ?: NO_RANK }
        first.addAll(rest)
        return first
    }

    private class Parsed(val hidden: Set<String>, val rank: Map<String, Int>)

    private fun parse(text: String): Parsed? {
        return try {
            val root = JSONObject(text.trim().removePrefix("\uFEFF"))
            val hide = HashSet<String>()
            root.optJSONArray("hidden")?.let { a ->
                for (i in 0 until a.length()) {
                    val u = a.optString(i, "").trim()
                    if (u.isNotEmpty()) hide.add(u)
                }
            }
            val rk = LinkedHashMap<String, Int>()
            root.optJSONArray("priority")?.let { a ->
                for (i in 0 until a.length()) {
                    val u = a.optString(i, "").trim()
                    if (u.isNotEmpty() && !hide.contains(u) && !rk.containsKey(u)) rk[u] = rk.size
                }
            }
            Parsed(hide, rk)
        } catch (e: Exception) {
            null
        }
    }

    private fun apply(p: Parsed) {
        hidden = p.hidden
        rank = p.rank
    }

    private fun replace(p: Parsed): Boolean {
        val changed = p.hidden != hidden || p.rank != rank
        if (changed) apply(p)
        return changed
    }
}
