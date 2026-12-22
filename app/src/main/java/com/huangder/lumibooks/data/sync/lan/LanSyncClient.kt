package com.huangder.lumibooks.data.sync.lan

import android.util.Base64
import com.huangder.lumibooks.data.sync.LocalNetworkTargetClassifier
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSink
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

class LanSyncException(
    message: String,
    val statusCode: Int? = null,
    cause: Throwable? = null
) : IOException(message, cause)

/**
 * OkHttp client for talking to a peer LumiBooks LAN sync server.
 * Refuses non-local/public hosts so books are never streamed in cleartext over the internet.
 */
@Singleton
class LanSyncClient @Inject constructor() {
    private val http = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .writeTimeout(120, TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    fun buildBaseUrl(host: String, port: Int): String {
        val cleanHost = host.trim().removePrefix("http://").removePrefix("https://").substringBefore('/').trim()
        require(cleanHost.isNotBlank() && port in 1..65535) { "Invalid LAN endpoint" }
        val hostForCheck = cleanHost.removePrefix("[").removeSuffix("]")
        val resolved = if (LocalNetworkTargetClassifier.requiresLocalNetworkAccess(hostForCheck)) {
            emptyList()
        } else {
            runCatching { InetAddress.getAllByName(hostForCheck).toList() }.getOrDefault(emptyList())
        }
        require(LocalNetworkTargetClassifier.requiresLocalNetworkAccess(hostForCheck, resolved)) {
            "LAN sync only allows local network addresses"
        }
        val formattedHost = if (':' in hostForCheck && !cleanHost.startsWith("[")) "[$hostForCheck]" else cleanHost
        return "http://$formattedHost:$port"
    }

    suspend fun fetchInfo(baseUrl: String): LanPeerInfo = withContext(Dispatchers.IO) {
        val request = Request.Builder().url("$baseUrl/api/v1/info").get().build()
        execute(request).use { response ->
            ensureSuccess(response, "Fetch peer info")
            val json = JSONObject(response.body?.string().orEmpty())
            LanPeerInfo(
                protocolVersion = json.optInt("protocolVersion", 0),
                deviceName = json.optString("deviceName"),
                serverId = json.optString("serverId"),
                bookCount = json.optInt("bookCount", 0)
            )
        }
    }

    suspend fun authenticate(baseUrl: String, pin: String, deviceName: String): Pair<String, String> =
        withContext(Dispatchers.IO) {
            val payload = JSONObject()
                .put("pin", pin.trim())
                .put("deviceName", deviceName)
                .toString()
            val request = Request.Builder()
                .url("$baseUrl/api/v1/auth")
                .post(payload.toRequestBody(JSON_MEDIA_TYPE))
                .build()
            execute(request).use { response ->
                ensureSuccess(response, "PIN authentication")
                val json = JSONObject(response.body?.string().orEmpty())
                val token = json.getString("token")
                val peerName = json.optString("deviceName").ifBlank { "LumiBooks" }
                token to peerName
            }
        }

    suspend fun fetchCatalog(baseUrl: String, token: String): LanCatalog = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url("$baseUrl/api/v1/catalog")
            .header("Authorization", "Bearer $token")
            .get()
            .build()
        execute(request).use { response ->
            ensureSuccess(response, "Fetch catalog")
            LanCatalog.fromJson(response.body?.string().orEmpty())
        }
    }

