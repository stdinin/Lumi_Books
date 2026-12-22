package com.huangder.lumibooks.data.sync.lan

import android.content.Context
import android.util.Log
import com.huangder.lumibooks.R
import com.huangder.lumibooks.data.local.DataStoreManager
import com.huangder.lumibooks.data.sync.LocalNetworkAccessManager
import com.huangder.lumibooks.data.sync.LocalNetworkAccessState
import com.huangder.lumibooks.data.sync.WebdavAutoSyncScheduler
import com.huangder.lumibooks.data.sync.WebdavSyncChanges
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.net.URLEncoder
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Coordinates built-in LAN book & cover synchronization (both Host and Client roles)
 * and bridges seamlessly into WebDAV sync for annotations and reading progress.
 */
@Singleton
class LanSyncManager @Inject constructor(
    private val catalogBuilder: LanLocalCatalogBuilder,
    private val client: LanSyncClient,
    private val discovery: LanSyncDiscovery,
    private val localNetworkAccessManager: LocalNetworkAccessManager,
    private val dataStoreManager: DataStoreManager,
    private val webdavAutoSyncScheduler: WebdavAutoSyncScheduler,
    @ApplicationContext private val context: Context
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val serverMutex = Mutex()
    private val syncMutex = Mutex()

    private var server: LanSyncHttpServer? = null
    private var activeSyncJob: Job? = null

    private val _serverState = MutableStateFlow<LanServerState>(LanServerState.Stopped)
    val serverState: StateFlow<LanServerState> = _serverState.asStateFlow()

    private val _syncState = MutableStateFlow<LanSyncState>(LanSyncState.Idle)
    val syncState: StateFlow<LanSyncState> = _syncState.asStateFlow()

    val discoveredPeers: StateFlow<List<LanPeer>> = discovery.peers

    fun startDiscovery() = discovery.startDiscovery()

    fun stopDiscovery() = discovery.stopDiscovery()

    suspend fun startServer(pin: String = LanSyncHttpServer.generatePin()) = serverMutex.withLock {
        if (server?.isRunning == true) return@withLock
        _serverState.value = LanServerState.Starting
        try {
            val library = catalogBuilder.buildLibrary()
            val serverId = UUID.randomUUID().toString().replace("-", "").take(12)
            val httpServer = LanSyncHttpServer(
                catalogBuilder = catalogBuilder,
                serverId = serverId,
                pin = pin,
                onPeerConnected = { peerName ->
                    val current = _serverState.value as? LanServerState.Running ?: return@LanSyncHttpServer
                    _serverState.value = current.copy(connectedPeerName = peerName)
                },
                onTransferStatus = { status ->
                    val current = _serverState.value as? LanServerState.Running ?: return@LanSyncHttpServer
                    _serverState.value = current.copy(transferStatus = status)
                },
                onLibraryMutated = {
                    WebdavSyncChanges.markLocalChanged(context)
                    scope.launch {
                        if (dataStoreManager.webdavConfig.first().enabled) {
                            webdavAutoSyncScheduler.scheduleImmediate()
                        }
                    }
                }
            )
            val boundPort = withContext(Dispatchers.IO) { httpServer.start() }
            server = httpServer
            discovery.registerService(boundPort, library.catalog.deviceName, serverId)
            val addresses = discovery.localIpv4Addresses()
            _serverState.value = LanServerState.Running(
                addresses = addresses,
                port = boundPort,
                pin = pin,
                localBookCount = library.catalog.books.size
            )
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            Log.e(TAG, "Failed to start LAN sync server: ${error.message}", error)
            _serverState.value = LanServerState.Error(error.message ?: context.getString(R.string.lan_sync_server_start_failed))
        }
    }

    suspend fun stopServer() = serverMutex.withLock {
        discovery.unregisterService()
        server?.stop()
        server = null
        _serverState.value = LanServerState.Stopped
    }

    suspend fun regeneratePin() {
        val wasRunning = server?.isRunning == true
        if (!wasRunning) return
        stopServer()
        startServer(LanSyncHttpServer.generatePin())
    }

    fun launchSync(
        host: String,
        port: Int,
        pin: String,
        direction: LanSyncDirection = LanSyncDirection.BIDIRECTIONAL,
        triggerWebdavAfter: Boolean = true
    ) {
        activeSyncJob?.cancel()
        activeSyncJob = scope.launch {
            syncWithPeer(host, port, pin, direction, triggerWebdavAfter)
        }
    }

    fun cancelSync() {
        activeSyncJob?.cancel()
        activeSyncJob = null
        if (_syncState.value is LanSyncState.Running || _syncState.value is LanSyncState.Connecting) {
            _syncState.value = LanSyncState.Idle
        }
    }

    suspend fun syncWithPeer(
        host: String,
        port: Int,
        pin: String,
        direction: LanSyncDirection = LanSyncDirection.BIDIRECTIONAL,
        triggerWebdavAfter: Boolean = true
    ): LanSyncState {
        if (!syncMutex.tryLock()) {
            return _syncState.value
        }
        _syncState.value = LanSyncState.Connecting
        return try {
            withContext(Dispatchers.IO) {
                client.setSocketFactory(discovery.wifiSocketFactory())
                val baseUrl = client.buildBaseUrl(host, port)
                if (localNetworkAccessManager.stateFor(baseUrl) == LocalNetworkAccessState.PERMISSION_REQUIRED) {
                    val state = LanSyncState.Failed(context.getString(R.string.webdav_error_local_network_permission))
                    _syncState.value = state
                    return@withContext state
                }
                val (token, peerName) = client.authenticate(baseUrl, pin, catalogBuilder.deviceDisplayName())
                dataStoreManager.saveLanSyncLastPeer("$host:$port")

                val localLibrary = catalogBuilder.buildLibrary()
                val remoteCatalog = client.fetchCatalog(baseUrl, token)
                val plan = LanSyncPlanner.plan(
                    localBooks = localLibrary.catalog.books,
                    remoteBooks = remoteCatalog.books,
                    localFolderCovers = localLibrary.catalog.folderCovers,
                    remoteFolderCovers = remoteCatalog.folderCovers,
                    localFolderIds = localLibrary.folderIds,
                    remoteFolderIds = remoteCatalog.folderIds.toSet(),
                    direction = direction
                )

                val totalSteps = plan.totalTransfers
                var completedSteps = 0
                var bytesTransferred = 0L
                var booksDownloaded = 0
                var booksUploaded = 0
                var coversDownloaded = 0
                var coversUploaded = 0
                var failed = 0

                fun report(title: String, stepBytes: Long = 0L) {
                    _syncState.value = LanSyncState.Running(
                        currentTitle = title,
                        done = completedSteps,
                        total = totalSteps,
                        bytesTransferred = bytesTransferred + stepBytes
                    )
                }

                // 1. Download missing books (and their covers) from peer.
                for (remoteBook in plan.booksToDownload) {
                    val label = remoteBook.title.ifBlank { remoteBook.fileName }
                    report(label)
                    try {
                        var fileBytes = 0L
                        catalogBuilder.installReceivedBook(remoteBook) { tempFile ->
                            client.downloadToFile(
                                url = "$baseUrl/api/v1/books/${remoteBook.sha256}",
                                token = token,
                                target = tempFile
                            ) { read ->
                                fileBytes = read
                                report(label, read)
                            }
                        }
                        bytesTransferred += fileBytes
                        booksDownloaded++
                        // Fetch the peer's cover immediately so books arrive with custom/HD covers intact.
                        if (remoteBook.coverSha256 != null) {
                            runCatching {
                                var coverBytes = 0L
                                val ok = catalogBuilder.installReceivedCover(
                                    bookSha256 = remoteBook.sha256,
                                    expectedCoverSha256 = remoteBook.coverSha256,
                                    expectedSize = remoteBook.coverSizeBytes,
                                    extension = remoteBook.coverExtension,
                                    isCustom = remoteBook.coverIsCustom,
                                    metadataUpdatedAt = remoteBook.metadataUpdatedAt
                                ) { tempFile ->
                                    client.downloadToFile(
                                        url = "$baseUrl/api/v1/covers/${remoteBook.sha256}",
                                        token = token,
                                        target = tempFile
                                    ) { read -> coverBytes = read }
                                }
                                if (ok) {
                                    bytesTransferred += coverBytes
                                    coversDownloaded++
                                }
                            }.onFailure { error ->
                                if (error is CancellationException) throw error
                                Log.w(TAG, "LAN cover download skipped for ${remoteBook.sha256}: ${error.message}")
                            }
                        }
                    } catch (error: CancellationException) {
                        throw error
                    } catch (error: Exception) {
                        Log.w(TAG, "LAN book download failed for $label: ${error.message}")
                        failed++
                    }
                    completedSteps++
                    report(label)
                }

                // 2. Upload local books (and their covers) that the peer does not have.
                for (localDesc in plan.booksToUpload) {
                    val entry = localLibrary.booksBySha256[localDesc.sha256]
                    val label = localDesc.title.ifBlank { localDesc.fileName }
                    report(label)
                    if (entry == null) {
                        completedSteps++
                        continue
                    }
                    try {
                        val streamInfo = catalogBuilder.openBookTransferStream(entry.book)
                            ?: error("Local book unreadable")
                        var sentBytes = 0L
                        client.uploadBook(
                            baseUrl = baseUrl,
                            token = token,
                            descriptor = localDesc,
                            contentLength = streamInfo.first,
                            streamProvider = streamInfo.second
                        ) { sent ->
                            sentBytes = sent
                            report(label, sent)
                        }
                        bytesTransferred += sentBytes
                        booksUploaded++
                        if (localDesc.coverSha256 != null) {
                            val coverFile = catalogBuilder.openCoverFile(entry.book)
                            if (coverFile != null) {
                                runCatching {
                                    client.uploadCover(baseUrl, token, localDesc, coverFile)
                                    bytesTransferred += coverFile.length()
                                    coversUploaded++
                                }.onFailure { error ->
                                    if (error is CancellationException) throw error
                                    Log.w(TAG, "LAN cover upload skipped for $label: ${error.message}")
                                }
                            }
                        }
                    } catch (error: CancellationException) {
                        throw error
                    } catch (error: Exception) {
                        Log.w(TAG, "LAN book upload failed for $label: ${error.message}")
                        failed++
                    }
                    completedSteps++
                    report(label)
                }

                // 3. Sync updated/missing covers for books already present on both devices.
                for (remoteCoverBook in plan.coversToDownload) {
                    val label = remoteCoverBook.title.ifBlank { remoteCoverBook.fileName }
                    report(label)
                    try {
                        val coverSha = remoteCoverBook.coverSha256 ?: continue
                        var coverBytes = 0L
                        val applied = catalogBuilder.installReceivedCover(
                            bookSha256 = remoteCoverBook.sha256,
                            expectedCoverSha256 = coverSha,
                            expectedSize = remoteCoverBook.coverSizeBytes,
                            extension = remoteCoverBook.coverExtension,
                            isCustom = remoteCoverBook.coverIsCustom,
                            metadataUpdatedAt = remoteCoverBook.metadataUpdatedAt
                        ) { tempFile ->
                            client.downloadToFile(
                                url = "$baseUrl/api/v1/covers/${remoteCoverBook.sha256}",
                                token = token,
                                target = tempFile
                            ) { read -> coverBytes = read }
                        }
                        if (applied) {
                            bytesTransferred += coverBytes
                            coversDownloaded++
                        }
                    } catch (error: CancellationException) {
                        throw error
                    } catch (error: Exception) {
                        Log.w(TAG, "LAN cover update download failed for $label: ${error.message}")
                        failed++
                    }
                    completedSteps++
                }

                for (localCoverBook in plan.coversToUpload) {
                    val label = localCoverBook.title.ifBlank { localCoverBook.fileName }
                    report(label)
                    try {
                        val entry = localLibrary.booksBySha256[localCoverBook.sha256] ?: continue
                        val coverFile = catalogBuilder.openCoverFile(entry.book) ?: continue
                        client.uploadCover(baseUrl, token, localCoverBook, coverFile)
                        bytesTransferred += coverFile.length()
                        coversUploaded++
                    } catch (error: CancellationException) {
                        throw error
                    } catch (error: Exception) {
                        Log.w(TAG, "LAN cover update upload failed for $label: ${error.message}")
                        failed++
                    }
                    completedSteps++
                }

                // 4. Sync folder covers for shared folders.
                for (remoteFolder in plan.folderCoversToDownload) {
                    try {
                        val encodedId = URLEncoder.encode(remoteFolder.folderId, "UTF-8")
                        var folderBytes = 0L
                        val applied = catalogBuilder.installReceivedFolderCover(
                            folderId = remoteFolder.folderId,
                            expectedCoverSha256 = remoteFolder.coverSha256,
                            expectedSize = remoteFolder.coverSizeBytes,
                            extension = remoteFolder.coverExtension,
                            updatedAt = remoteFolder.updatedAt
                        ) { tempFile ->
                            client.downloadToFile(
                                url = "$baseUrl/api/v1/folder-covers/$encodedId",
                                token = token,
                                target = tempFile
                            ) { read -> folderBytes = read }
                        }
                        if (applied) {
                            bytesTransferred += folderBytes
                            coversDownloaded++
                        }
                    } catch (error: CancellationException) {
                        throw error
                    } catch (error: Exception) {
                        Log.w(TAG, "LAN folder cover download failed: ${error.message}")
                        failed++
                    }
                    completedSteps++
                }

                for (localFolder in plan.folderCoversToUpload) {
                    try {
                        val coverFile = catalogBuilder.openFolderCoverFile(localFolder.folderId) ?: continue
                        client.uploadFolderCover(baseUrl, token, localFolder, coverFile)
                        bytesTransferred += coverFile.length()
                        coversUploaded++
                    } catch (error: CancellationException) {
                        throw error
                    } catch (error: Exception) {
                        Log.w(TAG, "LAN folder cover upload failed: ${error.message}")
                        failed++
                    }
                    completedSteps++
                }

                val stats = LanSyncStats(
                    booksDownloaded = booksDownloaded,
                    booksUploaded = booksUploaded,
                    coversDownloaded = coversDownloaded,
                    coversUploaded = coversUploaded,
                    booksSkipped = plan.unchangedBooks,
                    failedCount = failed
                )

                if (booksDownloaded > 0 || coversDownloaded > 0) {
                    WebdavSyncChanges.markLocalChanged(context)
                    if (triggerWebdavAfter && dataStoreManager.webdavConfig.first().enabled) {
                        webdavAutoSyncScheduler.scheduleImmediate()
                    }
                }

                val summary = if (!stats.transferredAnything && failed == 0) {
                    context.getString(R.string.lan_sync_result_up_to_date, peerName)
                } else {
                    context.getString(
                        R.string.lan_sync_result_summary,
                        peerName,
                        booksDownloaded,
                        booksUploaded,
                        coversDownloaded + coversUploaded,
                        failed
                    )
                }
                val finalState = if (failed > 0 && !stats.transferredAnything) {
                    LanSyncState.Failed(summary)
                } else {
                    LanSyncState.Succeeded(summary, stats)
                }
                _syncState.value = finalState
                finalState
            }
        } catch (error: CancellationException) {
            _syncState.value = LanSyncState.Idle
            throw error
        } catch (error: Exception) {
            Log.e(TAG, "LAN sync failed: ${error.message}", error)
            val msg = when {
                error is LanSyncException && error.statusCode == 403 ->
                    context.getString(R.string.lan_sync_error_wrong_pin)
                error is LanSyncException && error.statusCode == 429 ->
                    context.getString(R.string.lan_sync_error_pin_locked)
                else -> error.message ?: context.getString(R.string.lan_sync_failed_generic)
            }
            val failed = LanSyncState.Failed(msg)
            _syncState.value = failed
            failed
        } finally {
            client.setSocketFactory(null)
            syncMutex.unlock()
        }
    }

    companion object {
        private const val TAG = "LanSyncManager"
    }
}
