package com.huangder.lumibooks.data.sync.lan

import org.json.JSONArray
import org.json.JSONObject

enum class LanSyncDirection {
    BIDIRECTIONAL,
    PULL_ONLY,
    PUSH_ONLY
}

data class LanBookDescriptor(
    val sha256: String,
    val format: String,
    val sizeBytes: Long,
    val fileName: String,
    val title: String,
    val author: String,
    val createdAt: Long,
    val metadataUpdatedAt: Long,
    val isFavorite: Boolean = false,
    val isPinned: Boolean = false,
    val isHidden: Boolean = false,
    val isArchived: Boolean = false,
    val wantToReadAt: Long = 0L,
    val coverSha256: String? = null,
    val coverSizeBytes: Long = 0L,
    val coverExtension: String? = null,
    val coverIsCustom: Boolean = false,
    /** Set only for MARKDOWN books transferred as .mdpack archives. */
    val packSha256: String? = null,
    val packSizeBytes: Long = 0L
) {
    val identityKey: String get() = "${sha256.lowercase()}|${format.uppercase()}"
    val transferSizeBytes: Long get() = if (packSizeBytes > 0L) packSizeBytes else sizeBytes
    val transferSha256: String get() = packSha256?.takeIf { it.isNotBlank() } ?: sha256

    fun toJson(): JSONObject = JSONObject().apply {
        put("sha256", sha256.lowercase())
        put("format", format.uppercase())
        put("sizeBytes", sizeBytes)
        put("fileName", fileName)
        put("title", title)
        put("author", author)
        put("createdAt", createdAt)
        put("metadataUpdatedAt", metadataUpdatedAt)
        put("isFavorite", isFavorite)
        put("isPinned", isPinned)
        put("isHidden", isHidden)
        put("isArchived", isArchived)
        put("wantToReadAt", wantToReadAt)
        coverSha256?.let { put("coverSha256", it.lowercase()) }
        if (coverSizeBytes > 0L) put("coverSizeBytes", coverSizeBytes)
        coverExtension?.let { put("coverExtension", it.lowercase()) }
        if (coverIsCustom) put("coverIsCustom", true)
        packSha256?.let { put("packSha256", it.lowercase()) }
        if (packSizeBytes > 0L) put("packSizeBytes", packSizeBytes)
    }

    companion object {
        private val SHA256_REGEX = Regex("^[a-f0-9]{64}$")

        fun isValidSha256(value: String?): Boolean =
            value != null && SHA256_REGEX.matches(value.lowercase())

        fun fromJson(json: JSONObject): LanBookDescriptor {
            val sha = json.getString("sha256").lowercase()
            require(isValidSha256(sha)) { "Invalid book sha256" }
            val coverSha = json.optString("coverSha256").takeIf { it.isNotBlank() }?.lowercase()
            require(coverSha == null || isValidSha256(coverSha)) { "Invalid cover sha256" }
            val packSha = json.optString("packSha256").takeIf { it.isNotBlank() }?.lowercase()
            require(packSha == null || isValidSha256(packSha)) { "Invalid pack sha256" }
            return LanBookDescriptor(
                sha256 = sha,
                format = json.getString("format").uppercase(),
                sizeBytes = json.getLong("sizeBytes"),
                fileName = json.optString("fileName").ifBlank { "$sha.book" },
                title = json.optString("title"),
                author = json.optString("author"),
                createdAt = json.optLong("createdAt"),
                metadataUpdatedAt = json.optLong("metadataUpdatedAt", json.optLong("createdAt")),
                isFavorite = json.optBoolean("isFavorite", false),
                isPinned = json.optBoolean("isPinned", false),
                isHidden = json.optBoolean("isHidden", false),
                isArchived = json.optBoolean("isArchived", false),
                wantToReadAt = json.optLong("wantToReadAt", 0L),
                coverSha256 = coverSha,
                coverSizeBytes = json.optLong("coverSizeBytes", 0L),
                coverExtension = json.optString("coverExtension").takeIf { it.isNotBlank() }?.lowercase(),
                coverIsCustom = json.optBoolean("coverIsCustom", false),
                packSha256 = packSha,
                packSizeBytes = json.optLong("packSizeBytes", 0L)
            )
        }
    }
}