    suspend fun downloadToFile(
        url: String,
        token: String,
        target: File,
        onProgress: (Long) -> Unit = {}
    ): VerifiedTransfer = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $token")
            .get()
            .build()
        execute(request).use { response ->
            ensureSuccess(response, "Download")
            val body = response.body ?: throw LanSyncException("Empty response body")
            val digest = MessageDigest.getInstance("SHA-256")
            var written = 0L
            val buffer = ByteArray(BUFFER_SIZE)
            target.parentFile?.mkdirs()
            body.byteStream().buffered(BUFFER_SIZE).use { input ->
                FileOutputStream(target).buffered(BUFFER_SIZE).use { output ->
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                        digest.update(buffer, 0, read)
                        written += read
                        onProgress(written)
                    }
                }
            }
            VerifiedTransfer(written, digest.digest().toHexString())
        }
    }

    suspend fun uploadBook(
        baseUrl: String,
        token: String,
        descriptor: LanBookDescriptor,
        contentLength: Long,
        streamProvider: () -> InputStream,
        onProgress: (Long) -> Unit = {}
    ) = withContext(Dispatchers.IO) {
        val encodedMeta = Base64.encodeToString(
            descriptor.toJson().toString().toByteArray(Charsets.UTF_8),
            Base64.NO_WRAP
        )
        val request = Request.Builder()
            .url("$baseUrl/api/v1/books/${descriptor.sha256.lowercase()}")
            .header("Authorization", "Bearer $token")
            .header("X-Lumi-Book-Meta", encodedMeta)
            .put(streamingBody(contentLength, streamProvider, onProgress))
            .build()
        execute(request).use { response ->
            ensureSuccess(response, "Upload book")
        }
    }

    suspend fun uploadCover(
        baseUrl: String,
        token: String,
        descriptor: LanBookDescriptor,
        coverFile: File,
        onProgress: (Long) -> Unit = {}
    ) = withContext(Dispatchers.IO) {
        val coverSha = requireNotNull(descriptor.coverSha256) { "Cover SHA-256 missing" }
        val request = Request.Builder()
            .url("$baseUrl/api/v1/covers/${descriptor.sha256.lowercase()}")
            .header("Authorization", "Bearer $token")
            .header("X-Lumi-Cover-Sha256", coverSha.lowercase())
            .header("X-Lumi-Cover-Ext", descriptor.coverExtension ?: "jpg")
            .header("X-Lumi-Cover-Custom", descriptor.coverIsCustom.toString())
            .header("X-Lumi-Meta-Updated-At", descriptor.metadataUpdatedAt.toString())
            .put(streamingBody(coverFile.length(), { coverFile.inputStream().buffered() }, onProgress))
            .build()
        execute(request).use { response ->
            ensureSuccess(response, "Upload cover")
        }
    }

    suspend fun uploadFolderCover(
        baseUrl: String,
        token: String,
        descriptor: LanFolderCoverDescriptor,
        coverFile: File,
        onProgress: (Long) -> Unit = {}
    ) = withContext(Dispatchers.IO) {
        val encodedId = URLEncoder.encode(descriptor.folderId, "UTF-8")
        val request = Request.Builder()
            .url("$baseUrl/api/v1/folder-covers/$encodedId")
            .header("Authorization", "Bearer $token")
            .header("X-Lumi-Cover-Sha256", descriptor.coverSha256.lowercase())
            .header("X-Lumi-Cover-Ext", descriptor.coverExtension)
            .header("X-Lumi-Meta-Updated-At", descriptor.updatedAt.toString())
            .put(streamingBody(coverFile.length(), { coverFile.inputStream().buffered() }, onProgress))
            .build()
        execute(request).use { response ->
            ensureSuccess(response, "Upload folder cover")
        }
    }

    private fun streamingBody(
        contentLength: Long,
        streamProvider: () -> InputStream,
        onProgress: (Long) -> Unit
    ): RequestBody = object : RequestBody() {
        override fun contentType(): MediaType = OCTET_STREAM
        override fun contentLength(): Long = contentLength
        override fun isOneShot(): Boolean = false
        override fun writeTo(sink: BufferedSink) {
            var sent = 0L
            val buffer = ByteArray(BUFFER_SIZE)
            streamProvider().use { input ->
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    sink.write(buffer, 0, read)
                    sent += read
                    onProgress(sent)
                }
            }
        }
    }

    @Volatile private var boundSocketFactory: javax.net.SocketFactory? = null

    fun setSocketFactory(factory: javax.net.SocketFactory?) {
        boundSocketFactory = factory
    }

    private fun activeClient(url: String): OkHttpClient {
        val factory = boundSocketFactory ?: return http
        val host = runCatching { java.net.URI(url).host }.getOrNull().orEmpty()
        if (host == "127.0.0.1" || host == "::1" || host.equals("localhost", ignoreCase = true)) {
            return http
        }
        return http.newBuilder().socketFactory(factory).build()
    }

    private fun execute(request: Request): okhttp3.Response {
        val call = activeClient(request.url.toString()).newCall(request)
        return try {
            call.execute()
        } catch (error: IOException) {
            if (call.isCanceled()) throw CancellationException("LAN sync cancelled")
            throw LanSyncException("Network error: ${error.message.orEmpty()}", cause = error)
        }
    }

    private fun ensureSuccess(response: okhttp3.Response, operation: String) {
        if (response.isSuccessful) return
        val detail = runCatching { response.body?.string().orEmpty() }.getOrDefault("")
        val parsed = runCatching { JSONObject(detail).optString("error") }.getOrDefault("")
        val suffix = parsed.ifBlank { detail.take(120) }.let { if (it.isBlank()) "" else ": $it" }
        throw LanSyncException("$operation failed (HTTP ${response.code})$suffix", statusCode = response.code)
    }

    companion object {
        private const val BUFFER_SIZE = 64 * 1024
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private val OCTET_STREAM = "application/octet-stream".toMediaType()
    }
}
