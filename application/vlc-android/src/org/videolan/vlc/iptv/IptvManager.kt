/*
 * IPTV support: M3U download (2s timeout with cached fallback) and playlist parsing.
 */
package org.videolan.vlc.iptv

import android.content.Context
import android.util.Log
import androidx.core.content.edit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.videolan.tools.Settings
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.regex.Pattern

private const val TAG = "VLC/IptvManager"

const val IPTV_M3U_URL = "iptv_m3u_url"
const val IPTV_AUTO_START = "iptv_auto_start"
const val IPTV_LAST_UPDATE = "iptv_last_update"

private const val CACHE_FILE_NAME = "iptv_playlist.m3u"
private const val TEMP_FILE_NAME = "iptv_playlist.tmp"
private const val DOWNLOAD_TIMEOUT_MS = 2000L
private const val MAX_M3U_SIZE = 10 * 1024 * 1024

private val URL_PATTERN = Pattern.compile("^[a-zA-Z][a-zA-Z0-9+.-]*://.+")
private val ATTR_PATTERN = Pattern.compile("([a-zA-Z0-9_-]+)=\"([^\"]*)\"")
private val EXTINF_PATTERN = Pattern.compile("^#EXTINF\\s*:\\s*-?\\d+\\s*(.*)", Pattern.CASE_INSENSITIVE)

data class IptvChannel(
        val name: String,
        val url: String,
        val group: String = "",
        val logo: String? = null
)

enum class IptvRefreshStatus { UPDATED, TIMEOUT, FAILED, NOT_CONFIGURED }

data class IptvRefreshResult(val status: IptvRefreshStatus, val channelCount: Int)

object IptvManager {

    fun getUrl(context: Context): String =
            Settings.getInstance(context).getString(IPTV_M3U_URL, "")?.trim().orEmpty()

    fun isConfigured(context: Context): Boolean = getUrl(context).isNotEmpty()

    fun autoStart(context: Context): Boolean =
            Settings.getInstance(context).getBoolean(IPTV_AUTO_START, true)

    fun cacheFile(context: Context): File = File(context.filesDir, CACHE_FILE_NAME)

    /**
     * Re-downloads the configured M3U playlist with a hard 2-second timeout.
     * On timeout or any failure the previously cached file is kept untouched.
     */
    suspend fun refresh(context: Context): IptvRefreshResult = withContext(Dispatchers.IO) {
        val url = getUrl(context)
        if (url.isEmpty()) {
            return@withContext IptvRefreshResult(IptvRefreshStatus.NOT_CONFIGURED, readChannels(context).size)
        }
        val bytes = try {
            download(url)
        } catch (_: TimeoutCancellationException) {
            Log.w(TAG, "M3U download timed out after ${DOWNLOAD_TIMEOUT_MS}ms, keeping cached file")
            return@withContext IptvRefreshResult(IptvRefreshStatus.TIMEOUT, readChannels(context).size)
        } catch (e: Exception) {
            Log.w(TAG, "M3U download failed: ${e.message}")
            return@withContext IptvRefreshResult(IptvRefreshStatus.FAILED, readChannels(context).size)
        }
        val channels = parseM3u(decodeM3u(bytes))
        if (channels.isEmpty()) {
            Log.w(TAG, "Downloaded M3U contains no playable channel, keeping cached file")
            return@withContext IptvRefreshResult(IptvRefreshStatus.FAILED, readChannels(context).size)
        }
        val tmp = File(context.filesDir, TEMP_FILE_NAME)
        try {
            tmp.writeBytes(bytes)
            val cache = cacheFile(context)
            if (cache.exists()) cache.delete()
            if (!tmp.renameTo(cache)) {
                tmp.copyTo(cache, overwrite = true)
                tmp.delete()
            }
            Settings.getInstance(context).edit { putLong(IPTV_LAST_UPDATE, System.currentTimeMillis()) }
            IptvRefreshResult(IptvRefreshStatus.UPDATED, channels.size)
        } catch (e: Exception) {
            Log.w(TAG, "Could not save M3U cache: ${e.message}")
            tmp.delete()
            IptvRefreshResult(IptvRefreshStatus.FAILED, readChannels(context).size)
        }
    }