data class LanFolderCoverDescriptor(
    val folderId: String,
    val coverSha256: String,
    val coverSizeBytes: Long,
    val coverExtension: String,
    val updatedAt: Long
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("folderId", folderId)
        put("coverSha256", coverSha256.lowercase())
        put("coverSizeBytes", coverSizeBytes)
        put("coverExtension", coverExtension.lowercase())
        put("updatedAt", updatedAt)
    }

    companion object {
        fun fromJson(json: JSONObject): LanFolderCoverDescriptor {
            val sha = json.getString("coverSha256").lowercase()
            require(LanBookDescriptor.isValidSha256(sha)) { "Invalid folder cover sha256" }
            val folderId = json.getString("folderId")
            require(folderId.isNotBlank() && '/' !in folderId && '\\' !in folderId && ".." !in folderId) {
                "Invalid folderId"
            }
            return LanFolderCoverDescriptor(
                folderId = folderId,
                coverSha256 = sha,
                coverSizeBytes = json.getLong("coverSizeBytes"),
                coverExtension = json.optString("coverExtension", "jpg").lowercase(),
                updatedAt = json.optLong("updatedAt", 0L)
            )
        }
    }
}

data class LanCatalog(
    val protocolVersion: Int = PROTOCOL_VERSION,
    val deviceName: String,
    val books: List<LanBookDescriptor>,
    val folderCovers: List<LanFolderCoverDescriptor> = emptyList(),
    val folderIds: List<String> = emptyList()
) {
    fun toJson(): String = JSONObject().apply {
        put("protocolVersion", protocolVersion)
        put("deviceName", deviceName)
        put("books", JSONArray().apply { books.forEach { put(it.toJson()) } })
        put("folderCovers", JSONArray().apply { folderCovers.forEach { put(it.toJson()) } })
        put("folderIds", JSONArray(folderIds))
    }.toString()

    companion object {
        const val PROTOCOL_VERSION = 1

        fun fromJson(raw: String): LanCatalog {
            val root = JSONObject(raw)
            val version = root.optInt("protocolVersion", 0)
            require(version == PROTOCOL_VERSION) { "Unsupported LAN sync protocol version: $version" }
            val booksArr = root.optJSONArray("books") ?: JSONArray()
            val books = buildList(booksArr.length()) {
                for (i in 0 until booksArr.length()) {
                    add(LanBookDescriptor.fromJson(booksArr.getJSONObject(i)))
                }
            }
            val foldersArr = root.optJSONArray("folderCovers") ?: JSONArray()
            val folderCovers = buildList(foldersArr.length()) {
                for (i in 0 until foldersArr.length()) {
                    add(LanFolderCoverDescriptor.fromJson(foldersArr.getJSONObject(i)))
                }
            }
            val folderIdsArr = root.optJSONArray("folderIds")
            val folderIds = if (folderIdsArr != null) {
                buildList(folderIdsArr.length()) {
                    for (i in 0 until folderIdsArr.length()) {
                        folderIdsArr.optString(i).takeIf { it.isNotBlank() }?.let(::add)
                    }
                }
            } else {
                folderCovers.map { it.folderId }
            }
            return LanCatalog(
                protocolVersion = version,
                deviceName = root.optString("deviceName"),
                books = books,
                folderCovers = folderCovers,
                folderIds = folderIds
            )
        }
    }
}

data class LanPeerInfo(
    val protocolVersion: Int,
    val deviceName: String,
    val serverId: String,
    val bookCount: Int
)

data class LanPeer(
    val serviceName: String,
    val deviceName: String,
    val host: String,
    val port: Int,
    val serverId: String = "",
    val discoveredAt: Long = System.currentTimeMillis()
) {
    val endpoint: String get() = "$host:$port"
}

sealed interface LanServerState {
    data object Stopped : LanServerState
    data object Starting : LanServerState
    data class Running(
        val addresses: List<String>,
        val port: Int,
        val pin: String,
        val localBookCount: Int,
        val connectedPeerName: String? = null,
        val transferStatus: String? = null
    ) : LanServerState
    data class Error(val message: String) : LanServerState
}

data class LanSyncStats(
    val booksDownloaded: Int = 0,
    val booksUploaded: Int = 0,
    val coversDownloaded: Int = 0,
    val coversUploaded: Int = 0,
    val booksSkipped: Int = 0,
    val failedCount: Int = 0
) {
    val transferredAnything: Boolean
        get() = booksDownloaded > 0 || booksUploaded > 0 || coversDownloaded > 0 || coversUploaded > 0
}

sealed interface LanSyncState {
    data object Idle : LanSyncState
    data object Connecting : LanSyncState
    data class Running(
        val currentTitle: String,
        val done: Int,
        val total: Int,
        val bytesTransferred: Long = 0L
    ) : LanSyncState {
        val fraction: Float?
            get() = if (total > 0) (done.toFloat() / total).coerceIn(0f, 1f) else null
    }
    data class Succeeded(
        val summary: String,
        val stats: LanSyncStats,
        val finishedAt: Long = System.currentTimeMillis()
    ) : LanSyncState
    data class Failed(
        val message: String,
        val finishedAt: Long = System.currentTimeMillis()
    ) : LanSyncState
}

