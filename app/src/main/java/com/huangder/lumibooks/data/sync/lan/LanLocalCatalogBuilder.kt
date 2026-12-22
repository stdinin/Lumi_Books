package com.huangder.lumibooks.data.sync.lan

import android.content.Context
import android.os.Build
import android.util.Log
import com.huangder.lumibooks.R
import com.huangder.lumibooks.data.local.dao.FolderDao
import com.huangder.lumibooks.domain.model.Book
import com.huangder.lumibooks.domain.model.BookFormat
import com.huangder.lumibooks.domain.repository.BookRepository
import com.huangder.lumibooks.util.BookFileAccess
import com.huangder.lumibooks.util.FileUtils
import com.huangder.lumibooks.util.markdown.MarkdownSnapshotStore
import com.huangder.lumibooks.util.parser.BookParserFactory
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

data class LocalLanBookEntry(
    val book: Book,
    val descriptor: LanBookDescriptor
)

data class LocalLanLibrary(
    val catalog: LanCatalog,
    val booksBySha256: Map<String, LocalLanBookEntry>,
    val folderIds: Set<String>
)

@Singleton
class LanLocalCatalogBuilder @Inject constructor(
    private val bookRepository: BookRepository,
    private val folderDao: FolderDao,
    @ApplicationContext private val context: Context
) {
    private data class HashCacheKey(val path: String, val size: Long, val lastModified: Long)
    private val fileHashCache = ConcurrentHashMap<HashCacheKey, String>()

    fun deviceDisplayName(): String {
        val manufacturer = Build.MANUFACTURER.orEmpty().trim()
        val model = Build.MODEL.orEmpty().trim()
        return when {
            model.isBlank() -> "LumiBooks"
            manufacturer.isBlank() || model.startsWith(manufacturer, ignoreCase = true) -> model
            else -> "$manufacturer $model"
        }
    }

    suspend fun buildLibrary(): LocalLanLibrary = withContext(Dispatchers.IO) {
        val allBooks = bookRepository.getBooksForWebdav()
        val descriptors = mutableListOf<LanBookDescriptor>()
        val bySha = linkedMapOf<String, LocalLanBookEntry>()

        for (book in allBooks) {
            if (book.isCloudOnly || book.filePath.isBlank()) continue
            val entry = runCatching { describeBook(book) }.onFailure { error ->
                if (error is CancellationException) throw error
                Log.w(TAG, "Skipping unreadable book for LAN sync: ${book.id}: ${error.message}")
            }.getOrNull() ?: continue
            // Keep deterministic first match if duplicate files exist locally.
            if (bySha.putIfAbsent(entry.descriptor.sha256, entry) == null) {
                descriptors += entry.descriptor
            }
        }

        val folders = folderDao.getAllFolders().first()
        val folderIds = folders.mapTo(mutableSetOf()) { it.id }
        val folderCovers = folders.mapNotNull { folder ->
            val file = folder.coverPath?.let(::File)?.takeIf { it.isFile && it.length() > 0L } ?: return@mapNotNull null
            val sha = hashFileCached(file) ?: return@mapNotNull null
            val ext = safeCoverExtension(file.extension)
            LanFolderCoverDescriptor(
                folderId = folder.id,
                coverSha256 = sha,
                coverSizeBytes = file.length(),
                coverExtension = ext,
                updatedAt = folder.updatedAt
            )
        }

        LocalLanLibrary(
            catalog = LanCatalog(
                deviceName = deviceDisplayName(),
                books = descriptors,
                folderCovers = folderCovers,
                folderIds = folderIds.toList()
            ),
            booksBySha256 = bySha,
            folderIds = folderIds
        )
    }

    suspend fun openBookTransferStream(book: Book): Pair<Long, () -> InputStream>? = withContext(Dispatchers.IO) {
        if (book.isCloudOnly || book.filePath.isBlank()) return@withContext null
        if (book.format == BookFormat.MARKDOWN) {
            val pack = MarkdownSnapshotStore.packageFile(File(book.filePath))
            if (!pack.isFile || pack.length() <= 0L) return@withContext null
            return@withContext pack.length() to { pack.inputStream().buffered() }
        }
        if (BookFileAccess.isContentUri(book.filePath)) {
            val size = BookFileAccess.size(context, book.filePath)
            if (size <= 0L) return@withContext null
            return@withContext size to { BookFileAccess.openInputStream(context, book.filePath) }
        }
        val file = File(book.filePath)
        if (!file.isFile || file.length() <= 0L) return@withContext null
        file.length() to { file.inputStream().buffered() }
    }

    suspend fun openCoverFile(book: Book): File? = withContext(Dispatchers.IO) {
        book.coverPath?.let(::File)?.takeIf { it.isFile && it.length() > 0L }
    }

    suspend fun openFolderCoverFile(folderId: String): File? = withContext(Dispatchers.IO) {
        folderDao.getFolderById(folderId)?.coverPath?.let(::File)?.takeIf { it.isFile && it.length() > 0L }
    }

    /**
     * Streams a received book into local app storage, verifies SHA-256 integrity,
     * upgrades a matching cloud-only placeholder if present, or inserts a new unread book
     * with `lastReadTime = 0` so WebDAV cloud progress is never overwritten.
     */
    suspend fun installReceivedBook(
        descriptor: LanBookDescriptor,
        streamReader: suspend (File) -> VerifiedTransfer
    ): Book = withContext(Dispatchers.IO) {
        val format = runCatching { BookFormat.valueOf(descriptor.format.uppercase(Locale.ROOT)) }
            .getOrElse { BookFormat.fromExtension(descriptor.fileName.substringAfterLast('.', "")) ?: BookFormat.TXT }
        val expectedSha = descriptor.transferSha256.lowercase(Locale.ROOT)
        val expectedSize = descriptor.transferSizeBytes
        require(LanBookDescriptor.isValidSha256(expectedSha)) { "Invalid expected SHA-256" }

        // Check if we already have this physical book locally before writing.
        val existingPhysical = findLocalBookByContent(descriptor.sha256, format, includeCloudOnly = false)
        if (existingPhysical != null) return@withContext existingPhysical

        val tempFile = File.createTempFile("lan-book-", ".part", context.cacheDir)
        var installedFile: File? = null
        var unpackedDir: File? = null
        var committed = false
        try {
            val verified = streamReader(tempFile)
            require(verified.bytesWritten > 0L) { "Received empty book file" }
            require(expectedSize <= 0L || verified.bytesWritten == expectedSize) {
                "Book size mismatch: expected=$expectedSize actual=${verified.bytesWritten}"
            }
            require(verified.sha256.equals(expectedSha, ignoreCase = true)) {
                "Book checksum mismatch"
            }

            val existingCloud = findLocalBookByContent(descriptor.sha256, format, includeCloudOnly = true)
                ?.takeIf { it.isCloudOnly && it.filePath.isBlank() }
            val targetBookId = existingCloud?.id ?: FileUtils.generateBookId()

            val safeName = sanitizeBookFileName(descriptor.fileName, format, targetBookId)
            val readingFile = if (format == BookFormat.MARKDOWN) {
                val unpacked = MarkdownSnapshotStore.unpack(context, targetBookId, tempFile, isolated = true)
                unpackedDir = unpacked.parentFile
                unpacked
            } else {
                val moved = FileUtils.moveFileToInternal(context, tempFile, safeName)
                    ?: error("Unable to store LAN-synced book")
                installedFile = moved
                moved
            }

            // Re-verify document bytes hash for Markdown packages so WebDAV identity always matches.
            if (format == BookFormat.MARKDOWN) {
                val docHash = hashFileStream(readingFile)
                require(docHash.equals(descriptor.sha256, ignoreCase = true)) {
                    "Markdown document checksum mismatch"
                }
            }

            val fallbackCover = if (descriptor.coverSha256 == null) {
                extractFallbackCover(format, readingFile.absolutePath)
            } else null

            val savedBook = if (existingCloud != null) {
                bookRepository.markBookDownloaded(existingCloud.id, readingFile.absolutePath)
                val refreshed = bookRepository.getBookById(existingCloud.id) ?: existingCloud
                val updated = refreshed.copy(
                    filePath = readingFile.absolutePath,
                    isCloudOnly = false,
                    isMissing = false,
                    sourceSha256 = descriptor.sha256.lowercase(Locale.ROOT),
                    sourceDisplayName = safeName,
                    sourceLastModified = readingFile.lastModified(),
                    coverPath = refreshed.coverPath ?: fallbackCover,
                    title = descriptor.title.takeIf { it.isNotBlank() && descriptor.metadataUpdatedAt >= refreshed.metadataUpdatedAt }
                        ?: refreshed.title,
                    author = descriptor.author.takeIf { it.isNotBlank() && descriptor.metadataUpdatedAt >= refreshed.metadataUpdatedAt }
                        ?: refreshed.author,
                    metadataUpdatedAt = maxOf(refreshed.metadataUpdatedAt, descriptor.metadataUpdatedAt)
                )
                bookRepository.updateBook(updated)
                updated
            } else {
                val title = descriptor.title.takeIf { it.isNotBlank() }
                    ?: safeName.substringBeforeLast('.', safeName)
                val author = descriptor.author.takeIf { it.isNotBlank() }
                    ?: context.getString(R.string.book_author_unknown)
                val newBook = Book(
                    id = targetBookId,
                    title = title,
                    author = author,
                    filePath = readingFile.absolutePath,
                    coverPath = fallbackCover,
                    format = format,
                    // Never fabricate a newer reading timestamp: WebDAV reading progress must win on first link.
                    lastReadTime = 0L,
                    readingProgress = 0f,
                    locatorJson = null,
                    createdAt = descriptor.createdAt.takeIf { it > 0L } ?: System.currentTimeMillis(),
                    isFavorite = descriptor.isFavorite,
                    isPinned = descriptor.isPinned,
                    isCloudOnly = false,
                    metadataUpdatedAt = descriptor.metadataUpdatedAt.takeIf { it > 0L } ?: System.currentTimeMillis(),
                    sourceSha256 = descriptor.sha256.lowercase(Locale.ROOT),
                    sourceDisplayName = safeName,
                    sourceLastModified = readingFile.lastModified(),
                    isHidden = descriptor.isHidden,
                    isArchived = descriptor.isArchived,
                    wantToReadAt = descriptor.wantToReadAt
                )
                bookRepository.insertExternalBook(newBook)
                newBook
            }
            committed = true
            savedBook
        } finally {
            tempFile.delete()
            if (!committed) {
                installedFile?.delete()
                unpackedDir?.deleteRecursively()
            }
        }
    }

    suspend fun installReceivedCover(
        bookSha256: String,
        expectedCoverSha256: String,
        expectedSize: Long,
        extension: String?,
        isCustom: Boolean,
        metadataUpdatedAt: Long,
        streamReader: suspend (File) -> VerifiedTransfer
    ): Boolean = withContext(Dispatchers.IO) {
        require(LanBookDescriptor.isValidSha256(bookSha256)) { "Invalid book sha256" }
        require(LanBookDescriptor.isValidSha256(expectedCoverSha256)) { "Invalid cover sha256" }
        val targetBook = findLocalBookBySha256(bookSha256) ?: return@withContext false

        val tempFile = File.createTempFile("lan-cover-", ".part", context.cacheDir)
        try {
            val verified = streamReader(tempFile)
            require(verified.bytesWritten > 0L) { "Received empty cover" }
            require(expectedSize <= 0L || verified.bytesWritten == expectedSize) { "Cover size mismatch" }
            require(verified.sha256.equals(expectedCoverSha256, ignoreCase = true)) { "Cover checksum mismatch" }

            val ext = safeCoverExtension(extension)
            val coversDir = FileUtils.getCoversDirectory(context)
            val prefix = if (isCustom) "custom_${targetBook.id}_" else "lan_${targetBook.id}_"
            val destination = File(coversDir, "${prefix}${expectedCoverSha256.take(12)}.$ext")
            moveReplace(tempFile, destination)
            coversDir.listFiles()
                ?.filter { (it.name.startsWith("lan_${targetBook.id}_") || it.name.startsWith("cloud_${targetBook.id}_")) && it != destination }
                ?.forEach { runCatching { it.delete() } }

            val latest = bookRepository.getBookById(targetBook.id) ?: targetBook
            val updated = latest.copy(
                coverPath = destination.absolutePath,
                metadataUpdatedAt = maxOf(latest.metadataUpdatedAt, metadataUpdatedAt)
            )
            bookRepository.updateBook(updated)
            true
        } finally {
            tempFile.delete()
        }
    }

    suspend fun installReceivedFolderCover(
        folderId: String,
        expectedCoverSha256: String,
        expectedSize: Long,
        extension: String?,
        updatedAt: Long,
        streamReader: suspend (File) -> VerifiedTransfer
    ): Boolean = withContext(Dispatchers.IO) {
        require(LanBookDescriptor.isValidSha256(expectedCoverSha256)) { "Invalid folder cover sha256" }
        val existing = folderDao.getFolderById(folderId) ?: return@withContext false
        val tempFile = File.createTempFile("lan-folder-cover-", ".part", context.cacheDir)
        try {
            val verified = streamReader(tempFile)
            require(verified.bytesWritten > 0L) { "Received empty folder cover" }
            require(expectedSize <= 0L || verified.bytesWritten == expectedSize) { "Folder cover size mismatch" }
            require(verified.sha256.equals(expectedCoverSha256, ignoreCase = true)) { "Folder cover checksum mismatch" }

            val ext = safeCoverExtension(extension)
            val coversDir = FileUtils.getCoversDirectory(context)
            val destination = File(coversDir, "folder_custom_${folderId}_${expectedCoverSha256.take(12)}.$ext")
            moveReplace(tempFile, destination)
            folderDao.updateFolderCover(
                folderId = folderId,
                coverPath = destination.absolutePath,
                updatedAt = maxOf(existing.updatedAt, updatedAt)
            )
            true
        } finally {
            tempFile.delete()
        }
    }

    private suspend fun describeBook(book: Book): LocalLanBookEntry? {
        val (sha, size) = computeBookIdentity(book) ?: return null
        if (book.sourceSha256.isNullOrBlank()) {
            runCatching { bookRepository.updateSourceSha256(book.id, sha) }
        }
        val coverFile = book.coverPath?.let(::File)?.takeIf { it.isFile && it.length() > 0L }
        val coverSha = coverFile?.let(::hashFileCached)
        val coverExt = coverFile?.let { safeCoverExtension(it.extension) }
        val coverCustom = coverFile?.name?.startsWith("custom_") == true
        var packSha: String? = null
        var packSize = 0L
        if (book.format == BookFormat.MARKDOWN) {
            val pack = MarkdownSnapshotStore.packageFile(File(book.filePath))
            if (!pack.isFile || pack.length() <= 0L) return null
            packSha = hashFileCached(pack) ?: return null
            packSize = pack.length()
        }
        val fileName = book.sourceDisplayName?.takeIf { it.isNotBlank() }
            ?: FileUtils.getFileNameFromLocation(context, book.filePath).takeIf { it.isNotBlank() }
            ?: "${book.title.ifBlank { book.id }}.${if (book.format == BookFormat.MARKDOWN) "md" else book.format.name.lowercase(Locale.ROOT)}"

        val descriptor = LanBookDescriptor(
            sha256 = sha,
            format = book.format.name,
            sizeBytes = size,
            fileName = fileName,
            title = book.title,
            author = book.author,
            createdAt = book.createdAt,
            metadataUpdatedAt = book.metadataUpdatedAt,
            isFavorite = book.isFavorite,
            isPinned = book.isPinned,
            isHidden = book.isHidden,
            isArchived = book.isArchived,
            wantToReadAt = book.wantToReadAt,
            coverSha256 = coverSha,
            coverSizeBytes = coverFile?.length() ?: 0L,
            coverExtension = coverExt,
            coverIsCustom = coverCustom,
            packSha256 = packSha,
            packSizeBytes = packSize
        )
        return LocalLanBookEntry(book = book, descriptor = descriptor)
    }

    private fun computeBookIdentity(book: Book): Pair<String, Long>? {
        if (BookFileAccess.isContentUri(book.filePath)) {
            val size = BookFileAccess.size(context, book.filePath)
            if (size <= 0L) return null
            val digest = MessageDigest.getInstance("SHA-256")
            var counted = 0L
            BookFileAccess.openInputStream(context, book.filePath).use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    digest.update(buffer, 0, read)
                    counted += read
                }
            }
            if (counted <= 0L) return null
            return digest.digest().toHexString() to counted
        }
        val file = File(book.filePath)
        if (!file.isFile || file.length() <= 0L) return null
        val sha = hashFileCached(file) ?: return null
        return sha to file.length()
    }

    private suspend fun findLocalBookByContent(sha256: String, format: BookFormat, includeCloudOnly: Boolean): Book? {
        val normalized = sha256.lowercase(Locale.ROOT)
        val all = bookRepository.getBooksForWebdav()
        for (book in all) {
            if (book.format != format) continue
            if (!includeCloudOnly && (book.isCloudOnly || book.filePath.isBlank())) continue
            if (book.sourceSha256.equals(normalized, ignoreCase = true) ||
                book.remoteFileSha256.equals(normalized, ignoreCase = true)
            ) {
                return book
            }
            if (!book.isCloudOnly && book.filePath.isNotBlank()) {
                val computed = runCatching { computeBookIdentity(book)?.first }.getOrNull()
                if (computed.equals(normalized, ignoreCase = true)) return book
            }
        }
        return null
    }

    private suspend fun findLocalBookBySha256(sha256: String): Book? {
        val normalized = sha256.lowercase(Locale.ROOT)
        val all = bookRepository.getBooksForWebdav()
        for (book in all) {
            if (book.sourceSha256.equals(normalized, ignoreCase = true) ||
                book.remoteFileSha256.equals(normalized, ignoreCase = true)
            ) {
                return book
            }
        }
        for (book in all) {
            if (book.isCloudOnly || book.filePath.isBlank()) continue
            val computed = runCatching { computeBookIdentity(book)?.first }.getOrNull()
            if (computed.equals(normalized, ignoreCase = true)) return book
        }
        return null
    }

    private fun extractFallbackCover(format: BookFormat, filePath: String): String? = runCatching {
        if (format == BookFormat.TXT || format == BookFormat.MARKDOWN) return null
        val parser = BookParserFactory.createParser(format, context)
        try {
            parser.extractCoverPath(filePath)
        } finally {
            runCatching { parser.close() }
        }
    }.getOrNull()

    private fun hashFileCached(file: File): String? {
        if (!file.isFile || file.length() <= 0L) return null
        val key = HashCacheKey(file.absolutePath, file.length(), file.lastModified())
        fileHashCache[key]?.let { return it }
        val hash = hashFileStream(file)
        fileHashCache[key] = hash
        return hash
    }

    private fun hashFileStream(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().toHexString()
    }

    private fun moveReplace(source: File, destination: File) {
        destination.parentFile?.mkdirs()
        try {
            Files.move(
                source.toPath(),
                destination.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE
            )
        } catch (_: Exception) {
            Files.move(source.toPath(), destination.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    private fun sanitizeBookFileName(rawName: String, format: BookFormat, fallbackId: String): String {
        val base = File(rawName).name
            .replace(Regex("""[\x00-\x1f\x7f<>:"/\\|?*]"""), "_")
            .trim(' ', '.')
            .ifBlank { fallbackId }
        val ext = base.substringAfterLast('.', "").lowercase(Locale.ROOT)
        val expectedExt = if (format == BookFormat.MARKDOWN) "md" else format.name.lowercase(Locale.ROOT)
        return if (ext in BookFormat.importExtensions) base else "$base.$expectedExt"
    }

    private fun safeCoverExtension(ext: String?): String =
        ext?.lowercase(Locale.ROOT)?.takeIf { it in SAFE_COVER_EXTENSIONS } ?: "jpg"

    private companion object {
        const val TAG = "LanCatalog"
        val SAFE_COVER_EXTENSIONS = setOf("jpg", "jpeg", "png", "webp")
    }
}

data class VerifiedTransfer(
    val bytesWritten: Long,
    val sha256: String
)

internal fun ByteArray.toHexString(): String = joinToString("") { "%02x".format(it) }
