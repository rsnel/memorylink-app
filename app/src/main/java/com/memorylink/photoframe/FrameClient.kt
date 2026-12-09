package com.memorylink.photoframe

import android.net.Uri
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/** A single image reference the server hands to the frame. */
data class ImageRef(
    val id: Long,
    val url: String,
    val tags: List<String> = emptyList(),
    /** A line of text set in the web app; shown when the frame shows captions. */
    val caption: String? = null,
) {
    companion object {
        fun fromJson(o: JSONObject): ImageRef {
            val arr = o.optJSONArray("tags")
            val tags = if (arr == null) emptyList() else (0 until arr.length()).map { arr.getString(it) }
            val caption = if (o.isNull("caption")) null else o.optString("caption").trim().ifEmpty { null }
            return ImageRef(o.optLong("id"), o.getString("url"), tags, caption)
        }
    }
}

/** An APK the server has been told to push to the frame. */
data class UpdateRef(
    val id: Long,
    val url: String,
    val name: String?,
    val sha256: String?,
    val size: Long,
    val status: String,
    val error: String?,
) {
    companion object {
        fun fromJson(o: JSONObject) = UpdateRef(
            id = o.optLong("id"),
            url = o.getString("url"),
            name = if (o.isNull("name")) null else o.optString("name"),
            sha256 = if (o.isNull("sha256")) null else o.optString("sha256"),
            size = o.optLong("size", -1L),
            status = if (o.isNull("status")) "pending" else o.optString("status", "pending"),
            error = if (o.isNull("error")) null else o.optString("error"),
        )
    }
}

/** A nearby Bluetooth device reported to the server. */
data class BluetoothSeen(val address: String, val name: String?, val rssi: Int)

/**
 * Sleep settings from the server: the last Sleep/Wake command (with its age,
 * so the server's clock doesn't matter) and the nightly schedule.
 */
data class SleepInfo(
    val command: String?,
    val commandId: Long,
    val commandAgeSeconds: Long?,
    val sleepAt: String?,
    val wakeAt: String?,
) {
    /** Must match the server's sleep_token(), for the long poll. */
    fun token(): String = "$commandId|${sleepAt ?: ""}|${wakeAt ?: ""}"

    companion object {
        val NONE = SleepInfo(null, 0, null, null, null)

        fun fromJson(o: JSONObject?): SleepInfo {
            if (o == null) return NONE
            val schedule = o.optJSONObject("schedule")
            return SleepInfo(
                command = o.optString("command", "").takeIf { it == "sleep" || it == "wake" },
                commandId = o.optLong("command_id", 0),
                commandAgeSeconds = if (o.isNull("command_age_seconds")) null
                    else o.optLong("command_age_seconds"),
                sleepAt = schedule?.optString("sleep_at")?.takeIf { it.isNotEmpty() },
                wakeAt = schedule?.optString("wake_at")?.takeIf { it.isNotEmpty() },
            )
        }
    }
}

/** Orientation lock values sent by the server. */
val ORIENTATIONS = listOf("auto", "portrait", "landscape")

/** How photos that don't have the screen's shape are shown. */
val DISPLAY_MODES = listOf("fill", "fit", "blur", "pan")

/** "#rrggbb" from the server as an opaque colour; black if missing or wrong. */
fun parseBorderColor(text: String): Int {
    val hex = text.trim().removePrefix("#")
    if (hex.length != 6) return 0xFF000000.toInt()
    val rgb = hex.toLongOrNull(16) ?: return 0xFF000000.toInt()
    return (0xFF000000 or rgb).toInt()
}