    private suspend fun download(urlString: String): ByteArray {
        val deadline = System.currentTimeMillis() + DOWNLOAD_TIMEOUT_MS
        return withTimeout(DOWNLOAD_TIMEOUT_MS) {
            var connection: HttpURLConnection? = null
            try {
                val url = URL(urlString)
                require(url.protocol == "http" || url.protocol == "https") {
                    "Only http/https M3U URLs are supported"
                }
                connection = (url.openConnection() as HttpURLConnection).apply {
                    connectTimeout = remaining(deadline)
                    readTimeout = remaining(deadline)
                    useCaches = false
                    instanceFollowRedirects = true
                    requestMethod = "GET"
                    setRequestProperty("User-Agent", "VLC/3.7.2 (Android IPTV)")
                }
                connection.connect()
                val code = connection.responseCode
                check(code in 200..299) { "HTTP $code" }
                val output = ByteArrayOutputStream()
                connection.inputStream.use { input ->
                    val buffer = ByteArray(8192)
                    while (true) {
                        val remain = remaining(deadline)
                        if (remain <= 0) throw SocketTimeoutException("M3U download exceeded 2s")
                        connection.readTimeout = remain
                        val read = input.read(buffer)
                        if (read == -1) break
                        output.write(buffer, 0, read)
                        if (output.size() > MAX_M3U_SIZE) throw IllegalStateException("M3U file too large")
                    }
                }
                output.toByteArray()
            } finally {
                connection?.disconnect()
            }
        }
    }

    private fun remaining(deadline: Long): Int =
            (deadline - System.currentTimeMillis()).coerceAtLeast(1L).toInt()

    private fun decodeM3u(bytes: ByteArray): String {
        val data = if (bytes.size >= 3 && bytes[0] == 0xEF.toByte()
                && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte()) {
            bytes.copyOfRange(3, bytes.size)
        } else bytes
        return try {
            StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(data)).toString()
        } catch (_: CharacterCodingException) {
            try {
                Charset.forName("GB18030").decode(ByteBuffer.wrap(data)).toString()
            } catch (_: Exception) {
                String(data, Charsets.UTF_8)
            }
        }
    }

    fun parseM3u(text: String): List<IptvChannel> {
        val result = ArrayList<IptvChannel>()
        var pendingName: String? = null
        var pendingGroup: String? = null
        var pendingLogo: String? = null
        text.lineSequence().forEach { raw ->
            val line = raw.trim().trim('\uFEFF')
            if (line.isEmpty()) return@forEach
            when {
                line.startsWith("#EXTINF", ignoreCase = true) -> {
                    val extinf = EXTINF_PATTERN.matcher(line)
                    val rest = if (extinf.matches()) extinf.group(1).orEmpty() else line.substringAfter(':')
                    val attrs = HashMap<String, String>()
                    val matcher = ATTR_PATTERN.matcher(rest)
                    while (matcher.find()) {
                        val key = matcher.group(1) ?: continue
                        attrs[key.lowercase(Locale.ROOT)] = matcher.group(2).orEmpty()
                    }
                    val comma = rest.lastIndexOf(',')
                    pendingName = if (comma >= 0) rest.substring(comma + 1).trim() else attrs["tvg-name"]
                    pendingGroup = attrs["group-title"]
                    pendingLogo = attrs["tvg-logo"]
                }
                line.startsWith("#EXTGRP", ignoreCase = true) -> {
                    pendingGroup = line.substringAfter(':').trim()
                }
                line.startsWith("#") -> { /* other M3U tags */ }
                URL_PATTERN.matcher(line).matches() -> {
                    val fallbackName = line.substringAfterLast('/').substringBefore('?').ifEmpty { line }
                    val name = pendingName?.takeIf { it.isNotEmpty() } ?: fallbackName
                    result.add(IptvChannel(name, line, pendingGroup.orEmpty(), pendingLogo))
                    pendingName = null
                    pendingGroup = null
                    pendingLogo = null
                }
            }
        }
        return result
    }

    fun readChannels(context: Context): List<IptvChannel> {
        val file = cacheFile(context)
        if (!file.exists()) return emptyList()
        return try {
            parseM3u(decodeM3u(file.readBytes()))
        } catch (e: Exception) {
            Log.w(TAG, "Could not read cached M3U: ${e.message}")
            emptyList()
        }
    }

    fun getLastUpdateText(context: Context): String? {
        val ts = Settings.getInstance(context).getLong(IPTV_LAST_UPDATE, 0L)
        if (ts <= 0L) return null
        return try {
            SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(ts))
        } catch (_: Exception) {
            Date(ts).toString()
        }
    }

    fun clearCache(context: Context) {
        cacheFile(context).delete()
        File(context.filesDir, TEMP_FILE_NAME).delete()
        Settings.getInstance(context).edit { remove(IPTV_LAST_UPDATE) }
    }
}
