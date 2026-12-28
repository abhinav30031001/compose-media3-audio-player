package com.ytmusic.clone.data.local

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.os.Environment
import android.util.Log
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import com.ytmusic.clone.data.model.Song
import com.ytmusic.clone.data.network.DefaultResolverChain
import com.ytmusic.clone.data.network.Resolved
import com.ytmusic.clone.data.network.VisionOsProfile
import com.ytmusic.clone.data.network.YouTubeExtractor
import com.ytmusic.clone.data.network.YoutubeRequests
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import java.util.concurrent.TimeUnit

object DownloadManager {
    private const val TAG = "DownloadManager"
    private val client = com.ytmusic.clone.data.network.SecureHttp.newBuilder(com.ytmusic.clone.data.network.PolicyScope.STREAM)
        .connectTimeout(25, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .callTimeout(0, TimeUnit.SECONDS)
        .build()

    // Downloads live in their own scope, so they keep going even if the player screen is closed.
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val gson = Gson()
    private const val INDEX_FILE = "downloaded_songs.json"
    private const val PENDING_BATCH_FILE = "pending_batch_queue.json"
    private const val AAD_NAME = "downloads_index"
    private const val MAX_DOWNLOAD_BYTES = 200L * 1024L * 1024L // 200 MB maximum cap per song (Task 5.2)
    private const val CHUNK_SIZE_BYTES = 4L * 1024L * 1024L   // 4 MB sequential Range chunks (matches MeTube)
    private const val FREE_SPACE_BUFFER = 50L * 1024L * 1024L  // 50 MB required free space buffer (Task 5.2)
    private const val PART_RETENTION_MS = 24L * 60L * 60L * 1000L // Keep interrupted .part files for 24h for resume
    private const val RATE_LIMIT_MSG = "Close the app. Turn on airplane mode for 10-15 seconds and come back !!"
    private enum class DownloadAttemptResult { OK, RETRYABLE, RATE_LIMITED }
    private enum class BatchOutcome { OK, SKIPPED_TRACK, NETWORK_ERROR, RATE_LIMITED }
    @Volatile private var loadFailed = false
    @Volatile private var indexVerified = false
    private val initStarted = AtomicBoolean(false)
    private val clearEpoch = AtomicLong(0L)
    private val activeJobs = ConcurrentHashMap<String, Job>()
    private val pendingIds = ConcurrentHashMap.newKeySet<String>()
    private val pauseRequested = AtomicBoolean(false)

    private val _pausedBatchCount = MutableStateFlow(0)
    val pausedBatchCount = _pausedBatchCount.asStateFlow()

    private val _downloadedSongs = MutableStateFlow<List<Song>>(emptyList())
    val downloadedSongs = _downloadedSongs.asStateFlow()

    private val _downloadProgress = MutableStateFlow<Map<String, Float>>(emptyMap())
    val downloadProgress = _downloadProgress.asStateFlow()

    private val _activeDownloadQueue = MutableStateFlow<List<Song>>(emptyList())
    val activeDownloadQueue = _activeDownloadQueue.asStateFlow()

    private val _totalDownloadedBytes = MutableStateFlow(0L)
    val totalDownloadedBytes = _totalDownloadedBytes.asStateFlow()

    private fun refreshTotalBytes(context: Context) {
        _totalDownloadedBytes.value = getTotalDownloadedBytes(context)
    }

    fun init(context: Context) {
        val appContext = context.applicationContext
        if (!initStarted.compareAndSet(false, true)) return
        scope.launch {
            migrateLegacyExternalStorage(appContext)
            loadDownloadedIndex(appContext)
            rescanOrphanedAudioFiles(appContext)
            _pausedBatchCount.value = loadPendingBatch(appContext).size
            refreshTotalBytes(appContext)
        }
    }

    private fun rescanOrphanedAudioFiles(context: Context) {
        try {
            val storage = getStorageDir(context)
            val files = storage.listFiles() ?: return
            val validAudio = files.filter {
                it.isFile &&
                    !it.name.endsWith(".part") &&
                    !it.name.endsWith(".part.meta") &&
                    !it.name.endsWith(".jpg", ignoreCase = true) &&
                    it.name != INDEX_FILE &&
                it.name != PENDING_BATCH_FILE
            }
            if (validAudio.isEmpty()) return

            val currentIds = _downloadedSongs.value.map { it.id }.toSet()
            val recovered = mutableListOf<Song>()
            val idRegex = Regex("^[A-Za-z0-9_-]{11}$")

            for (f in validAudio) {
                val id = f.name.substringBeforeLast(".")
                if (idRegex.matches(id) && !currentIds.contains(id) && isValidAudioHeader(f, expectedExtension = f.extension.lowercase(Locale.US))) {
                    val ext = f.extension.lowercase()
                    val fmt = if (ext == "opus") "Opus (Offline)" else "AAC (Offline)"
                    recovered.add(
                        Song(
                            id = id,
                            title = "Downloaded Track ($id)",
                            artist = "Offline Music",
                            durationSeconds = 0L,
                            thumbnailUrl = "",
                            isDownloaded = true,
                            localFilePath = f.absolutePath,
                            format = fmt
                        )
                    )
                }
            }

            if (recovered.isNotEmpty() && indexVerified && !loadFailed) {
                synchronized(this) {
                    val existing = _downloadedSongs.value.map { it.id }.toSet()
                    val toAdd = recovered.filter { it.id !in existing }
                    if (toAdd.isNotEmpty()) {
                        _downloadedSongs.value = _downloadedSongs.value + toAdd
                        saveDownloadedIndex(context)
                        Log.i(TAG, "Re-scanned and recovered ${toAdd.size} orphaned offline tracks")
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Re-scan orphan error: ${e.javaClass.simpleName}")
        }
    }

    /**
     * Phase 5.1: Store downloads in private internal storage (noBackupFilesDir)
     * instead of getExternalFilesDir.
     */
    fun getStorageDir(context: Context): File {
        val dir = File(context.applicationContext.noBackupFilesDir, "YTMusicOffline")
        if (!dir.exists()) {
            dir.mkdirs()
        }
        return dir
    }

    /**
     * Phase 5.2: Directory traversal defense. Verifies canonical path strictly
     * resides within the dedicated internal storage folder.
     */
    fun isPathInStorage(context: Context, file: File): Boolean {
        return try {
            val fileCanonical = file.canonicalPath
            val storageCanonical = getStorageDir(context).canonicalPath
            fileCanonical == storageCanonical || fileCanonical.startsWith(storageCanonical + File.separator)
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Phase 5.1: Automatic migration on first launch from legacy external storage
     * to private internal noBackupFilesDir.
     */
    private fun migrateLegacyExternalStorage(context: Context) {
        try {
            val legacyDir = File(context.getExternalFilesDir(Environment.DIRECTORY_MUSIC), "YTMusicOffline")
            if (!legacyDir.exists()) return

            val targetDir = getStorageDir(context)
            val files = legacyDir.listFiles() ?: return

            for (legacyFile in files) {
                if (!legacyFile.isFile) continue
                val destFile = File(targetDir, legacyFile.name)
                try {
                    legacyFile.copyTo(destFile, overwrite = true)
                    if (destFile.exists() && destFile.length() == legacyFile.length()) {
                        legacyFile.delete()
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Legacy migration error for ${legacyFile.name}: ${e.javaClass.simpleName}")
                }
            }

            if (legacyDir.listFiles()?.isEmpty() == true) {
                legacyDir.delete()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Legacy migration error: ${e.javaClass.simpleName}")
        }
    }

    private fun getIndexFile(context: Context): File {
        val internalFile = File(context.applicationContext.filesDir, INDEX_FILE)
        if (!internalFile.exists()) {
            val legacyFile = File(getStorageDir(context), INDEX_FILE)
            if (legacyFile.exists()) {
                try {
                    legacyFile.copyTo(internalFile, overwrite = true)
                    legacyFile.delete()
                } catch (_: Exception) {}
            }
        }
        return internalFile
    }

    private fun loadDownloadedIndex(context: Context) {
        // Preserve recent .part/.part.meta files for resume; only remove stale ones (>24h old)
        val staleCutoff = System.currentTimeMillis() - PART_RETENTION_MS
        getStorageDir(context).listFiles()?.filter {
            (it.name.endsWith(".part") || it.name.endsWith(".part.meta")) && it.lastModified() < staleCutoff
        }?.forEach { it.delete() }

        val file = getIndexFile(context)
        if (!file.exists()) {
            loadFailed = false
            indexVerified = true
            return
        }
        if (file.exists()) {
            try {
                val rawBytes = SafeAtomicFile.readBytes(file)
                val plainText = when (val dec = LocalCrypto.decryptResult(rawBytes, AAD_NAME)) {
                    is DecryptResult.Success -> dec.plainText
                    is DecryptResult.KeyUnavailable -> {
                        loadFailed = true
                        indexVerified = false
                        Log.w(TAG, "Keystore temporarily unavailable for downloads index, leaving file intact")
                        _downloadedSongs.value = emptyList()
                        return
                    }
                    is DecryptResult.Corrupt, DecryptResult.Empty -> {
                        loadFailed = true
                        indexVerified = false
                        val corruptFile = File(file.parentFile, "${file.name}.corrupt")
                        if (!corruptFile.exists()) {
                            file.renameTo(corruptFile)
                        }
                        Log.w(TAG, "Downloads index unreadable/corrupt, preserving backup")
                        _downloadedSongs.value = emptyList()
                        return
                    }
                }
                loadFailed = false
                indexVerified = true
                val type = object : TypeToken<List<Song>>() {}.type
                val list: List<Song> = gson.fromJson(plainText, type) ?: emptyList()
                val storageDir = getStorageDir(context)
                var needsResave = false

                val valid = list.mapNotNull { s ->
                    val path = s.localFilePath ?: return@mapNotNull null
                    var f = File(path)
                    // If path was in old external storage, remap to new internal storage location
                    if (!f.exists() && File(storageDir, f.name).exists()) {
                        f = File(storageDir, f.name)
                        needsResave = true
                    }
                    if (f.exists() && isPathInStorage(context, f)) {
                        s.copy(
                            localFilePath = f.absolutePath,
                            thumbnailUrl = com.ytmusic.clone.data.model.ThumbnailUtils.upgrade(s.thumbnailUrl)
                        )
                    } else {
                        needsResave = true
                        null
                    }
                }
                _downloadedSongs.value = valid
                if (needsResave) {
                    saveDownloadedIndex(context)
                }
            } catch (e: Exception) {
                loadFailed = true
                indexVerified = false
                val corruptFile = File(file.parentFile, "${file.name}.corrupt")
                if (!corruptFile.exists()) {
                    try { file.renameTo(corruptFile) } catch (_: Exception) {}
                }
                Log.w(TAG, "Failed to load downloads index (${e.javaClass.simpleName}), preserving index")
                _downloadedSongs.value = emptyList()
            }
        }
    }

    private fun saveDownloadedIndex(context: Context) {
        if (!indexVerified || loadFailed) {
            Log.w(TAG, "Skipping save: index not verified or loadFailed=$loadFailed")
            return
        }
        val file = getIndexFile(context)
        val json = gson.toJson(_downloadedSongs.value)
        try {
            val encrypted = LocalCrypto.encrypt(json, AAD_NAME)
            SafeAtomicFile.writeBytes(file, encrypted)
        } catch (e: CryptoUnavailableException) {
            Log.w(TAG, e.javaClass.simpleName)
        } catch (e: Exception) {
            Log.w(TAG, e.javaClass.simpleName)
        }
    }

    /**
     * Phase 5.2: Magic byte validation before saving/registering downloads.
     * Rejects corrupted or non-audio files.
     */
    fun isValidAudioHeader(file: File, expectedExtension: String? = null): Boolean {
        if (!file.exists() || file.length() < 12) return false
        return try {
            file.inputStream().use { stream ->
                val header = ByteArray(64)
                val read = stream.read(header)
                if (read < 12) return false

                // ---- Security Blacklist: Instantly drop executable code, APKs, or scripts ----
                // 1. Linux / Android ELF binary: \x7fELF
                if (header[0] == 0x7F.toByte() && header[1] == 0x45.toByte() && header[2] == 0x4C.toByte() && header[3] == 0x46.toByte()) return false
                // 2. ZIP / Android APK archive: PK\x03\x04
                if (header[0] == 0x50.toByte() && header[1] == 0x4B.toByte() && header[2] == 0x03.toByte() && header[3] == 0x04.toByte()) return false
                // 3. Shell script: #!
                if (header[0] == 0x23.toByte() && header[1] == 0x21.toByte()) return false
                // 4. Windows PE binary: MZ
                if (header[0] == 0x4D.toByte() && header[1] == 0x5A.toByte()) return false
                // 5. HTML/XML/SVG script injection: <?xml, <!DOCTYPE, <html
                val prefix4 = String(header, 0, 4, Charsets.US_ASCII).lowercase()
                if (prefix4 == "<?xm" || prefix4 == "<!do" || prefix4.startsWith("<ht")) return false

                // ---- Deep Container Validation ----
                val isOgg = header[0] == 0x4F.toByte() &&
                        header[1] == 0x67.toByte() &&
                        header[2] == 0x67.toByte() &&
                        header[3] == 0x53.toByte() && read >= 16
                val isWebm = (header[0].toInt() and 0xFF) == 0x1A &&
                        (header[1].toInt() and 0xFF) == 0x45 &&
                        (header[2].toInt() and 0xFF) == 0xDF &&
                        (header[3].toInt() and 0xFF) == 0xA3
                val isMp4 = read >= 12 && String(header, 4, 4, Charsets.US_ASCII) == "ftyp"

                when (expectedExtension?.lowercase(Locale.US)) {
                    "opus" -> isOgg || isWebm
                    "m4a" -> isMp4
                    else -> isOgg || isWebm || isMp4
                }
            }
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Starts a download in the background. [onComplete] is ALWAYS called on the main thread
     * so showing a Toast or updating UI never crashes.
     */
    fun downloadSong(context: Context, song: Song, onComplete: (Boolean) -> Unit) {
        val appContext = context.applicationContext
        val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())

        val myEpoch: Long
        synchronized(this) {
            if (isSongDownloaded(song.id) || !pendingIds.add(song.id)) {
                val already = isSongDownloaded(song.id)
                mainHandler.post { onComplete(already) }
                return
            }
            myEpoch = clearEpoch.get()
            setProgress(song.id, 0.01f)
            _activeDownloadQueue.update { list -> if (list.none { it.id == song.id }) list + song else list }
        }
        DownloadForegroundService.start(appContext)
        val job = scope.launch {
            var failReason: String? = null
            val ok = try {
                doDownloadWithRetry(appContext, song, myEpoch, onFailureReason = { r -> failReason = r }) == BatchOutcome.OK
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                Log.e(TAG, "Download failed for ${song.title}", e)
                failReason = when (e) { is java.net.UnknownHostException -> "No internet connection"; is java.net.SocketTimeoutException -> "Download timed out"; is java.io.IOException -> "Network interrupted"; else -> "Download failed" }
                false
            } finally {
                activeJobs.remove(song.id)
                pendingIds.remove(song.id)
                clearProgress(song.id)
                _activeDownloadQueue.update { list -> list.filter { it.id != song.id } }
            }
            if (clearEpoch.get() != myEpoch) return@launch
            mainHandler.post {
                try {
                    if (!ok) {
                        val msg = failReason ?: "Offline download not available for this track (progressive stream unavailable)"
                        android.widget.Toast.makeText(appContext, msg, android.widget.Toast.LENGTH_LONG).show()
                    }
                    onComplete(ok)
                } catch (_: Exception) {}
            }
        }
        activeJobs[song.id] = job
    }

    /**
     * Downloads many songs one after another with smart pacing.
     * Includes a 1.5s breather between downloads so YouTube never triggers burst rate limiting.
     */
    fun downloadAll(context: Context, songs: List<Song>): Int {
        val appContext = context.applicationContext
        val todo: List<Song>
        val myEpoch: Long
        val initialSnapshot: List<Song>
        synchronized(this) {
            pauseRequested.set(false)
            _pausedBatchCount.value = 0
            myEpoch = clearEpoch.get()
            todo = songs.distinctBy { it.id }.filter {
                !isSongDownloaded(it.id) && pendingIds.add(it.id)
            }
            if (todo.isEmpty()) return 0
            _activeDownloadQueue.update { list -> (list + todo).distinctBy { it.id } }
            todo.forEach { setProgress(it.id, 0.01f) }
            initialSnapshot = _activeDownloadQueue.value
        }
        DownloadForegroundService.start(appContext)
        val batchKey = "__batch_${myEpoch}_${System.nanoTime()}"
        val job = scope.launch {
            if (clearEpoch.get() == myEpoch) {
                savePendingBatch(appContext, initialSnapshot)
            }
            var rateLimited = false
            var consecutiveFailures = 0
            var completedCount = 0
            var lastWaveCompleted = 0
            try {
                for ((index, s) in todo.withIndex()) {
                    if (clearEpoch.get() != myEpoch || rateLimited || pauseRequested.get()) break
                    if (index > 0) {
                        val pauseMs = if (completedCount > 0 && completedCount % 10 == 0 && completedCount != lastWaveCompleted) {
                            lastWaveCompleted = completedCount
                            4000L + kotlin.random.Random.nextLong(0L, 2000L)
                        } else {
                            1500L + kotlin.random.Random.nextLong(0L, 900L)
                        }
                        delay(pauseMs)
                    }
                    if (clearEpoch.get() != myEpoch || rateLimited || pauseRequested.get()) break
                    try {
                        when (
                            doDownloadWithRetry(
                                context = appContext,
                                song = s,
                                epoch = myEpoch,
                                onRateLimited = { rateLimited = true }
                            )
                        ) {
                            BatchOutcome.OK -> {
                                consecutiveFailures = 0
                                completedCount++
                            }
                            BatchOutcome.SKIPPED_TRACK -> {
                                Log.i(TAG, "Skipping unavailable track in batch: ${s.title}")
                            }
                            BatchOutcome.RATE_LIMITED -> {
                                rateLimited = true
                            }
                            BatchOutcome.NETWORK_ERROR -> {
                                consecutiveFailures++
                            }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        consecutiveFailures++
                        Log.e(TAG, "Batch download failed for ${s.title}", e)
                    } finally {
                        pendingIds.remove(s.id)
                        clearProgress(s.id)
                        var remainingAfter: List<Song> = emptyList()
                        _activeDownloadQueue.update { list ->
                            val updated = list.filter { it.id != s.id }
                            remainingAfter = updated
                            updated
                        }
                        if (!rateLimited && consecutiveFailures < 3 && !pauseRequested.get() && clearEpoch.get() == myEpoch) {
                            savePendingBatch(appContext, remainingAfter)
                        }
                    }
                    if (rateLimited) {
                        android.os.Handler(android.os.Looper.getMainLooper()).post {
                            try {
                                android.widget.Toast.makeText(appContext, RATE_LIMIT_MSG, android.widget.Toast.LENGTH_LONG).show()
                            } catch (_: Exception) {}
                        }
                        break
                    }
                    if (consecutiveFailures >= 3) {
                        Log.w(TAG, "Aborting batch download after $consecutiveFailures consecutive network failures")
                        android.os.Handler(android.os.Looper.getMainLooper()).post {
                            try {
                                android.widget.Toast.makeText(
                                    appContext,
                                    "Downloads paused — connection interrupted. Try again later.",
                                    android.widget.Toast.LENGTH_LONG
                                ).show()
                            } catch (_: Exception) {}
                        }
                        break
                    }
                }
            } finally {
                activeJobs.remove(batchKey)
                todo.forEach {
                    pendingIds.remove(it.id)
                    clearProgress(it.id)
                }
                var stillRemaining: List<Song> = emptyList()
                _activeDownloadQueue.update { list ->
                    val todoIds = todo.map { it.id }.toSet()
                    val updated = list.filter { it.id !in todoIds }
                    stillRemaining = updated
                    updated
                }
                if (clearEpoch.get() == myEpoch) {
                    if (pauseRequested.get()) {
                        // pauseActiveDownloads() already set _pausedBatchCount and queued persistence
                    } else if (rateLimited || consecutiveFailures >= 3) {
                        _pausedBatchCount.value = loadPendingBatch(appContext).size
                    } else if (stillRemaining.isEmpty()) {
                        clearPendingBatch(appContext)
                        _pausedBatchCount.value = 0
                    } else {
                        savePendingBatch(appContext, stillRemaining)
                    }
                }
            }
        }
        activeJobs[batchKey] = job
        return todo.size
    }

    private fun setProgress(id: String, value: Float) {
        _downloadProgress.update { old -> old.toMutableMap().also { it[id] = value.coerceIn(0f, 1f) } }
    }

    private fun clearProgress(id: String) {
        _downloadProgress.update { old -> old.toMutableMap().also { it.remove(id) } }
    }

    private suspend fun doDownloadWithRetry(
        context: Context,
        song: Song,
        epoch: Long,
        onFailureReason: (String) -> Unit = {},
        onRateLimited: () -> Unit = {}
    ): BatchOutcome {
        val maxAttempts = 2
        var sawStreamRetry = false

        for (attempt in 1..maxAttempts) {
            if (clearEpoch.get() != epoch || pauseRequested.get()) return BatchOutcome.SKIPPED_TRACK
            var lastTierWideReason: String? = null
            val resolved = DefaultResolverChain.instance.resolve(
                videoId = song.id,
                progressiveOnly = true,
                recordBreaker = true,
                skipVideoMemory = true,
                forceFreshPlayer = (attempt > 1),
                allowOpenFallback = false,
                onTierWideReason = { reason -> lastTierWideReason = reason }
            )

            if (resolved == null) {
                val breakerOpen = com.ytmusic.clone.data.network.TierCircuitBreaker.getState(
                    com.ytmusic.clone.data.network.VisionOsProgressiveResolver.TIER_ID
                ) == com.ytmusic.clone.data.network.CircuitState.OPEN
                val hit429 = lastTierWideReason?.contains(Regex("\\b429\\b")) == true
                val hit403 = lastTierWideReason?.contains(Regex("\\b403\\b")) == true
                if (breakerOpen || hit429) {
                    Log.w(TAG, "Download aborted: breakerOpen=$breakerOpen hit429=$hit429 reason=$lastTierWideReason")
                    onFailureReason(RATE_LIMIT_MSG)
                    onRateLimited()
                    return BatchOutcome.RATE_LIMITED
                }
                if (hit403) {
                    Log.w(TAG, "Skipping track after HTTP 403 without forceFreshPlayer retry: ${song.title}")
                    onFailureReason("Offline download blocked for this track (HTTP 403)")
                    return BatchOutcome.SKIPPED_TRACK
                }
                Log.w(TAG, "Download: no progressive stream resolved on attempt $attempt")
                onFailureReason("Offline download not available for this track (progressive stream unavailable)")
                if (attempt < maxAttempts) {
                    delay(1500L + kotlin.random.Random.nextLong(0L, 1000L))
                }
                continue
            }

            if (resolved !is Resolved.Progressive || resolved.url.contains(".m3u8")) {
                Log.w(TAG, "Download rejected: progressive required, got HLS/m3u8")
                onFailureReason("Offline download not available for this track (HLS stream only)")
                return BatchOutcome.SKIPPED_TRACK
            }

            when (tryDownloadStream(context, song, resolved, epoch)) {
                DownloadAttemptResult.OK -> return BatchOutcome.OK
                DownloadAttemptResult.RATE_LIMITED -> {
                    onFailureReason(RATE_LIMIT_MSG)
                    onRateLimited()
                    return BatchOutcome.RATE_LIMITED
                }
                DownloadAttemptResult.RETRYABLE -> {
                    sawStreamRetry = true
                    Log.w(TAG, "Download write failed for ${song.title} -> retry attempt $attempt/$maxAttempts")
                    onFailureReason("Download network interrupted - please try again")
                    if (attempt < maxAttempts) {
                        delay(2000L + kotlin.random.Random.nextLong(0L, 1200L))
                    }
                }
            }
        }

        return if (sawStreamRetry) BatchOutcome.NETWORK_ERROR else BatchOutcome.SKIPPED_TRACK
    }

    private suspend fun tryDownloadStream(
        context: Context,
        song: Song,
        resolved: Resolved.Progressive,
        epoch: Long
    ): DownloadAttemptResult {
        val cleanId = song.id.filter { it.isLetterOrDigit() || it == '-' || it == '_' }
        if (cleanId.isEmpty()) return DownloadAttemptResult.RETRYABLE
        com.ytmusic.clone.data.network.UrlPolicy.verifyOrThrow(resolved.url, com.ytmusic.clone.data.network.PolicyScope.STREAM)
        val extension = if (resolved.format.contains("Opus", ignoreCase = true) || resolved.mime.contains("opus")) "opus" else "m4a"
        val storage = getStorageDir(context)
        val targetFile = File(storage, "$cleanId.$extension")
        val partFile = File(storage, "$cleanId.$extension.part")
        val metaFile = File(storage, "$cleanId.$extension.part.meta")

        val currentItag = resolved.url.toHttpUrlOrNull()?.queryParameter("itag")?.trim().orEmpty()
        var startByte = 0L
        var storedEtag: String? = null
        if (partFile.exists()) {
            if (metaFile.exists()) {
                val metaLines = runCatching { metaFile.readText(Charsets.UTF_8).lines() }.getOrDefault(emptyList())
                val isV2 = metaLines.any { it.trim() == "V:2" }
                val storedItag = metaLines.firstOrNull { it.startsWith("ITAG:") }?.substringAfter(":")?.trim()
                val itagMatches = currentItag.isNotEmpty() && !storedItag.isNullOrBlank() && storedItag == currentItag
                if (isV2 && itagMatches) {
                    startByte = partFile.length()
                    storedEtag = metaLines.firstOrNull { it.startsWith("ETAG:") }?.substringAfter(":")?.trim()?.takeIf { it.isNotBlank() }
                } else {
                    Log.i(TAG, "Discarding incompatible .part/.meta (v2=$isV2, itagMatch=$itagMatches)")
                    partFile.delete()
                    metaFile.delete()
                }
            } else {
                Log.i(TAG, "Discarding orphaned .part without .meta")
                partFile.delete()
            }
        }

        var offset = startByte
        var expectedTotal = -1L
        var lastShown = 0f
        var checkedSpaceAndCap = false
        var chunkRetries = 0
        val buffer = ByteArray(64 * 1024)

        try {
            while (expectedTotal < 0L || offset < expectedTotal) {
                if (pauseRequested.get()) {
                    return DownloadAttemptResult.RETRYABLE
                }
                if (clearEpoch.get() != epoch) {
                    partFile.delete()
                    metaFile.delete()
                    return DownloadAttemptResult.RETRYABLE
                }

                val reqBuilder = YoutubeRequests.build(
                    url = resolved.url,
                    position = offset,
                    length = CHUNK_SIZE_BYTES,
                    userAgent = resolved.userAgent
                ).newBuilder()
                    .header("Accept-Encoding", "identity")
                if (offset > 0L && storedEtag != null) {
                    reqBuilder.header("If-Range", storedEtag)
                }

                val chunkResult = try {
                    client.newCall(reqBuilder.build()).execute().use { response ->
                        val code = response.code
                        if (code == 416 && offset > 0L && partFile.exists()) {
                            val contentRange = response.header("Content-Range")
                            val remoteTotal = contentRange?.substringAfterLast('/')?.trim()?.toLongOrNull()
                            if (clearEpoch.get() != epoch) return DownloadAttemptResult.RETRYABLE
                            if (remoteTotal != null && offset == remoteTotal && isValidAudioHeader(partFile, expectedExtension = extension)) {
                                Log.i(TAG, "HTTP 416 with complete .part ($offset bytes), promoting to final file")
                                expectedTotal = offset
                                return@use "DONE"
                            }
                            Log.w(TAG, "Stale/mismatched .part on HTTP 416 (local=$offset, remote=$remoteTotal); deleting for fresh retry")
                            partFile.delete()
                            metaFile.delete()
                            return DownloadAttemptResult.RETRYABLE
                        }
                        if (code == 429 || code == 403) {
                            Log.w(TAG, "Download rate-limited / blocked: HTTP $code from ${resolved.tierId} at offset $offset")
                            return DownloadAttemptResult.RATE_LIMITED
                        }
                        if (code != 200 && code != 206) {
                            Log.w(TAG, "Download HTTP $code from ${resolved.tierId} at offset $offset")
                            return DownloadAttemptResult.RETRYABLE
                        }

                        val appendMode = (code == 206 && offset > 0L)
                        var crTotal: Long? = null
                        if (code == 206) {
                            val cr = response.header("Content-Range")
                            val crStart = cr?.substringAfter("bytes ", "")?.substringBefore("-", "")?.trim()?.toLongOrNull()
                            crTotal = cr?.substringAfterLast("/", "")?.trim()?.toLongOrNull()
                            if (crStart == null || crStart != offset || (crTotal != null && crTotal < offset)) {
                                Log.w(TAG, "HTTP 206 Content-Range mismatch (expected start=$offset, header=$cr); resetting .part")
                                partFile.delete()
                                metaFile.delete()
                                return DownloadAttemptResult.RETRYABLE
                            }
                            if (crTotal != null && crTotal > 0L) {
                                expectedTotal = crTotal
                            }
                        }

                        val body = response.body ?: return DownloadAttemptResult.RETRYABLE
                        val bodyLen = body.contentLength()
                        if (code == 200) {
                            // Server ignored Range: restart cleanly from byte 0 and stream full body
                            offset = 0L
                            expectedTotal = if (bodyLen > 0L) bodyLen else -1L
                            if (partFile.exists()) partFile.delete()
                            if (metaFile.exists()) metaFile.delete()
                            lastShown = 0f
                            checkedSpaceAndCap = false
                        } else if (expectedTotal <= 0L && bodyLen > 0L) {
                            expectedTotal = if (offset <= Long.MAX_VALUE - bodyLen) offset + bodyLen else Long.MAX_VALUE
                        }

                        if (!checkedSpaceAndCap && expectedTotal > 0L) {
                            if (expectedTotal > MAX_DOWNLOAD_BYTES) {
                                Log.w(TAG, "Download rejected: size ($expectedTotal bytes) exceeds 200 MB cap")
                                return DownloadAttemptResult.RETRYABLE
                            }
                            val remainingToWrite = (expectedTotal - offset).coerceAtLeast(0L)
                            val usable = storage.usableSpace
                            val requiredSpace = if (remainingToWrite <= Long.MAX_VALUE - FREE_SPACE_BUFFER) {
                                remainingToWrite + FREE_SPACE_BUFFER
                            } else {
                                Long.MAX_VALUE
                            }
                            if (remainingToWrite > 0L && usable < requiredSpace) {
                                Log.w(TAG, "Not enough free storage space: $usable bytes free")
                                val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
                                mainHandler.post {
                                    android.widget.Toast.makeText(context.applicationContext, "Not enough free storage space for download", android.widget.Toast.LENGTH_LONG).show()
                                }
                                return DownloadAttemptResult.RETRYABLE
                            }
                            checkedSpaceAndCap = true
                        }

                        // Persist V:2 resume metadata atomically and keep ETag updated for subsequent chunks
                        val respEtag = response.header("ETag")?.takeIf { it.isNotBlank() }
                        if (respEtag != null) storedEtag = respEtag
                        if (!appendMode || !metaFile.exists()) {
                            val metaContent = buildString {
                                appendLine("V:2")
                                if (currentItag.isNotEmpty()) appendLine("ITAG:$currentItag")
                                storedEtag?.let { appendLine("ETAG:$it") }
                            }
                            try { SafeAtomicFile.writeBytes(metaFile, metaContent.toByteArray(Charsets.UTF_8)) } catch (_: Exception) {}
                        }

                        var chunkWritten = 0L
                        body.byteStream().use { input ->
                            FileOutputStream(partFile, appendMode).use { output ->
                                var n: Int
                                while (input.read(buffer).also { n = it } != -1) {
                                    if (pauseRequested.get()) {
                                        return DownloadAttemptResult.RETRYABLE
                                    }
                                    if (clearEpoch.get() != epoch) {
                                        partFile.delete()
                                        metaFile.delete()
                                        return DownloadAttemptResult.RETRYABLE
                                    }
                                    output.write(buffer, 0, n)
                                    offset += n
                                    chunkWritten += n

                                    if (offset > MAX_DOWNLOAD_BYTES) {
                                        Log.w(TAG, "Download aborted: exceeded 200 MB cap")
                                        partFile.delete()
                                        metaFile.delete()
                                        return DownloadAttemptResult.RETRYABLE
                                    }

                                    if (expectedTotal > 0L) {
                                        val p = offset.toFloat() / expectedTotal.toFloat()
                                        if (p - lastShown >= 0.01f) {
                                            lastShown = p
                                            setProgress(song.id, p)
                                        }
                                    }
                                }
                            }
                        }

                        chunkRetries = 0
                        if (code == 200) {
                            if (expectedTotal > 0L && offset < expectedTotal) return DownloadAttemptResult.RETRYABLE
                            expectedTotal = offset
                            "DONE"
                        } else {
                            if (chunkWritten == 0L) {
                                return DownloadAttemptResult.RETRYABLE
                            }
                            if (expectedTotal < 0L) {
                                // Unknown total size on 206: finished when a chunk returns less than requested
                                if (chunkWritten < CHUNK_SIZE_BYTES) {
                                    expectedTotal = offset
                                    "DONE"
                                } else {
                                    "NEXT"
                                }
                            } else if (offset >= expectedTotal) {
                                "DONE"
                            } else {
                                "NEXT"
                            }
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (clearEpoch.get() == epoch && !pauseRequested.get() && chunkRetries < 1) {
                        chunkRetries++
                        Log.w(TAG, "Transient chunk error at offset $offset on ${resolved.tierId}: ${e.javaClass.simpleName} -> retrying chunk once")
                        delay(500L)
                        "NEXT"
                    } else {
                        Log.w(TAG, "Download attempt error on ${resolved.tierId}: ${e.javaClass.simpleName}")
                        return DownloadAttemptResult.RETRYABLE
                    }
                }

                if (chunkResult == "DONE") break
            }

            if (expectedTotal > 0L && offset < expectedTotal) return DownloadAttemptResult.RETRYABLE
            if (offset == 0L) return DownloadAttemptResult.RETRYABLE

            // Phase 5.2: Validate audio file header magic bytes before registering download
            if (!isValidAudioHeader(partFile, expectedExtension = extension)) {
                Log.w(TAG, "Audio magic byte validation failed for ${song.title}")
                partFile.delete()
                metaFile.delete()
                return DownloadAttemptResult.RETRYABLE
            }

            if (clearEpoch.get() != epoch) {
                partFile.delete()
                metaFile.delete()
                return DownloadAttemptResult.RETRYABLE
            }
            val renamed = partFile.renameTo(targetFile) || run {
                if (targetFile.exists()) targetFile.delete()
                partFile.renameTo(targetFile)
            }
            if (!renamed) return DownloadAttemptResult.RETRYABLE
            if (metaFile.exists()) metaFile.delete()
            // Clean up any opposite-extension leftover .part/.part.meta from a prior failed attempt
            val otherExt = if (extension == "opus") "m4a" else "opus"
            File(storage, "$cleanId.$otherExt.part").takeIf { it.exists() }?.delete()
            File(storage, "$cleanId.$otherExt.part.meta").takeIf { it.exists() }?.delete()
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Log.w(TAG, "Download attempt error on ${resolved.tierId}: ${e.javaClass.simpleName}")
            return DownloadAttemptResult.RETRYABLE
        }

        val updatedSong = song.copy(
            isDownloaded = true,
            localFilePath = targetFile.absolutePath,
            thumbnailUrl = com.ytmusic.clone.data.model.ThumbnailUtils.upgrade(song.thumbnailUrl),
            format = resolved.format,
            loudnessDb = resolved.loudnessDb
        )
        synchronized(this) {
            if (clearEpoch.get() != epoch) {
                targetFile.delete()
                return DownloadAttemptResult.RETRYABLE
            }
            val list = _downloadedSongs.value.toMutableList()
            list.removeAll { it.id == song.id }
            list.add(updatedSong)
            _downloadedSongs.value = list
            saveDownloadedIndex(context)
        }
        if (clearEpoch.get() == epoch) {
            refreshTotalBytes(context)
            scope.launch {
                runCatching { com.ytmusic.clone.data.network.LyricsRepository.cacheForOffline(updatedSong, lrcLibOnly = true) }
            }
        }
        return DownloadAttemptResult.OK
    }

    fun isSongDownloaded(songId: String): Boolean {
        return _downloadedSongs.value.any { it.id == songId }
    }

    fun isDownloaded(songId: String): Boolean = isSongDownloaded(songId)

    fun deleteSong(context: Context, songId: String) {
        synchronized(this) {
            val song = _downloadedSongs.value.find { it.id == songId } ?: return
            song.localFilePath?.let {
                val file = File(it)
                if (file.exists() && isPathInStorage(context, file)) file.delete()
            }
            val cleanId = songId.filter { it.isLetterOrDigit() || it == '-' || it == '_' }
            if (cleanId.isNotEmpty()) {
                val coverFile = File(getStorageDir(context), "$cleanId.jpg")
                if (coverFile.exists() && isPathInStorage(context, coverFile)) coverFile.delete()
            }
            com.ytmusic.clone.data.network.LyricsRepository.removeCached(songId)
            val currentList = _downloadedSongs.value.toMutableList()
            currentList.removeAll { it.id == songId }
            _downloadedSongs.value = currentList
            saveDownloadedIndex(context)
        }
        refreshTotalBytes(context)
    }

    // ---------- Storage Calculation & Management ----------

    fun getTotalDownloadedBytes(context: Context): Long {
        val dir = getStorageDir(context)
        val files = dir.listFiles() ?: return 0L
        return files.filter {
            it.isFile &&
                !it.name.endsWith(".part") &&
                !it.name.endsWith(".part.meta") &&
                !it.name.endsWith(".jpg", ignoreCase = true) &&
                it.name != INDEX_FILE
        }.sumOf { it.length() }
    }

    fun formatSize(bytes: Long): String {
        if (bytes <= 0L) return "0 MB"
        val kb = bytes / 1024.0
        val mb = kb / 1024.0
        val gb = mb / 1024.0
        return when {
            gb >= 1.0 -> String.format(Locale.US, "%.2f GB", gb)
            mb >= 0.1 -> String.format(Locale.US, "%.1f MB", mb)
            else -> String.format(Locale.US, "%.0f KB", kb)
        }
    }

    fun getFormattedTotalSize(context: Context): String = formatSize(getTotalDownloadedBytes(context))

    fun getSongFileSize(song: Song): String? {
        val path = song.localFilePath ?: return null
        val f = File(path)
        return if (f.exists()) formatSize(f.length()) else null
    }

    /**
     * Cancels in-flight downloads without deleting songs already saved offline.
     */
    private fun getPendingBatchFile(context: Context): File =
        File(getStorageDir(context), PENDING_BATCH_FILE)

    private fun savePendingBatch(context: Context, remaining: List<Song>) {
        try {
            val file = getPendingBatchFile(context)
            val filtered = remaining.distinctBy { it.id }.filter { !isSongDownloaded(it.id) }
            if (filtered.isEmpty()) {
                if (file.exists()) file.delete()
                return
            }
            val json = gson.toJson(filtered)
            SafeAtomicFile.writeBytes(file, json.toByteArray(Charsets.UTF_8))
        } catch (e: Exception) {
            Log.d(TAG, "Failed to persist pending batch queue: ${e.javaClass.simpleName}")
        }
    }

    private fun clearPendingBatch(context: Context) {
        try {
            val file = getPendingBatchFile(context)
            if (file.exists()) file.delete()
        } catch (_: Exception) {}
    }

    fun loadPendingBatch(context: Context): List<Song> {
        val file = getPendingBatchFile(context)
        if (!file.exists()) return emptyList()
        return try {
            val raw = SafeAtomicFile.readBytes(file)?.toString(Charsets.UTF_8) ?: return emptyList()
            val type = object : TypeToken<List<Song>>() {}.type
            val list: List<Song> = gson.fromJson(raw, type) ?: emptyList()
            list.distinctBy { it.id }.filter { !isSongDownloaded(it.id) }
        } catch (e: Exception) {
            Log.d(TAG, "Failed to read pending batch queue: ${e.javaClass.simpleName}")
            emptyList()
        }
    }

    fun hasPendingBatch(context: Context): Boolean = loadPendingBatch(context).isNotEmpty()

    fun resumePendingBatch(context: Context): Int {
        val remaining = loadPendingBatch(context)
        if (remaining.isEmpty()) {
            clearPendingBatch(context)
            _pausedBatchCount.value = 0
            return 0
        }
        return downloadAll(context, remaining)
    }

    /**
     * Pauses in-flight downloads while preserving .part/.part.meta and pending_batch_queue.json
     * so resuming picks back up from the last written byte.
     */
    fun pauseActiveDownloads(context: Context): Int {
        val appContext = context.applicationContext
        val jobsToCancel: List<Job>
        val remaining: List<Song>
        val myEpoch: Long
        synchronized(this) {
            myEpoch = clearEpoch.get()
            pauseRequested.set(true)
            remaining = _activeDownloadQueue.value.distinctBy { it.id }.filter { !isSongDownloaded(it.id) }
            jobsToCancel = activeJobs.values.toList()
            activeJobs.clear()
            pendingIds.clear()
            _downloadProgress.value = emptyMap()
            _activeDownloadQueue.value = emptyList()
            _pausedBatchCount.value = remaining.size
        }
        scope.launch {
            if (clearEpoch.get() == myEpoch && pauseRequested.get()) {
                savePendingBatch(appContext, remaining)
            }
        }
        jobsToCancel.forEach { it.cancel() }
        return remaining.size
    }

    fun cancelActiveDownloads(context: Context? = null) {
        val jobsToCancel: List<Job>
        synchronized(this) {
            pauseRequested.set(false)
            _pausedBatchCount.value = 0
            clearEpoch.incrementAndGet()
            jobsToCancel = activeJobs.values.toList()
            activeJobs.clear()
            pendingIds.clear()
            _downloadProgress.value = emptyMap()
            _activeDownloadQueue.value = emptyList()
        }
        jobsToCancel.forEach { it.cancel() }
        context?.let { clearPendingBatch(it) }
    }

    fun clearAllDownloads(context: Context) {
        val jobsToCancel: List<Job>
        synchronized(this) {
            pauseRequested.set(false)
            _pausedBatchCount.value = 0
            clearEpoch.incrementAndGet()
            jobsToCancel = activeJobs.values.toList()
            activeJobs.clear()
            pendingIds.clear()
            loadFailed = false
            indexVerified = true
            _downloadedSongs.value = emptyList()
            _downloadProgress.value = emptyMap()
            _activeDownloadQueue.value = emptyList()
            _totalDownloadedBytes.value = 0L
        }
        jobsToCancel.forEach { it.cancel() }
        val dir = getStorageDir(context)
        dir.listFiles()?.forEach { if (it.name != INDEX_FILE) it.delete() }
        val f = getIndexFile(context)
        if (f.exists()) f.delete()
        val corruptFile = File(f.parentFile, "${f.name}.corrupt")
        if (corruptFile.exists()) corruptFile.delete()
        com.ytmusic.clone.data.network.LyricsRepository.clearDiskCache()
        _totalDownloadedBytes.value = 0L
    }

    // ---------- Advanced Enterprise-Grade Secure Audio Export (SAF) ----------

    /**
     * Sanitizes export filename against Bidi overrides, path traversal, DOS devices,
     * and illegal filesystem characters. Locks extension to verified audio codec (.opus/.m4a).
     */
    fun sanitizeExportFileName(song: Song): String {
        val rawTitle = song.title.ifBlank { "Track" }
        val rawArtist = song.artist.ifBlank { "Artist" }

        // 1. Strip Unicode Bidi RTLO overrides and control characters
        val bidiRegex = Regex("[\\u202A-\\u202E\\u2066-\\u2069\\u0000-\\u001F\\u007F]")
        var cleanTitle = bidiRegex.replace(rawTitle, "").trim()
        var cleanArtist = bidiRegex.replace(rawArtist, "").trim()

        // 2. Replace illegal FAT32/exFAT/SD-card characters
        val illegalChars = Regex("[\\/:*?\"<>|]")
        cleanTitle = illegalChars.replace(cleanTitle, "_")
        cleanArtist = illegalChars.replace(cleanArtist, "_")

        // 3. DOS / Windows reserved device names shield
        val reservedNames = setOf("CON", "PRN", "AUX", "NUL", "COM1", "COM2", "COM3", "COM4", "COM5", "COM6", "COM7", "COM8", "COM9", "LPT1", "LPT2", "LPT3", "LPT4", "LPT5", "LPT6", "LPT7", "LPT8", "LPT9")
        if (reservedNames.contains(cleanTitle.uppercase(Locale.US))) cleanTitle = "_$cleanTitle"
        if (reservedNames.contains(cleanArtist.uppercase(Locale.US))) cleanArtist = "_$cleanArtist"

        // 4. Strict length clamping (max 60 chars title, max 40 chars artist)
        cleanTitle = cleanTitle.take(60).trimEnd('.', ' ')
        cleanArtist = cleanArtist.take(40).trimEnd('.', ' ')

        // 5. Hardcoded extension locked strictly to verified audio container
        val ext = if (song.localFilePath?.endsWith(".m4a", ignoreCase = true) == true || song.format.contains("AAC", ignoreCase = true)) {
            "m4a"
        } else {
            "opus"
        }

        return "$cleanArtist - $cleanTitle.$ext"
    }

    /**
     * Executes hardened 6-stage file export via Storage Access Framework:
     * - Stage 1: Scheme and DocumentProvider Authority Allowlist (Confused Deputy defense)
     * - Stage 2: Source File Sandbox Isolation & Existence
     * - Stage 3: Deep Container & Magic Byte Verification
     * - Stage 4: Quota & 150 MB safety cap
     * - Stage 5: Atomic Copy with Mode "wt" and POSIX Sync
     * - Stage 6: Automatic Rollback on error via deleteDocument()
     */
    fun exportSongToUri(
        context: Context,
        song: Song,
        destinationUri: Uri,
        onResult: (Boolean, String?) -> Unit
    ) {
        scope.launch {
            var success = false
            var errorMessage: String? = null

            try {
                // Stage 1: Scheme and Authority validation (Anti-Confused Deputy)
                if (destinationUri.scheme != "content") {
                    errorMessage = "Security check failed: invalid destination URI scheme"
                    return@launch
                }

                val authority = destinationUri.authority?.lowercase(Locale.US) ?: ""
                val allowedAuthorities = setOf(
                    "com.android.externalstorage.documents",
                    "com.android.providers.downloads.documents",
                    "com.android.providers.media.documents"
                )
                val isKnownDocProvider = allowedAuthorities.contains(authority) || authority.endsWith(".documents")
                val isBlockedSystem = authority == "settings" || authority == "telephony" || authority == "contacts" || authority == "mms" || authority == "call_log"

                if (!isKnownDocProvider || isBlockedSystem) {
                    errorMessage = "Security check failed: untrusted destination provider ($authority)"
                    return@launch
                }

                // Stage 2: Source File Sandbox Isolation & Existence
                val localPath = song.localFilePath ?: run {
                    errorMessage = "Song file path is missing"
                    return@launch
                }
                val sourceFile = File(localPath)
                if (!sourceFile.exists() || sourceFile.length() < 32) {
                    errorMessage = "Source audio file does not exist on disk"
                    return@launch
                }

                if (!isPathInStorage(context, sourceFile)) {
                    errorMessage = "Security check failed: source file not in app storage sandbox"
                    return@launch
                }

                // Stage 3: Deep Container & Magic Byte Inspection
                if (!isValidAudioHeader(sourceFile)) {
                    errorMessage = "Security check failed: invalid or corrupt audio container header"
                    return@launch
                }

                // Stage 4: Quota & 200 MB safety cap (matches MAX_DOWNLOAD_BYTES)
                val sourceSize = sourceFile.length()
                if (sourceSize > MAX_DOWNLOAD_BYTES) {
                    errorMessage = "File size exceeds 200 MB maximum export safety cap"
                    return@launch
                }

                // Stage 5: Atomic Copy with Mode \"wt\" and POSIX Sync
                val cr = context.contentResolver
                val pfd = cr.openFileDescriptor(destinationUri, "wt") ?: run {
                    errorMessage = "Could not open target file for writing"
                    return@launch
                }

                pfd.use { fd ->
                    sourceFile.inputStream().use { input ->
                        FileOutputStream(fd.fileDescriptor).use { output ->
                            val buffer = ByteArray(32 * 1024)
                            var bytesWritten = 0L
                            var n: Int
                            while (input.read(buffer).also { n = it } != -1) {
                                output.write(buffer, 0, n)
                                bytesWritten += n
                            }
                            output.flush()
                            fd.fileDescriptor.sync()

                            if (bytesWritten != sourceSize) {
                                errorMessage = "Export incomplete: written bytes ($bytesWritten) do not match source ($sourceSize)"
                                throw java.io.IOException(errorMessage)
                            }
                        }
                    }
                }

                success = true
            } catch (e: Exception) {
                Log.e(TAG, "Export error for ${song.title}", e)
                if (errorMessage == null) {
                    errorMessage = e.message ?: "Export failed due to I/O error"
                }
                // Stage 6: Atomic Rollback - delete corrupted or partial file from storage
                try {
                    DocumentsContract.deleteDocument(context.contentResolver, destinationUri)
                } catch (_: Exception) {}
            } finally {
                withContext(Dispatchers.Main) {
                    onResult(success, errorMessage)
                }
            }
        }
    }
}