/** Parsed response of GET /api/frame/current. */
data class FrameState(
    val mode: String,
    val version: Long,
    val intervalSeconds: Int,
    val random: Boolean,
    val showClock: Boolean,
    val showCaptions: Boolean,
    val blurBackground: Boolean,
    /** fill, fit, blur or pan; see DisplayMode. */
    val displayMode: String,
    /** Colour around a whole photo in "fit" mode (ARGB). */
    val borderColor: Int,
    /** auto, portrait or landscape. */
    val orientation: String,
    val sleep: SleepInfo,
    val restartId: Long,
    val transitions: List<String>,
    val single: ImageRef?,
    val images: List<ImageRef>,
    /** Every image in gallery order; null when the server is too old to send it. */
    val library: List<ImageRef>?,
    val update: UpdateRef?,
) {
    companion object {
        fun fromJson(o: JSONObject): FrameState {
            val single = if (!o.isNull("image")) ImageRef.fromJson(o.getJSONObject("image")) else null
            val update = if (o.isNull("update")) null else UpdateRef.fromJson(o.getJSONObject("update"))
            val transitionsArr = o.optJSONArray("transitions")
            val transitions = if (transitionsArr == null) {
                emptyList()
            } else {
                (0 until transitionsArr.length()).map { transitionsArr.getString(it) }
            }
            val arr = o.getJSONArray("images")
            val images = (0 until arr.length()).map { ImageRef.fromJson(arr.getJSONObject(it)) }
            val libraryArr = o.optJSONArray("library")
            val library = libraryArr?.let { list ->
                (0 until list.length()).map { ImageRef.fromJson(list.getJSONObject(it)) }
            }
            return FrameState(
                mode = o.optString("mode", "slideshow"),
                version = o.optLong("version", 0),
                intervalSeconds = o.optInt("interval_seconds", 30),
                random = o.optBoolean("random", false),
                showClock = o.optBoolean("show_clock", false),
                showCaptions = o.optBoolean("show_captions", false),
                blurBackground = o.optBoolean("blur_background", false),
                sleep = SleepInfo.fromJson(o.optJSONObject("sleep")),
                orientation = o.optString("orientation", "auto").let { mode ->
                    if (mode in ORIENTATIONS) mode else "auto"
                },
                displayMode = o.optString("display_mode", "").let { mode ->
                    if (mode in DISPLAY_MODES) mode
                    else if (o.optBoolean("blur_background", false)) "blur" else "fit"
                },
                borderColor = parseBorderColor(o.optString("border_color", "")),
                restartId = o.optLong("restart_id", 0),
                transitions = transitions,
                single = single,
                images = images,
                library = library,
                update = update,
            )
        }
    }
}

/** Minimal HTTP client for the MemoryLink server. No external dependencies. */
class FrameClient(baseUrl: String, private val frameId: String) {

    // Credentials may be embedded in the configured URL; strip them from the
    // request URL and send them as a normal HTTP Basic Authorization header.
    private val base: String
    private val authHeader: String?

    init {
        val parsed = Uri.parse(baseUrl.trimEnd('/'))
        authHeader = parsed.userInfo?.let { info ->
            val userPass = if (info.contains(':')) info else "$info:"
            "Basic " + Base64.encodeToString(
                userPass.toByteArray(Charsets.UTF_8),
                Base64.NO_WRAP,
            )
        }
        // Rebuild the base URL without the user info part.
        val hostAndPort = parsed.encodedAuthority.orEmpty().substringAfterLast('@')
        val clean = Uri.Builder()
            .scheme(parsed.scheme)
            .encodedAuthority(hostAndPort)
        parsed.encodedPath?.let { clean.encodedPath(it) }
        parsed.encodedQuery?.let { clean.encodedQuery(it) }
        base = clean.build().toString().trimEnd('/')
    }

    /** Append the frame identity to a frame-specific API path. */
    private fun framePath(path: String): String {
        val sep = if (path.contains('?')) '&' else '?'
        val id = java.net.URLEncoder.encode(frameId, "UTF-8")
        return "$path${sep}frame_id=$id"
    }

    fun fetchState(): FrameState {
        val conn = open(framePath("/api/frame/current"))
        return try {
            check(conn)
            val body = conn.inputStream.readBytes().toString(Charsets.UTF_8)
            FrameState.fromJson(JSONObject(body))
        } finally {
            conn.disconnect()
        }
    }

    /**
     * Stream the file straight to [dest], avoiding a full copy in memory.
     * The file only appears once the download completed.
     */
    fun downloadFile(path: String, dest: File) {
        val conn = open(path)
        try {
            check(conn)
            dest.parentFile?.mkdirs()
            val tmp = File(dest.path + ".part")
            var stored = false
            try {
                conn.inputStream.use { input ->
                    tmp.outputStream().use { output -> input.copyTo(output) }
                }
                dest.delete()
                if (!tmp.renameTo(dest)) {
                    throw java.io.IOException("could not store file")
                }
                stored = true
            } finally {
                if (!stored) tmp.delete()
            }
        } finally {
            conn.disconnect()
        }
    }

    /** Best-effort notification of the image the frame is actually showing. */
    fun reportShown(imageId: Long) {
        val conn = open(framePath("/api/frame/shown"))
        try {
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json")
            conn.outputStream.use { out ->
                out.write("{\"image_id\":$imageId}".toByteArray(Charsets.UTF_8))
            }
            check(conn)
            conn.inputStream.use { it.readBytes() }
        } finally {
            conn.disconnect()
        }
    }

