package com.huangder.lumibooks.data.sync.lan

import android.app.Application
import androidx.room.Room
import com.huangder.lumibooks.data.backup.PortableSnapshotManager
import com.huangder.lumibooks.data.local.DataStoreManager
import com.huangder.lumibooks.data.local.WebdavTokenStore
import com.huangder.lumibooks.data.local.database.AppDatabase
import com.huangder.lumibooks.data.local.entity.BookmarkEntity
import com.huangder.lumibooks.data.local.entity.NoteEntity
import com.huangder.lumibooks.data.repository.BookRepositoryImpl
import com.huangder.lumibooks.data.repository.ReadingRepositoryImpl
import com.huangder.lumibooks.data.sync.LocalNetworkAccessManager
import com.huangder.lumibooks.data.sync.SyncIdentityStore
import com.huangder.lumibooks.data.sync.WebdavAutoSyncScheduler
import com.huangder.lumibooks.data.sync.WebdavBookIdentityStore
import com.huangder.lumibooks.data.sync.WebdavClient
import com.huangder.lumibooks.data.sync.WebdavLocalBookState
import com.huangder.lumibooks.data.sync.WebdavPortableStateSync
import com.huangder.lumibooks.data.sync.WebdavSyncChanges
import com.huangder.lumibooks.data.sync.WebdavSyncLogStore
import com.huangder.lumibooks.data.sync.WebdavSyncManager
import com.huangder.lumibooks.domain.model.Book
import com.huangder.lumibooks.domain.model.BookFormat
import com.huangder.lumibooks.domain.model.WebdavConfig
import com.huangder.lumibooks.mineru.MineruTokenStore
import com.huangder.lumibooks.translation.TranslationTokenStore
import com.huangder.lumibooks.tts.ExternalTtsTokenStore
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.net.InetAddress
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class LanHybridSyncIntegrationTest {

    @Test
    fun `LAN syncs books and covers while WebDAV syncs progress and annotations with zero media uploads`() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        context.getSharedPreferences("webdav_change_baselines", 0).edit().clear().commit()
        val dav = MockDav()
        MockWebServer().use { webdavServer ->
            webdavServer.dispatcher = dav
            webdavServer.start()

            val dataStore = DataStoreManager(context)
            val hybridConfig = WebdavConfig(
                enabled = true,
                serverUrl = webdavServer.url("/").toString(),
                username = "nutstore-user",
                syncMode = "manual",
                syncProfileAndSettings = false,
                syncLibraryOrganization = true
            ).forHybridLanBooksAndWebdavProgress()
            dataStore.saveWebdavConfig(hybridConfig)

            val deviceA = TestDevice(context, dataStore, "device-a")
            val deviceB = TestDevice(context, dataStore, "device-b")
            var lanServer: LanSyncHttpServer? = null
            try {
                // Device A has Book 1 with custom cover, 65% progress, bookmark, and highlight note.
                val book1Bytes = "Chapter 1: Hello from Device A over LAN!".toByteArray()
                val cover1Bytes = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 1, 2, 3, 4)
                val book1 = deviceA.addLocalBook("a-book-1", "Three Body", book1Bytes, cover1Bytes, customCover = true)
                deviceA.books.updateBook(book1.copy(readingProgress = 0.65f, lastReadTime = 5_000L, locatorJson = "{\"c\":3}"))
                deviceA.db.bookmarkDao().insertBookmark(
                    BookmarkEntity(
                        bookId = book1.id, chapterIndex = 3, position = 0.65f,
                        title = "Chapter 3", createdAt = 100L, syncId = "bm-1", updatedAt = 200L
                    )
                )
                deviceA.db.noteDao().insertNote(
                    NoteEntity(
                        bookId = book1.id, chapterIndex = 3, startPosition = 0, endPosition = 10,
                        selectedText = "Hello", note = "Key quote", color = "yellow",
                        createdAt = 100L, syncId = "note-1", updatedAt = 200L
                    )
                )

                // Device B has Book 2 locally.
                val book2Bytes = "Chapter 1: Book Two created on Device B".toByteArray()
                val cover2Bytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 5, 6, 7, 8)
                deviceB.addLocalBook("b-book-2", "Sapiens", book2Bytes, cover2Bytes, customCover = false)

                // 1. Device A syncs to WebDAV in hybrid mode -> ZERO books and ZERO covers uploaded!
                val aSync = deviceA.webdav.fullSync { "secret" }
                assertTrue(aSync.message, aSync.success)
                assertTrue(
                    "No book bodies should upload to WebDAV in hybrid mode: ${dav.putPaths}",
                    dav.putPaths.none { "/books/" in it }
                )
                assertTrue(
                    "No covers or assets should upload to WebDAV in hybrid mode: ${dav.putPaths}",
                    dav.putPaths.none { "/covers/" in it || "/assets/" in it }
                )

                // 2. Device A hosts LAN sync server; wrong PIN must be rejected.
                lanServer = LanSyncHttpServer(
                    catalogBuilder = deviceA.lanCatalog,
                    serverId = "server-a",
                    pin = "246810",
                    bindAddress = InetAddress.getByName("127.0.0.1")
                )
                val lanPort = lanServer.start()

                val wrongPinResult = deviceB.lanManager.syncWithPeer(
                    host = "127.0.0.1",
                    port = lanPort,
                    pin = "000000",
                    direction = LanSyncDirection.BIDIRECTIONAL,
                    triggerWebdavAfter = false
                )
                assertTrue(wrongPinResult is LanSyncState.Failed)

                // 3. Device B syncs bidirectionally over LAN with correct PIN.
                val lanResult = deviceB.lanManager.syncWithPeer(
                    host = "127.0.0.1",
                    port = lanPort,
                    pin = "246810",
                    direction = LanSyncDirection.BIDIRECTIONAL,
                    triggerWebdavAfter = false
                )
                assertTrue("LAN sync failed: $lanResult", lanResult is LanSyncState.Succeeded)
                val stats = (lanResult as LanSyncState.Succeeded).stats
                assertEquals(1, stats.booksDownloaded)
                assertEquals(1, stats.booksUploaded)
                assertEquals(1, stats.coversDownloaded)
                assertEquals(1, stats.coversUploaded)

                // Device B received Book 1 + custom cover with lastReadTime == 0 (ready for WebDAV progress).
                val bBook1 = deviceB.books.getAllBooks().first().first { it.title == "Three Body" }
                assertFalse(bBook1.isCloudOnly)
                assertEquals(sha256(book1Bytes), sha256(File(bBook1.filePath).readBytes()))
                assertNotNull(bBook1.coverPath)
                assertEquals(sha256(cover1Bytes), sha256(File(bBook1.coverPath!!).readBytes()))
                assertEquals(0L, bBook1.lastReadTime)

                // Device A received Book 2 + its cover in the same bidirectional sync.
                val aBook2 = deviceA.books.getAllBooks().first().first { it.title == "Sapiens" }
                assertEquals(sha256(book2Bytes), sha256(File(aBook2.filePath).readBytes()))
                assertNotNull(aBook2.coverPath)
                assertEquals(sha256(cover2Bytes), sha256(File(aBook2.coverPath!!).readBytes()))

                // 4. Device B now syncs with WebDAV -> automatically pulls 65% progress, bookmark, and note!
                val bSync = deviceB.webdav.fullSync { "secret" }
                assertTrue(bSync.message, bSync.success)
                val syncedBBook1 = deviceB.books.getBookById(bBook1.id)!!
                assertEquals(0.65f, syncedBBook1.readingProgress, 0.001f)
                assertEquals("{\"c\":3}", syncedBBook1.locatorJson)
                assertEquals(listOf("bm-1"), deviceB.db.bookmarkDao().getBookmarksByBookId(bBook1.id).first().map { it.syncId })
                assertEquals(listOf("note-1"), deviceB.db.noteDao().getNotesByBookId(bBook1.id).first().map { it.syncId })
                // Local LAN-synced cover is untouched after WebDAV sync.
                assertEquals(bBook1.coverPath, syncedBBook1.coverPath)
                assertTrue(
                    "WebDAV must still have zero book/cover uploads: ${dav.putPaths}",
                    dav.putPaths.none { "/books/" in it || "/covers/" in it || "/assets/" in it }
                )
            } finally {
                lanServer?.stop()
                deviceA.db.close()
                deviceB.db.close()
            }
        }
    }

    @Test
    fun `WebDAV sync skips unchanged books reading data requests to prevent Jianguoyun rate limits`() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        context.getSharedPreferences("webdav_change_baselines", 0).edit().clear().commit()
        val dav = MockDav()
        MockWebServer().use { webdavServer ->
            webdavServer.dispatcher = dav
            webdavServer.start()

            val dataStore = DataStoreManager(context)
            dataStore.saveWebdavConfig(
                WebdavConfig(
                    enabled = true,
                    serverUrl = webdavServer.url("/").toString(),
                    username = "nutstore-user",
                    syncMode = "manual",
                    syncProfileAndSettings = false,
                    syncLibraryOrganization = false
                ).forHybridLanBooksAndWebdavProgress()
            )

            val device = TestDevice(context, dataStore, "rate-limit-device")
            try {
                val books = (1..5).map { idx ->
                    device.addLocalBook("book-$idx", "Book $idx", "Content of book $idx".toByteArray(), null)
                }

                // Initial sync uploads reading data for all 5 books.
                assertTrue(device.webdav.fullSync { "secret" }.success)
                dav.getPaths.clear()
                dav.putPaths.clear()

                // Mutate ONLY book #1 (reading progress + a new highlight). Books #2..#5 are untouched.
                val firstBook = device.books.getBookById(books[0].id)!!
                device.books.updateBook(firstBook.copy(readingProgress = 0.42f, lastReadTime = 9_999L))
                device.db.noteDao().insertNote(
                    NoteEntity(
                        bookId = firstBook.id, chapterIndex = 1, startPosition = 0, endPosition = 5,
                        selectedText = "Hello", note = "Only book 1 changed", color = "blue",
                        createdAt = 100L, syncId = "note-only-1", updatedAt = 300L
                    )
                )

                assertTrue(device.webdav.fullSync { "secret" }.success)

                val dataGets = dav.getPaths.filter { "/data/" in it }
                val dataPuts = dav.putPaths.filter { "/data/" in it }
                assertEquals("Should only GET changed book's data JSON, not all 5: $dataGets", 1, dataGets.size)
                assertEquals("Should only PUT changed book's data JSON: $dataPuts", 1, dataPuts.size)
            } finally {
                device.db.close()
            }
        }
    }

    @Test
    fun `LAN sync upgrades existing cloud-only placeholder instead of duplicating row`() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val dataStore = DataStoreManager(context)
        val deviceA = TestDevice(context, dataStore, "placeholder-a")
        val deviceB = TestDevice(context, dataStore, "placeholder-b")
        var lanServer: LanSyncHttpServer? = null
        try {
            val bytes = "Full book body transferred via LAN".toByteArray()
            val hash = sha256(bytes)
            deviceA.addLocalBook("a-real", "Cloud Book", bytes, null)
            // Device B has a cloud-only placeholder from an earlier WebDAV session.
            deviceB.books.insertBook(
                Book(
                    id = "placeholder-id",
                    title = "Cloud Book",
                    author = "Author",
                    filePath = "",
                    coverPath = null,
                    format = BookFormat.TXT,
                    lastReadTime = 8_000L,
                    readingProgress = 0.8f,
                    createdAt = 10L,
                    isCloudOnly = true,
                    remoteFileSha256 = hash
                )
            )

            lanServer = LanSyncHttpServer(
                catalogBuilder = deviceA.lanCatalog,
                serverId = "server-placeholder",
                pin = "135790",
                bindAddress = InetAddress.getByName("127.0.0.1")
            )
            val port = lanServer.start()

            val result = deviceB.lanManager.syncWithPeer(
                host = "127.0.0.1",
                port = port,
                pin = "135790",
                direction = LanSyncDirection.PULL_ONLY,
                triggerWebdavAfter = false
            )
            assertTrue(result is LanSyncState.Succeeded)

            val allOnB = deviceB.books.getAllBooks().first()
            assertEquals("Should upgrade placeholder in place without duplicates", 1, allOnB.size)
            val upgraded = allOnB.single()
            assertEquals("placeholder-id", upgraded.id)
            assertFalse(upgraded.isCloudOnly)
            assertEquals(hash, sha256(File(upgraded.filePath).readBytes()))
            assertEquals(0.8f, upgraded.readingProgress, 0.001f)
        } finally {
            lanServer?.stop()
            deviceA.db.close()
            deviceB.db.close()
        }
    }

    private class TestDevice(
        private val context: Application,
        dataStore: DataStoreManager,
        name: String
    ) {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        private val identity = SyncIdentityStore(db.syncStateDao())
        val books = BookRepositoryImpl(db.bookDao(), db.syncStateDao(), identity)
        private val reading = ReadingRepositoryImpl(
            db.readingRecordDao(), db.bookmarkDao(), db.noteDao(), db.syncStateDao(), identity, db
        )
        private val client = WebdavClient()
        private val dir = File(context.filesDir, "test_$name").apply { mkdirs() }
        private val snapshots = PortableSnapshotManager(
            context, db, dataStore, identity,
            MineruTokenStore(context), ExternalTtsTokenStore(context), TranslationTokenStore(context)
        )
        private val localAccess = LocalNetworkAccessManager(context)
        val webdav = WebdavSyncManager(
            books, reading, client, WebdavTokenStore(context), dataStore,
            WebdavPortableStateSync(context, client, snapshots), localAccess,
            WebdavBookIdentityStore(db.syncStateDao()), WebdavSyncLogStore(File(dir, "logs")),
            WebdavSyncChanges(context, client), WebdavLocalBookState(db), context
        )
        val lanCatalog = LanLocalCatalogBuilder(books, db.folderDao(), context)
        val lanManager = LanSyncManager(
            lanCatalog, LanSyncClient(), LanSyncDiscovery(context), localAccess,
            dataStore, WebdavAutoSyncScheduler(context, dataStore, localAccess), context
        )

        suspend fun addLocalBook(
            id: String,
            title: String,
            bytes: ByteArray,
            coverBytes: ByteArray?,
            customCover: Boolean = false
        ): Book {
            val file = File(dir, "$id.txt").apply { writeBytes(bytes) }
            val coverFile = coverBytes?.let {
                val prefix = if (customCover) "custom_${id}_" else "cover_${id}_"
                File(dir, "${prefix}1.jpg").apply { writeBytes(it) }
            }
            return Book(
                id = id,
                title = title,
                author = "Author",
                filePath = file.absolutePath,
                coverPath = coverFile?.absolutePath,
                format = BookFormat.TXT,
                lastReadTime = 0L,
                readingProgress = 0f,
                createdAt = 100L,
                metadataUpdatedAt = 100L
            ).also { books.insertBook(it) }
        }
    }

    private class MockDav : Dispatcher() {
        val files = ConcurrentHashMap<String, ByteArray>()
        val getPaths = CopyOnWriteArrayList<String>()
        val putPaths = CopyOnWriteArrayList<String>()

        override fun dispatch(request: RecordedRequest): MockResponse {
            val path = request.requestUrl!!.encodedPath
            return when (request.method) {
                "MKCOL" -> MockResponse().setResponseCode(201)
                "PROPFIND" -> MockResponse().setResponseCode(207).setBody("<d:multistatus xmlns:d=\"DAV:\"/>")
                "GET" -> {
                    getPaths += path
                    val body = files[path] ?: return MockResponse().setResponseCode(404)
                    MockResponse().setResponseCode(200)
                        .setHeader("ETag", "\"${sha256(body)}\"")
                        .setBody(okio.Buffer().write(body))
                }
                "PUT" -> {
                    putPaths += path
                    val bytes = request.body.readByteArray()
                    files[path] = bytes
                    MockResponse().setResponseCode(201).setHeader("ETag", "\"${sha256(bytes)}\"")
                }
                "DELETE" -> {
                    files.remove(path)
                    MockResponse().setResponseCode(204)
                }
                else -> MockResponse().setResponseCode(405)
            }
        }
    }

    companion object {
        private fun sha256(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    }
}