data class LanSyncPlan(
    val booksToDownload: List<LanBookDescriptor>,
    val booksToUpload: List<LanBookDescriptor>,
    val coversToDownload: List<LanBookDescriptor>,
    val coversToUpload: List<LanBookDescriptor>,
    val folderCoversToDownload: List<LanFolderCoverDescriptor>,
    val folderCoversToUpload: List<LanFolderCoverDescriptor>,
    val unchangedBooks: Int
) {
    val totalTransfers: Int
        get() = booksToDownload.size + booksToUpload.size +
            coversToDownload.size + coversToUpload.size +
            folderCoversToDownload.size + folderCoversToUpload.size
}

/**
 * Pure diff planner between two LumiBooks libraries.
 * Books are matched by content SHA-256 + format so LAN-synced books automatically
 * align with WebDAV content identities (`sha256-<hex>`) for annotations & reading progress.
 */
object LanSyncPlanner {
    fun plan(
        localBooks: List<LanBookDescriptor>,
        remoteBooks: List<LanBookDescriptor>,
        localFolderCovers: List<LanFolderCoverDescriptor> = emptyList(),
        remoteFolderCovers: List<LanFolderCoverDescriptor> = emptyList(),
        localFolderIds: Set<String> = localFolderCovers.mapTo(mutableSetOf()) { it.folderId },
        remoteFolderIds: Set<String> = remoteFolderCovers.mapTo(mutableSetOf()) { it.folderId },
        direction: LanSyncDirection = LanSyncDirection.BIDIRECTIONAL
    ): LanSyncPlan {
        val localByKey = localBooks.associateBy { it.identityKey }
        val remoteByKey = remoteBooks.associateBy { it.identityKey }
        val allowPull = direction == LanSyncDirection.BIDIRECTIONAL || direction == LanSyncDirection.PULL_ONLY
        val allowPush = direction == LanSyncDirection.BIDIRECTIONAL || direction == LanSyncDirection.PUSH_ONLY

        val booksToDownload = if (allowPull) {
            remoteBooks.filter { it.identityKey !in localByKey }
        } else emptyList()

        val booksToUpload = if (allowPush) {
            localBooks.filter { it.identityKey !in remoteByKey }
        } else emptyList()

        val coversToDownload = mutableListOf<LanBookDescriptor>()
        val coversToUpload = mutableListOf<LanBookDescriptor>()
        var unchanged = 0

        for ((key, local) in localByKey) {
            val remote = remoteByKey[key] ?: continue
            val localCover = local.coverSha256
            val remoteCover = remote.coverSha256
            when {
                localCover == remoteCover -> unchanged++
                localCover == null && remoteCover != null -> {
                    if (allowPull) coversToDownload += remote else unchanged++
                }
                localCover != null && remoteCover == null -> {
                    if (allowPush) coversToUpload += local else unchanged++
                }
                localCover != null && remoteCover != null -> {
                    when {
                        remote.metadataUpdatedAt > local.metadataUpdatedAt && allowPull -> coversToDownload += remote
                        local.metadataUpdatedAt > remote.metadataUpdatedAt && allowPush -> coversToUpload += local
                        remote.coverIsCustom && !local.coverIsCustom && allowPull -> coversToDownload += remote
                        local.coverIsCustom && !remote.coverIsCustom && allowPush -> coversToUpload += local
                        else -> unchanged++
                    }
                }
            }
        }

        val localFoldersById = localFolderCovers.associateBy { it.folderId }
        val remoteFoldersById = remoteFolderCovers.associateBy { it.folderId }
        val folderCoversToDownload = mutableListOf<LanFolderCoverDescriptor>()
        val folderCoversToUpload = mutableListOf<LanFolderCoverDescriptor>()

        if (allowPull) {
            for (remoteFolder in remoteFolderCovers) {
                if (remoteFolder.folderId !in localFolderIds) continue
                val localFolder = localFoldersById[remoteFolder.folderId]
                if (localFolder == null ||
                    (localFolder.coverSha256 != remoteFolder.coverSha256 && remoteFolder.updatedAt > localFolder.updatedAt)
                ) {
                    folderCoversToDownload += remoteFolder
                }
            }
        }
        if (allowPush) {
            for (localFolder in localFolderCovers) {
                val remoteFolder = remoteFoldersById[localFolder.folderId]
                if (remoteFolder == null) {
                    if (localFolder.folderId in remoteFolderIds) folderCoversToUpload += localFolder
                } else if (localFolder.coverSha256 != remoteFolder.coverSha256 && localFolder.updatedAt > remoteFolder.updatedAt) {
                    folderCoversToUpload += localFolder
                }
            }
        }

        return LanSyncPlan(
            booksToDownload = booksToDownload,
            booksToUpload = booksToUpload,
            coversToDownload = coversToDownload,
            coversToUpload = coversToUpload,
            folderCoversToDownload = folderCoversToDownload,
            folderCoversToUpload = folderCoversToUpload,
            unchangedBooks = unchanged
        )
    }
}
