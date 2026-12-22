package com.huangder.lumibooks.data.sync.lan

import com.huangder.lumibooks.data.backup.PortableBook
import com.huangder.lumibooks.data.sync.WebdavErrorKind
import com.huangder.lumibooks.data.sync.WebdavFailureCategory
import com.huangder.lumibooks.data.sync.WebdavFailureClassifier
import com.huangder.lumibooks.data.sync.chooseWebdavBooksForDevice
import com.huangder.lumibooks.domain.model.WebdavConfig
import com.huangder.lumibooks.ui.settings.parseLanEndpoint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LanSyncPlannerTest {

    private fun book(
        shaChar: Char,
        format: String = "EPUB",
        coverChar: Char? = null,
        metaUpdatedAt: Long = 100L,
        customCover: Boolean = false
    ) = LanBookDescriptor(
        sha256 = shaChar.toString().repeat(64),
        format = format,
        sizeBytes = 1024L,
        fileName = "book-$shaChar.${format.lowercase()}",
        title = "Book $shaChar",
        author = "Author",
        createdAt = 10L,
        metadataUpdatedAt = metaUpdatedAt,
        coverSha256 = coverChar?.toString()?.repeat(64),
        coverSizeBytes = if (coverChar != null) 512L else 0L,
        coverExtension = if (coverChar != null) "jpg" else null,
        coverIsCustom = customCover
    )

    @Test
    fun `bidirectional plan syncs missing books and newer or missing covers`() {
        val local = listOf(
            book('a', coverChar = '1', metaUpdatedAt = 100L), // remote has newer cover
            book('b', coverChar = '2', metaUpdatedAt = 300L), // local has newer cover
            book('c', coverChar = '3', metaUpdatedAt = 100L), // identical
            book('d', coverChar = '4', metaUpdatedAt = 100L)  // local-only -> upload
        )
        val remote = listOf(
            book('a', coverChar = '9', metaUpdatedAt = 200L),
            book('b', coverChar = '8', metaUpdatedAt = 150L),
            book('c', coverChar = '3', metaUpdatedAt = 100L),
            book('e', coverChar = '5', metaUpdatedAt = 100L)  // remote-only -> download
        )

        val plan = LanSyncPlanner.plan(local, remote, direction = LanSyncDirection.BIDIRECTIONAL)

        assertEquals(listOf('e'.toString().repeat(64)), plan.booksToDownload.map { it.sha256 })
        assertEquals(listOf('d'.toString().repeat(64)), plan.booksToUpload.map { it.sha256 })
        assertEquals(listOf('a'.toString().repeat(64)), plan.coversToDownload.map { it.sha256 })
        assertEquals(listOf('b'.toString().repeat(64)), plan.coversToUpload.map { it.sha256 })
        assertEquals(1, plan.unchangedBooks)
    }

    @Test
    fun `pull only and push only directions restrict transfer sides`() {
        val local = listOf(book('a', coverChar = null), book('b', coverChar = '1'))
        val remote = listOf(book('a', coverChar = '2'), book('c', coverChar = '3'))

        val pull = LanSyncPlanner.plan(local, remote, direction = LanSyncDirection.PULL_ONLY)
        assertEquals(1, pull.booksToDownload.size)
        assertTrue(pull.booksToUpload.isEmpty())
        assertEquals(1, pull.coversToDownload.size)
        assertTrue(pull.coversToUpload.isEmpty())

        val push = LanSyncPlanner.plan(local, remote, direction = LanSyncDirection.PUSH_ONLY)
        assertTrue(push.booksToDownload.isEmpty())
        assertEquals(1, push.booksToUpload.size)
        assertTrue(push.coversToDownload.isEmpty())
        assertTrue(push.coversToUpload.isEmpty())
    }

    @Test
    fun `folder covers sync only for folders present on target device`() {
        val localCovers = listOf(
            LanFolderCoverDescriptor("f1", "1".repeat(64), 100, "jpg", 200L),
            LanFolderCoverDescriptor("f-local-only", "2".repeat(64), 100, "jpg", 200L)
        )
        val remoteCovers = listOf(
            LanFolderCoverDescriptor("f2", "3".repeat(64), 100, "png", 300L),
            LanFolderCoverDescriptor("f-remote-only", "4".repeat(64), 100, "png", 300L)
        )

        val plan = LanSyncPlanner.plan(
            localBooks = emptyList(),
            remoteBooks = emptyList(),
            localFolderCovers = localCovers,
            remoteFolderCovers = remoteCovers,
            localFolderIds = setOf("f1", "f2", "f-local-only"),
            remoteFolderIds = setOf("f1", "f2", "f-remote-only")
        )

        assertEquals(listOf("f2"), plan.folderCoversToDownload.map { it.folderId })
        assertEquals(listOf("f1"), plan.folderCoversToUpload.map { it.folderId })
    }

    @Test
    fun `catalog json round-trips books, folder covers, and folder ids`() {
        val catalog = LanCatalog(
            deviceName = "Pixel",
            books = listOf(book('a', coverChar = '1', customCover = true)),
            folderCovers = listOf(LanFolderCoverDescriptor("folder-1", "2".repeat(64), 420L, "webp", 500L)),
            folderIds = listOf("folder-1", "folder-2")
        )

        val parsed = LanCatalog.fromJson(catalog.toJson())
        assertEquals(catalog, parsed)
    }

    @Test
    fun `parseLanEndpoint validates host and port cleanly`() {
        assertEquals("192.168.1.23" to 48321, parseLanEndpoint("192.168.1.23:48321"))
        assertEquals("192.168.1.23" to 8080, parseLanEndpoint("http://192.168.1.23:8080/"))
        assertEquals("fe80::1" to 9000, parseLanEndpoint("[fe80::1]:9000"))
        assertNull(parseLanEndpoint("192.168.1.23"))
        assertNull(parseLanEndpoint("192.168.1.23:0"))
        assertNull(parseLanEndpoint("192.168.1.23:99999"))
        assertNull(parseLanEndpoint(""))
    }

    @Test
    fun `hybrid WebDAV profile disables heavy books and covers while keeping annotations and progress`() {
        val hybrid = WebdavConfig(enabled = true).forHybridLanBooksAndWebdavProgress()
        assertFalse(hybrid.syncBookFiles)
        assertFalse(hybrid.syncBookCovers)
        assertTrue(hybrid.syncReadingData)
        assertFalse(hybrid.syncReadingProgressOnly)
        assertTrue(hybrid.syncBookmarks)
        assertTrue(hybrid.syncNotes)
        assertTrue(hybrid.isHybridLightweightMode)
    }

    @Test
    fun `WebDAV book selection drops local cover asset references when cover sync is disabled`() {
        val local = PortableBook(
            id = "b1", title = "T", author = "A", format = "EPUB",
            lastReadTime = 10L, readingProgress = 0.5f, locatorJson = null, createdAt = 1L,
            isFavorite = false, isCloudOnly = false, metadataUpdatedAt = 20L,
            bodyAssetId = null, coverAssetId = "local-cover",
            remoteLibraryKey = null, remoteFileName = null, remoteFileSize = 0L, remoteFileSha256 = null
        )
        val remote = local.copy(coverAssetId = "remote-cover", lastReadTime = 30L, readingProgress = 0.8f)

        val forLocal = chooseWebdavBooksForDevice(
            localBooks = listOf(local),
            remoteBooks = listOf(remote),
            mergedBooks = listOf(remote),
            syncLibraryOrganization = true,
            syncReadingData = true,
            forLocal = true,
            syncBookCovers = false
        )
        val forRemote = chooseWebdavBooksForDevice(
            localBooks = listOf(local),
            remoteBooks = listOf(remote),
            mergedBooks = listOf(remote),
            syncLibraryOrganization = true,
            syncReadingData = true,
            forLocal = false,
            syncBookCovers = false
        )

        assertNull(forLocal.single().coverAssetId)
        assertEquals("remote-cover", forRemote.single().coverAssetId)
        assertEquals(0.8f, forLocal.single().readingProgress, 0.0001f)
    }

    @Test
    fun `HTTP 429 rate limit classifies as retryable service unavailable`() {
        assertEquals(WebdavErrorKind.SERVICE_UNAVAILABLE, WebdavFailureClassifier.kindForStatus(429))
        assertEquals(
            WebdavFailureCategory.SERVICE_UNAVAILABLE,
            WebdavFailureClassifier.classify(WebdavErrorKind.UNKNOWN, 429)
        )
    }
}