    /** Tell the server this frame is still alive; called on every poll. */
    fun reportHeartbeat(
        versionCode: Long,
        versionName: String,
        screenWidth: Int,
        screenHeight: Int,
        asleep: Boolean,
    ) {
        val enc = { v: String -> java.net.URLEncoder.encode(v, "UTF-8") }
        // What kind of frame this is: the Android app, on an LCD (full
        // colour; e-ink frames would also send their colours).
        val model = listOf(android.os.Build.MANUFACTURER, android.os.Build.MODEL)
            .filter { !it.isNullOrBlank() }.joinToString(" ")
        val conn = open(
            framePath(
                "/api/frame/heartbeat?version_code=$versionCode&version_name=${enc(versionName)}" +
                    "&screen_width=$screenWidth&screen_height=$screenHeight&asleep=$asleep" +
                    "&platform=android&display_type=lcd" +
                    "&device_model=${enc(model)}" +
                    "&os_version=${enc("Android " + android.os.Build.VERSION.RELEASE)}"
            )
        )
        try {
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.setFixedLengthStreamingMode(0)
            conn.outputStream.use { /* empty body */ }
            check(conn)
            conn.inputStream.use { it.readBytes() }
        } finally {
            conn.disconnect()
        }
    }

    /** Current update metadata, or null when nothing is queued. */
    fun fetchUpdate(): UpdateRef? {
        val conn = open(framePath("/api/update"))
        return try {
            check(conn)
            val body = conn.inputStream.readBytes().toString(Charsets.UTF_8)
            val o = JSONObject(body)
            if (o.isNull("update")) null else UpdateRef.fromJson(o.getJSONObject("update"))
        } finally {
            conn.disconnect()
        }
    }

    /** Report the install state ("installing", "installed" or "failed"). */
    fun reportUpdateResult(updateId: Long, status: String, message: String?) {
        val payload = JSONObject()
            .put("update_id", updateId)
            .put("status", status)
        if (!message.isNullOrBlank()) payload.put("message", message.take(500))
        val conn = open(framePath("/api/frame/update-result"))
        try {
            conn.connectTimeout = 4000
            conn.readTimeout = 8000
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json")
            conn.outputStream.use { it.write(payload.toString().toByteArray(Charsets.UTF_8)) }
            check(conn)
            conn.inputStream.use { it.readBytes() }
        } finally {
            conn.disconnect()
        }
    }

    /**
     * Block until the server state changes (or the long-poll timeout expires).
     * A 204 response means nothing changed; the caller simply reconnects.
     */
    fun waitForChange(
        version: Long,
        updateId: Long,
        updateStatus: String,
        showClock: Boolean,
        blurBackground: Boolean,
        displayMode: String,
        orientation: String,
        sleepToken: String,
        restartId: Long,
        timeoutSeconds: Int,
    ): FrameState? {
        val conn = open(
            framePath(
                "/api/frame/wait?version=$version&update_id=$updateId" +
                    "&update_status=$updateStatus&show_clock=$showClock" +
                    "&blur_background=$blurBackground&display_mode=$displayMode" +
                    "&orientation=$orientation" +
                    "&sleep=" + java.net.URLEncoder.encode(sleepToken, "UTF-8") +
                    "&restart_id=$restartId" +
                    "&timeout=$timeoutSeconds"
            )
        )
        conn.readTimeout = (timeoutSeconds + 10) * 1000
        return try {
            val code = conn.responseCode
            if (code !in 200..299) throw java.io.IOException("HTTP $code")
            if (code == 204) {
                null
            } else {
                val body = conn.inputStream.readBytes().toString(Charsets.UTF_8)
                FrameState.fromJson(JSONObject(body))
            }
        } finally {
            conn.disconnect()
        }
    }

    /** Report nearby Bluetooth devices seen during a scan. */
    fun reportBluetooth(devices: List<BluetoothSeen>) {
        if (devices.isEmpty()) return
        val array = JSONArray()
        for (device in devices) {
            val item = JSONObject()
                .put("address", device.address)
                .put("rssi", device.rssi)
            if (device.name != null) item.put("name", device.name)
            array.put(item)
        }
        val payload = JSONObject().put("devices", array)
        val conn = open(framePath("/api/bluetooth"))
        try {
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json")
            conn.outputStream.use {
                it.write(payload.toString().toByteArray(Charsets.UTF_8))
            }
            check(conn)
            conn.inputStream.use { it.readBytes() }
        } finally {
            conn.disconnect()
        }
    }

    private fun open(path: String): HttpURLConnection {
        val url = URL(base + path)
        val conn = url.openConnection() as HttpURLConnection
        conn.connectTimeout = 8000
        conn.readTimeout = 20000
        conn.requestMethod = "GET"
        authHeader?.let { conn.setRequestProperty("Authorization", it) }
        return conn
    }

    private fun check(conn: HttpURLConnection) {
        val code = conn.responseCode
        if (code !in 200..299) throw java.io.IOException("HTTP $code")
    }
}
