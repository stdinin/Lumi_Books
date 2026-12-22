package com.huangder.lumibooks.data.sync.lan

import android.util.Base64
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.URLDecoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Semaphore

/**
 * Lightweight zero-dependency HTTP/1.1 streaming server for LAN book & cover synchronization.
 *
 * Security model:
 * - Only `GET /api/v1/info` is unauthenticated (exposes device name, protocol version, book count only).
 * - `POST /api/v1/auth` verifies a 6-digit session PIN in constant time with brute-force lockout,
 *   returning a 256-bit random Bearer token.
 * - All catalog, book, and cover endpoints require the Bearer token and validate every path parameter.
 */
class LanSyncHttpServer(
    private val catalogBuilder: LanLocalCatalogBuilder,
    val serverId: String,
    val pin: String = generatePin(),
    private val bindAddress: InetAddress? = null,
    private val requestedPort: Int = 0,
    private val onPeerConnected: (String) -> Unit = {},
    private val onTransferStatus: (String) -> Unit = {},
    private val onLibraryMutated: () -> Unit = {}
) {
    private var serverSocket: ServerSocket? = null
    private var scope: CoroutineScope? = null
    private var acceptJob: Job? = null
    private val activeTokens = ConcurrentHashMap.newKeySet<String>()
    private val connectionPermits = Semaphore(MAX_CONCURRENT_CONNECTIONS)
    private val random = SecureRandom()

    private val authLock = Any()
    private var failedPinAttempts = 0
    private var authLockoutUntilMs = 0L

    val port: Int get() = serverSocket?.localPort ?: 0
    val isRunning: Boolean get() = serverSocket?.isClosed == false

    fun start(): Int {
        check(serverSocket == null) { "LAN sync server is already running" }
        val socket = if (bindAddress != null) {
            ServerSocket(requestedPort, 16, bindAddress)
        } else {
            ServerSocket(requestedPort, 16)
        }
        serverSocket = socket
        val serverScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        scope = serverScope
        acceptJob = serverScope.launch {
            while (!socket.isClosed) {
                val client = try {
                    socket.accept()
                } catch (_: SocketException) {
                    break
                } catch (error: Exception) {
                    if (error is CancellationException) throw error
                    Log.w(TAG, "Accept error: ${error.message}")
                    continue
                }
                if (!connectionPermits.tryAcquire()) {
                    runCatching { client.close() }
                    continue
                }
                serverScope.launch {
                    try {
                        handleClient(client)
                    } finally {
                        runCatching { client.close() }
                        connectionPermits.release()
                    }
                }
            }
        }
        return socket.localPort
    }

    fun stop() {
        val socket = serverSocket
        serverSocket = null
        runCatching { socket?.close() }
        acceptJob?.cancel()
        acceptJob = null
        scope?.cancel()
        scope = null
        activeTokens.clear()
    }

    private suspend fun handleClient(socket: Socket) {
        socket.soTimeout = SOCKET_TIMEOUT_MS
        val input = BufferedInputStream(socket.getInputStream(), BUFFER_SIZE)
        val output = BufferedOutputStream(socket.getOutputStream(), BUFFER_SIZE)
        try {
            val request = readHttpRequestHead(input) ?: return
            routeRequest(request, input, output)
            output.flush()
        } catch (error: CancellationException) {
            throw error
        } catch (error: HttpBadRequest) {
            runCatching {
                writeJson(output, error.status, error.reason, JSONObject().put("error", error.message))
                output.flush()
            }
        } catch (error: Exception) {
            Log.w(TAG, "Client request error: ${error.message}")
            runCatching {
                writeJson(output, 500, "Internal Server Error", JSONObject().put("error", error.message ?: "Server error"))
                output.flush()
            }
        }
    }

    private suspend fun routeRequest(
        request: HttpRequestHead,
        input: InputStream,
        output: OutputStream
    ) {
        val path = request.path
        if (request.method == "GET" && path == "/api/v1/info") {
            val library = catalogBuilder.buildLibrary()
            writeJson(
                output, 200, "OK",
                JSONObject()
                    .put("protocolVersion", LanCatalog.PROTOCOL_VERSION)
                    .put("deviceName", library.catalog.deviceName)
                    .put("serverId", serverId)
                    .put("bookCount", library.catalog.books.size)
            )
            return
        }

        if (request.method == "POST" && path == "/api/v1/auth") {
            handleAuth(request, input, output)
            return
        }

        if (!isAuthorized(request.headers["authorization"])) {
            writeJson(output, 401, "Unauthorized", JSONObject().put("error", "Authentication required"))
            return
        }

        when {
            request.method == "GET" && path == "/api/v1/catalog" -> {
                val library = catalogBuilder.buildLibrary()
                writeBytes(output, 200, "OK", "application/json; charset=utf-8", library.catalog.toJson().toByteArray(Charsets.UTF_8))
            }

            request.method == "GET" && path.startsWith("/api/v1/books/") -> {
                val sha = path.removePrefix("/api/v1/books/").lowercase(Locale.ROOT)
                if (!LanBookDescriptor.isValidSha256(sha)) {
                    throw HttpBadRequest(400, "Bad Request", "Invalid book hash")
                }
                val entry = catalogBuilder.buildLibrary().booksBySha256[sha]
                    ?: throw HttpBadRequest(404, "Not Found", "Book not found")
                val streamInfo = catalogBuilder.openBookTransferStream(entry.book)
                    ?: throw HttpBadRequest(404, "Not Found", "Book file unavailable")
                onTransferStatus("发送《${entry.book.title}》")
                streamResponse(output, streamInfo.first, "application/octet-stream", streamInfo.second)
            }

            request.method == "GET" && path.startsWith("/api/v1/covers/") -> {
                val sha = path.removePrefix("/api/v1/covers/").lowercase(Locale.ROOT)
                if (!LanBookDescriptor.isValidSha256(sha)) {
                    throw HttpBadRequest(400, "Bad Request", "Invalid book hash")
                }
                val entry = catalogBuilder.buildLibrary().booksBySha256[sha]
                    ?: throw HttpBadRequest(404, "Not Found", "Book not found")
                val coverFile = catalogBuilder.openCoverFile(entry.book)
                    ?: throw HttpBadRequest(404, "Not Found", "Cover not found")
                onTransferStatus("发送封面《${entry.book.title}》")
                streamResponse(output, coverFile.length(), "application/octet-stream") { coverFile.inputStream().buffered() }
            }

            request.method == "PUT" && path.startsWith("/api/v1/books/") -> {
                val sha = path.removePrefix("/api/v1/books/").lowercase(Locale.ROOT)
                if (!LanBookDescriptor.isValidSha256(sha)) {
                    throw HttpBadRequest(400, "Bad Request", "Invalid book hash")
                }
                val contentLength = request.contentLength
                if (contentLength <= 0L || contentLength > MAX_BOOK_UPLOAD_BYTES) {
                    throw HttpBadRequest(400, "Bad Request", "Invalid Content-Length")
                }
                val encodedMeta = request.headers["x-lumi-book-meta"]
                    ?: throw HttpBadRequest(400, "Bad Request", "Missing book metadata header")
                val metaJson = runCatching {
                    String(Base64.decode(encodedMeta, Base64.NO_WRAP), Charsets.UTF_8)
                }.getOrElse {
                    throw HttpBadRequest(400, "Bad Request", "Invalid book metadata encoding")
                }
                val descriptor = runCatching { LanBookDescriptor.fromJson(JSONObject(metaJson)) }
                    .getOrElse { throw HttpBadRequest(400, "Bad Request", "Invalid book metadata JSON") }
                if (!descriptor.sha256.equals(sha, ignoreCase = true)) {
                    throw HttpBadRequest(400, "Bad Request", "Path hash does not match metadata")
                }
                onTransferStatus("接收《${descriptor.title.ifBlank { descriptor.fileName }}》")
                try {
                    catalogBuilder.installReceivedBook(descriptor) { targetFile ->
                        readBoundedToFile(input, targetFile, contentLength)
                    }
                    onLibraryMutated()
                    writeJson(output, 200, "OK", JSONObject().put("status", "ok"))
                } catch (error: IllegalArgumentException) {
                    throw HttpBadRequest(422, "Unprocessable Entity", error.message ?: "Verification failed")
                }
            }

            request.method == "PUT" && path.startsWith("/api/v1/covers/") -> {
                val sha = path.removePrefix("/api/v1/covers/").lowercase(Locale.ROOT)
                if (!LanBookDescriptor.isValidSha256(sha)) {
                    throw HttpBadRequest(400, "Bad Request", "Invalid book hash")
                }
                val contentLength = request.contentLength
                if (contentLength <= 0L || contentLength > MAX_COVER_UPLOAD_BYTES) {
                    throw HttpBadRequest(400, "Bad Request", "Invalid cover Content-Length")
                }
                val coverSha = request.headers["x-lumi-cover-sha256"]?.lowercase(Locale.ROOT)
                if (!LanBookDescriptor.isValidSha256(coverSha)) {
                    throw HttpBadRequest(400, "Bad Request", "Invalid cover hash header")
                }
                val ext = request.headers["x-lumi-cover-ext"]
                val isCustom = request.headers["x-lumi-cover-custom"] == "true"
                val metaUpdatedAt = request.headers["x-lumi-meta-updated-at"]?.toLongOrNull() ?: System.currentTimeMillis()
                try {
                    val applied = catalogBuilder.installReceivedCover(
                        bookSha256 = sha,
                        expectedCoverSha256 = coverSha!!,
                        expectedSize = contentLength,
                        extension = ext,
                        isCustom = isCustom,
                        metadataUpdatedAt = metaUpdatedAt
                    ) { targetFile ->
                        readBoundedToFile(input, targetFile, contentLength)
                    }
                    if (!applied) throw HttpBadRequest(404, "Not Found", "Target book not found")
                    onLibraryMutated()
                    writeJson(output, 200, "OK", JSONObject().put("status", "ok"))
                } catch (error: IllegalArgumentException) {
                    throw HttpBadRequest(422, "Unprocessable Entity", error.message ?: "Cover verification failed")
                }
            }

            request.method == "GET" && path.startsWith("/api/v1/folder-covers/") -> {
                val folderId = decodeSafeSegment(path.removePrefix("/api/v1/folder-covers/"))
                val coverFile = catalogBuilder.openFolderCoverFile(folderId)
                    ?: throw HttpBadRequest(404, "Not Found", "Folder cover not found")
                streamResponse(output, coverFile.length(), "application/octet-stream") { coverFile.inputStream().buffered() }
            }

            request.method == "PUT" && path.startsWith("/api/v1/folder-covers/") -> {
                val folderId = decodeSafeSegment(path.removePrefix("/api/v1/folder-covers/"))
                val contentLength = request.contentLength
                if (contentLength <= 0L || contentLength > MAX_COVER_UPLOAD_BYTES) {
                    throw HttpBadRequest(400, "Bad Request", "Invalid folder cover Content-Length")
                }
                val coverSha = request.headers["x-lumi-cover-sha256"]?.lowercase(Locale.ROOT)
                if (!LanBookDescriptor.isValidSha256(coverSha)) {
                    throw HttpBadRequest(400, "Bad Request", "Invalid cover hash header")
                }
                val ext = request.headers["x-lumi-cover-ext"]
                val updatedAt = request.headers["x-lumi-meta-updated-at"]?.toLongOrNull() ?: System.currentTimeMillis()
                try {
                    val applied = catalogBuilder.installReceivedFolderCover(
                        folderId = folderId,
                        expectedCoverSha256 = coverSha!!,
                        expectedSize = contentLength,
                        extension = ext,
                        updatedAt = updatedAt
                    ) { targetFile ->
                        readBoundedToFile(input, targetFile, contentLength)
                    }
                    if (!applied) throw HttpBadRequest(404, "Not Found", "Target folder not found")
                    onLibraryMutated()
                    writeJson(output, 200, "OK", JSONObject().put("status", "ok"))
                } catch (error: IllegalArgumentException) {
                    throw HttpBadRequest(422, "Unprocessable Entity", error.message ?: "Folder cover verification failed")
                }
            }

            else -> writeJson(output, 404, "Not Found", JSONObject().put("error", "Unknown endpoint"))
        }
    }

    private fun handleAuth(request: HttpRequestHead, input: InputStream, output: OutputStream) {
        val now = System.currentTimeMillis()
        synchronized(authLock) {
            if (now < authLockoutUntilMs) {
                writeJson(output, 429, "Too Many Requests", JSONObject().put("error", "Too many PIN attempts"))
                return
            }
        }
        val length = request.contentLength
        if (length <= 0L || length > 4096L) {
            throw HttpBadRequest(400, "Bad Request", "Invalid auth payload")
        }
        val bodyBytes = readExactBytes(input, length.toInt())
        val json = runCatching { JSONObject(String(bodyBytes, Charsets.UTF_8)) }
            .getOrElse { throw HttpBadRequest(400, "Bad Request", "Malformed JSON") }
        val suppliedPin = json.optString("pin").trim()
        val peerName = json.optString("deviceName").trim().ifBlank { "LumiBooks" }

        val pinMatches = MessageDigest.isEqual(
            suppliedPin.toByteArray(Charsets.UTF_8),
            pin.toByteArray(Charsets.UTF_8)
        )
        if (!pinMatches) {
            synchronized(authLock) {
                failedPinAttempts++
                if (failedPinAttempts >= MAX_PIN_ATTEMPTS) {
                    authLockoutUntilMs = System.currentTimeMillis() + PIN_LOCKOUT_MS
                    failedPinAttempts = 0
                }
            }
            writeJson(output, 403, "Forbidden", JSONObject().put("error", "Invalid PIN"))
            return
        }

        synchronized(authLock) {
            failedPinAttempts = 0
            authLockoutUntilMs = 0L
        }
        val tokenBytes = ByteArray(32).also { random.nextBytes(it) }
        val token = tokenBytes.toHexString()
        activeTokens.add(token)
        onPeerConnected(peerName)
        writeJson(
            output, 200, "OK",
            JSONObject()
                .put("token", token)
                .put("deviceName", catalogBuilder.deviceDisplayName())
        )
    }

    private fun isAuthorized(authHeader: String?): Boolean {
        val header = authHeader?.trim() ?: return false
        if (!header.startsWith("Bearer ", ignoreCase = true)) return false
        val supplied = header.substring(7).trim().toByteArray(Charsets.UTF_8)
        if (supplied.isEmpty()) return false
        return activeTokens.any { token ->
            MessageDigest.isEqual(supplied, token.toByteArray(Charsets.UTF_8))
        }
    }

    private fun decodeSafeSegment(raw: String): String {
        val decoded = runCatching { URLDecoder.decode(raw, "UTF-8") }
            .getOrElse { throw HttpBadRequest(400, "Bad Request", "Invalid path segment") }
        if (decoded.isBlank() || '/' in decoded || '\\' in decoded || ".." in decoded) {
            throw HttpBadRequest(400, "Bad Request", "Invalid identifier")
        }
        return decoded
    }

    private fun readHttpRequestHead(input: InputStream): HttpRequestHead? {
        val headerBytes = ByteArrayOutputStream()
        var matched = 0
        while (headerBytes.size() < MAX_HEADER_BYTES) {
            val b = input.read()
            if (b == -1) {
                if (headerBytes.size() == 0) return null
                throw HttpBadRequest(400, "Bad Request", "Unexpected EOF in headers")
            }
            headerBytes.write(b)
            matched = when {
                matched == 0 && b == '\r'.code -> 1
                matched == 1 && b == '\n'.code -> 2
                matched == 2 && b == '\r'.code -> 3
                matched == 3 && b == '\n'.code -> 4
                b == '\r'.code -> 1
                else -> 0
            }
            if (matched == 4) break
        }
        if (matched != 4) throw HttpBadRequest(431, "Request Header Fields Too Large", "Headers too large")

        val raw = headerBytes.toString("ISO-8859-1")
        val lines = raw.split("\r\n").filter { it.isNotEmpty() }
        if (lines.isEmpty()) throw HttpBadRequest(400, "Bad Request", "Empty request line")
        val parts = lines[0].split(' ')
        if (parts.size < 2) throw HttpBadRequest(400, "Bad Request", "Malformed request line")
        val method = parts[0].uppercase(Locale.ROOT)
        val rawPath = parts[1].substringBefore('?')
        val headers = linkedMapOf<String, String>()
        for (i in 1 until lines.size) {
            val colon = lines[i].indexOf(':')
            if (colon <= 0) continue
            val key = lines[i].substring(0, colon).trim().lowercase(Locale.ROOT)
            val value = lines[i].substring(colon + 1).trim()
            headers[key] = value
        }
        val contentLength = headers["content-length"]?.toLongOrNull() ?: 0L
        return HttpRequestHead(method, rawPath, headers, contentLength)
    }

    private fun readExactBytes(input: InputStream, length: Int): ByteArray {
        val result = ByteArray(length)
        var offset = 0
        while (offset < length) {
            val read = input.read(result, offset, length - offset)
            if (read < 0) throw EOFException("Unexpected end of request body")
            offset += read
        }
        return result
    }

    private fun readBoundedToFile(input: InputStream, target: File, contentLength: Long): VerifiedTransfer {
        val digest = MessageDigest.getInstance("SHA-256")
        var remaining = contentLength
        var written = 0L
        val buffer = ByteArray(BUFFER_SIZE)
        FileOutputStream(target).buffered(BUFFER_SIZE).use { out ->
            while (remaining > 0L) {
                val toRead = minOf(buffer.size.toLong(), remaining).toInt()
                val read = input.read(buffer, 0, toRead)
                if (read < 0) throw EOFException("Truncated upload stream")
                out.write(buffer, 0, read)
                digest.update(buffer, 0, read)
                remaining -= read
                written += read
            }
        }
        return VerifiedTransfer(written, digest.digest().toHexString())
    }

    private fun writeJson(output: OutputStream, status: Int, reason: String, body: JSONObject) {
        writeBytes(output, status, reason, "application/json; charset=utf-8", body.toString().toByteArray(Charsets.UTF_8))
    }

    private fun writeBytes(output: OutputStream, status: Int, reason: String, contentType: String, body: ByteArray) {
        val header = buildString {
            append("HTTP/1.1 ").append(status).append(' ').append(reason).append("\r\n")
            append("Content-Type: ").append(contentType).append("\r\n")
            append("Content-Length: ").append(body.size).append("\r\n")
            append("Connection: close\r\n\r\n")
        }
        output.write(header.toByteArray(Charsets.ISO_8859_1))
        output.write(body)
    }

    private fun streamResponse(
        output: OutputStream,
        contentLength: Long,
        contentType: String,
        streamProvider: () -> InputStream
    ) {
        val header = buildString {
            append("HTTP/1.1 200 OK\r\n")
            append("Content-Type: ").append(contentType).append("\r\n")
            append("Content-Length: ").append(contentLength).append("\r\n")
            append("Connection: close\r\n\r\n")
        }
        output.write(header.toByteArray(Charsets.ISO_8859_1))
        val buffer = ByteArray(BUFFER_SIZE)
        streamProvider().use { input ->
            var remaining = contentLength
            while (remaining > 0L) {
                val toRead = minOf(buffer.size.toLong(), remaining).toInt()
                val read = input.read(buffer, 0, toRead)
                if (read < 0) break
                output.write(buffer, 0, read)
                remaining -= read
            }
        }
    }

    private data class HttpRequestHead(
        val method: String,
        val path: String,
        val headers: Map<String, String>,
        val contentLength: Long
    )

    private class HttpBadRequest(val status: Int, val reason: String, message: String) : Exception(message)

    companion object {
        private const val TAG = "LanSyncServer"
        private const val BUFFER_SIZE = 64 * 1024
        private const val MAX_HEADER_BYTES = 16 * 1024
        private const val SOCKET_TIMEOUT_MS = 120_000
        private const val MAX_CONCURRENT_CONNECTIONS = 6
        private const val MAX_PIN_ATTEMPTS = 5
        private const val PIN_LOCKOUT_MS = 30_000L
        private const val MAX_BOOK_UPLOAD_BYTES = 1024L * 1024L * 1024L // 1 GB
        private const val MAX_COVER_UPLOAD_BYTES = 32L * 1024L * 1024L  // 32 MB

        fun generatePin(): String {
            val number = SecureRandom().nextInt(1_000_000)
            return "%06d".format(Locale.ROOT, number)
        }
    }
}
