package com.pickaudio.download

import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.ComponentName
import android.content.ContentValues
import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.*
import android.os.StatFs
import android.provider.MediaStore
import androidx.room.withTransaction
import com.pickaudio.data.db.*
import com.pickaudio.data.model.*
import com.pickaudio.data.preferences.UserPreferences
import com.pickaudio.network.withResponse
import com.pickaudio.online.AlternativeVersionException
import com.pickaudio.online.AudioCompleteness
import com.pickaudio.source.LxSourceManager
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

class DownloadCoordinator(
    private val context: Context,
    private val database: PickAudioDatabase,
    private val sourceManager: LxSourceManager,
    private val preferences: UserPreferences = UserPreferences(context),
    private val client: OkHttpClient = OkHttpClient.Builder().connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS).build(),
    private val scheduleOverride: (suspend () -> Unit)? = null,
    private val publicationCheckpoint: (suspend (String) -> Unit)? = null,
    private val repairCheckpoint: (suspend (stage: String, taskId: String) -> Unit)? = null
) {
    private val downloadDao = database.downloadDao()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, error ->
        android.util.Log.e("Downloads", "Download command failed", error)
    })
    private val commands = Mutex()
    private val runnerMutex = Mutex()
    private val recoveryMutex = Mutex()
    private val repairMutex = Mutex()
    private val integrityChecks by lazy { DownloadIntegrityChecks(context) }
    private data class Worker(val generation: Long, val job: Job)
    private val workers = mutableMapOf<String, Worker>()
    private val blockedTracks = mutableMapOf<String, Int>()
    private val pendingGenerations = ConcurrentHashMap<String, Long>()
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private var runnerJob: Job? = null
    private var recovered = false
    private val reservations = ConcurrentHashMap<String, Long>()
    private val budgetLock = Any()
    private val _versionCandidates = MutableStateFlow<Map<String, List<SearchSongItem>>>(emptyMap())
    val versionCandidates = _versionCandidates.asStateFlow()
    val partialDirectory: File get() = File(context.filesDir, "download_parts").apply { mkdirs() }

    init { scope.launch {
        try { recoverInterrupted() }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) { android.util.Log.e("Downloads", "Interrupted download recovery failed", e) }
    } }
    private data class TransferProgress(val generation: Long, val bytes: Long, val total: Long, val speed: Long, val eta: Long?)
    private val liveProgress = MutableStateFlow<Map<String, TransferProgress>>(emptyMap())
    private fun withProgress(flow: Flow<List<DownloadTaskEntity>>) = combine(flow, liveProgress) { tasks, progress ->
        tasks.map { task -> progress[task.id]?.takeIf { it.generation == task.executionGeneration && task.status == "DOWNLOADING" }
            ?.let { task.copy(downloadedBytes = it.bytes, totalBytes = it.total, bytesPerSecond = it.speed, etaSeconds = it.eta) } ?: task }
    }.distinctUntilChanged()
    private val tasksFlow = withProgress(downloadDao.getAllTasks()).shareIn(scope, SharingStarted.WhileSubscribed(5000), 1)
    val pendingCount = downloadDao.getPendingCount().distinctUntilChanged()
    val taskCounts = downloadDao.getStateCounts().map { rows -> rows.associate { it.status to it.count } }.distinctUntilChanged()
    val notificationTasks = downloadDao.getNotificationTasks().distinctUntilChanged()
    fun getAllTasks(): Flow<List<DownloadTaskEntity>> = tasksFlow
    fun getTasksForTab(tab: Int, limit: Int): Flow<List<DownloadTaskEntity>> {
        val records = downloadDao.getTasksForStatuses(when (tab) {
            0 -> ACTIVE_STATES.toList() + "PENDING"; 1 -> listOf("COMPLETED"); else -> listOf("PAUSED", "FAILED", "CANCELLED") }, limit)
        return if (tab == 0) withProgress(records).flowOn(Dispatchers.Default) else records.distinctUntilChanged()
    }
    private fun part(id: String): File {
        require(id.matches(Regex("[A-Za-z0-9_-]{1,100}"))) { "下载任务编号无效" }
        return File(partialDirectory, "temp_${id}.part")
    }

    suspend fun enqueueDownload(trackId: String, title: String, artist: String, album: String, coverUri: String?,
        platform: String, platformSongId: String, quality: String? = null, durationMs: Long = 0, metadataJson: String = "{}",
        scheduleNow: Boolean = true, supportedOverride: List<String>? = null): String {
        val desired = quality ?: preferences.defaultDownloadQuality.first().value
        require(desired in (supportedOverride ?: sourceManager.supportedQualities(platform))) { "当前音源不支持所选音质，请选择支持的音质或更换音源" }
        recoverInterrupted()
        val id = commands.withLock {
            val existing = downloadDao.getTaskByPlatformSong(platform, platformSongId, desired)
            val completedAsset = existing?.targetUri?.let { database.localAssetDao().getAssetByUri(it) }
            if (existing != null && existing.status == "COMPLETED" && isAccessible(existing.targetUri) &&
                completedAsset?.let { it.sourceType != "DOWNLOADED" || it.isAvailable } != false) return@withLock existing.id
            database.withTransaction {
                val ref = database.onlineRefDao().getByPlatformId(platform, platformSongId)
                val canonicalId = ref?.trackId ?: trackId
                require(trackId !in blockedTracks && canonicalId !in blockedTracks) { "该歌曲正在整理，请稍后重试" }
                if (database.trackDao().getTrackById(canonicalId) == null)
                    database.trackDao().insertOrUpdate(TrackEntity(canonicalId, title, artist, album, durationMs, coverUri))
                if (ref == null) database.onlineRefDao().insertOrUpdate(OnlineRefEntity(
                    trackId = canonicalId, platform = platform, platformSongId = platformSongId, platformMetadataJson = metadataJson))
                else if (metadataJson.isNotBlank() && metadataJson != "{}" && ref.platformMetadataJson != metadataJson)
                    database.onlineRefDao().insertOrUpdate(ref.copy(platformMetadataJson = metadataJson))
                val task = if (existing == null) DownloadTaskEntity(UUID.randomUUID().toString(), canonicalId,
                    title, artist, album, coverUri, platform, platformSongId, desired, "PENDING", durationMs = durationMs)
                else if (existing.status in listOf("PAUSED", "FAILED", "COMPLETED", "CANCELLED")) {
                    if (existing.status == "COMPLETED") existing.targetUri?.let { uri ->
                        database.localAssetDao().getAssetByUri(uri)?.let { database.localAssetDao().updateAvailability(it.id, false, it.unavailableReason) }
                    }
                    DownloadLease.invalidate(existing, "PENDING").let {
                        if (existing.status == "COMPLETED") it.copy(targetUri = null, publishToken = null, publishStage = null,
                            downloadedBytes = 0, totalBytes = 0, resourceEtag = null,
                            durationMs = durationMs.takeIf { value -> value > 0 } ?: existing.durationMs)
                        else it.copy(durationMs = durationMs.takeIf { value -> value > 0 } ?: existing.durationMs)
                    }
                } else existing
                downloadDao.insertOrUpdate(task)
                if (task.status == "PENDING") pendingGenerations[task.id] = task.executionGeneration
                task.id
            }
        }
        if (scheduleNow) schedule()
        return id
    }

    private suspend fun schedule(force: Boolean = false): Boolean {
        if (commands.withLock { (runnerJob?.isActive == true).also { if (it) wake.trySend(Unit) } }) return true
        if (scheduleOverride != null) { scheduleOverride.invoke(); return true }
        return try {
            val scheduler = context.getSystemService(JobScheduler::class.java)
            if (!force && scheduler.getPendingJob(JOB_ID) != null) return true
            val builder = JobInfo.Builder(JOB_ID, ComponentName(context, DownloadJobService::class.java)).setUserInitiated(true)
            if (preferences.wifiOnlyDownload.first()) builder.setRequiredNetwork(NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI).addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build())
            else builder.setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
            check(scheduler.schedule(builder.build()) == JobScheduler.RESULT_SUCCESS) { "系统暂未允许下载，请点击继续" }
            true
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { systemStopped(e.message ?: "系统暂未允许下载，请点击继续"); false }
    }
    suspend fun enqueueBatch(tracks: List<Track>, quality: String): DownloadBatchReport {
        var added = 0; var resumed = 0; var existing = 0; var skipped = 0
        val failures = mutableListOf<DownloadBatchFailure>()
        val seen = HashSet<Pair<String, String>>()
        val supported = tracks.mapNotNull { it.platform }.distinct().associateWith { sourceManager.supportedQualities(it) }
        for (track in tracks) {
            val platform = track.platform
            val songId = track.platformSongId
            if (platform == null || songId.isNullOrBlank() || !seen.add(platform to songId)) { skipped++; continue }
            try {
                val previous = downloadDao.getTaskByPlatformSong(platform, songId, quality)
                val id = enqueueDownload(track.id, track.title, track.artist, track.album, track.coverUri, platform, songId,
                    quality, track.durationMs, track.platformMetadataJson, scheduleNow = false, supportedOverride = supported[platform])
                val current = downloadDao.getTaskById(id) ?: error("任务已移除，请重试")
                when {
                    previous == null -> added++
                    current.executionGeneration != previous.executionGeneration -> resumed++
                    else -> existing++
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { failures.add(DownloadBatchFailure(track, e.message ?: "无法加入下载")) }
        }
        if (added + resumed > 0) schedule()
        return DownloadBatchReport(added, resumed, existing, skipped, failures)
    }

    fun systemStopped(message: String = "系统已暂停下载，请点击继续") {
        val snapshot = pendingGenerations.toMap()
        scope.launch {
            commands.withLock {
                snapshot.forEach { (id, generation) ->
                    val task = downloadDao.getTaskById(id)
                    if (task?.status == "PENDING" && task.executionGeneration == generation)
                        downloadDao.insertOrUpdate(task.copy(errorMessage = message))
                }
            }
        }
    }

    suspend fun recoverInterrupted() = recoveryMutex.withLock {
        if (recovered) return@withLock
        downloadDao.getAllTasksSync().forEach { original ->
            try {
            val file = part(original.id)
            val legacy = File(context.cacheDir, "downloads/temp_${original.id}.part")
            if (!file.exists() && legacy.isFile) {
                if (!legacy.renameTo(file)) {
                    legacy.copyTo(file)
                    check(legacy.length() == file.length()) { "下载进度迁移未完成" }
                    legacy.delete()
                }
            }
            if (original.status == "COMPLETED") { reconcileCompleted(original); file.delete(); return@forEach }
            if (original.status == "CANCELLED") { cleanupOutput(original); file.delete(); downloadDao.deleteTask(original.id); return@forEach }
            var task = original
            val ticket = PublicationTicket.decode(task.publishToken)
            if (task.targetUri != null && (task.publishStage == "REGISTERED" || task.status == "PUBLISHING")) {
                val uri = Uri.parse(task.targetUri)
                val owned = ownedMedia(uri)
                if (owned != null && (task.publishStage == "REGISTERED" || !owned.pending) &&
                    task.status in ACTIVE_STATES && database.trackDao().getTrackById(task.trackId) != null) {
                    var verificationFailure: String? = null
                    val verified = try {
                        verifyOutput(uri, task.totalBytes, ticket?.sha256)
                        inspectDownload(task, uri)
                        true
                    }
                        catch (e: CancellationException) { throw e }
                        catch (e: Exception) { verificationFailure = e.message ?: "音频文件校验失败"; false }
                    if (verified) {
                        finalizePublication(task, uri, null)
                        file.delete()
                        return@forEach
                    }
                    if (task.publishStage == "REGISTERED") {
                        task = abandonPublication(task, verificationFailure.orEmpty())
                        downloadDao.insertOrUpdate(DownloadLease.invalidate(task, "FAILED", verificationFailure))
                        return@forEach
                    }
                }
            }
            if (task.publishStage != "REGISTERED" && task.targetUri != null) {
                cleanupOutput(task)
                task = task.copy(targetUri = null, publishStage = if (ticket != null && file.isFile) "VERIFIED" else null)
            }
            if (file.isFile) task = task.copy(tempFilePath = file.path, downloadedBytes = file.length(), bytesPerSecond = 0, etaSeconds = null)
            if (task.status in ACTIVE_STATES || task.status == "PENDING")
                task = DownloadLease.invalidate(task, "PAUSED", "上次下载已中断，点击继续可恢复")
            downloadDao.insertOrUpdate(task)
            // An insert may have preceded URI registration; only delete this ticket's pending file.
            if (ticket != null && task.targetUri == null) findPending(ticket)?.let { context.contentResolver.delete(it, null, null) }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                android.util.Log.w("Downloads", "Unable to recover task ${original.id}", e)
                downloadDao.insertOrUpdate(DownloadLease.invalidate(original, "PAUSED",
                    "恢复失败：${e.message ?: "请检查文件授权后继续"}"))
            }
        }
        recovered = true
    }

    suspend fun runPending(network: Network? = null, enforceNetwork: Boolean = false) = runnerMutex.withLock {
        coroutineScope {
            recoverInterrupted()
            val owner = currentCoroutineContext().job
            commands.withLock { runnerJob = owner }
            try {
                while (isActive) {
                    val done = commands.withLock {
                        val pending = downloadDao.getPendingTasks()
                        pending.forEach { pendingGenerations[it.id] = it.executionGeneration }
                        pending.filter { it.id !in workers }.take((2 - workers.size).coerceAtLeast(0)).forEach { task ->
                            val claimed = task.copy(status = "RESOLVING", executionGeneration = task.executionGeneration + 1,
                                errorMessage = null, bytesPerSecond = 0, etaSeconds = null)
                            downloadDao.insertOrUpdate(claimed)
                            pendingGenerations.remove(task.id)
                            val generation = claimed.executionGeneration
                            val job = launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
                                try { executeDownload(task.id, generation, network, enforceNetwork) }
                                finally {
                                    withContext(NonCancellable) {
                                        commands.withLock {
                                            if (workers[task.id]?.generation == generation) workers.remove(task.id)
                                            wake.trySend(Unit)
                                        }
                                    }
                                }
                            }
                            workers[task.id] = Worker(generation, job)
                            job.start()
                        }
                        (workers.isEmpty() && pending.isEmpty()).also { if (it) runnerJob = null }
                    }
                    if (done) break
                    wake.receive()
                }
            } finally {
                withContext(NonCancellable) { commands.withLock { if (runnerJob === owner) runnerJob = null } }
            }
        }
    }

    private suspend fun mutate(id: String, generation: Long, change: (DownloadTaskEntity) -> DownloadTaskEntity): DownloadTaskEntity =
        commands.withLock {
            val current = downloadDao.getTaskById(id)
            if (!DownloadLease.canWrite(current, generation)) throw CancellationException("下载执行已失效")
            change(current!!).also { downloadDao.insertOrUpdate(it.copy(updatedAt = System.currentTimeMillis())) }
        }

    private suspend fun failLease(id: String, generation: Long, status: String, message: String) = commands.withLock {
        val task = downloadDao.getTaskById(id)
        if (DownloadLease.canWrite(task, generation)) downloadDao.insertOrUpdate(task!!.copy(status = status,
            downloadedBytes = part(id).takeIf { it.isFile }?.length() ?: task.downloadedBytes,
            errorMessage = message, bytesPerSecond = 0, etaSeconds = null, updatedAt = System.currentTimeMillis()))
    }

    fun pauseTask(id: String) { scope.launch { pauseAndWait(id) } }
    suspend fun pauseAndWait(id: String) {
        val job = commands.withLock {
            val task = downloadDao.getTaskById(id) ?: return@withLock null
            if (task.status != "PENDING" && task.status !in ACTIVE_STATES) return@withLock null
            downloadDao.insertOrUpdate(DownloadLease.invalidate(task, "PAUSED", "已暂停，下载进度已保留"))
            pendingGenerations.remove(id)
            workers[id]?.job?.also { it.cancel() }
        }
        job?.join()
        commands.withLock {
            val current = downloadDao.getTaskById(id)
            if (current?.status == "PAUSED") downloadDao.insertOrUpdate(current.copy(downloadedBytes = part(id).takeIf { it.isFile }?.length() ?: 0,
                bytesPerSecond = 0, etaSeconds = null))
        }
    }
    fun resumeTask(id: String) { scope.launch { resumeAndSchedule(id) } }

    suspend fun refreshCompletedFiles(limit: Int = Int.MAX_VALUE) = withContext(Dispatchers.IO) {
        downloadDao.getCompletedTasks(limit).forEach {
            currentCoroutineContext().ensureActive()
            reconcileCompleted(it)
        }
    }

    suspend fun repairIncompleteDownloads(limit: Int = Int.MAX_VALUE, scheduleNow: Boolean = true,
        forceScan: Boolean = false): DownloadRepairReport = withContext(Dispatchers.IO) {
        val report = repairMutex.withLock {
            recoverInterrupted()
            var checked = 0
            var requeued = 0
            var skipped = 0
            val errors = mutableListOf<DownloadRepairFailure>()
            val capabilities = mutableMapOf<String, List<String>>()
            for (snapshot in downloadDao.getCompletedTasks(limit.coerceAtLeast(0))) {
                currentCoroutineContext().ensureActive()
                try {
                    val value = snapshot.targetUri
                    val asset = value?.let { database.localAssetDao().getAssetByUri(it) }
                    val expected = expectedDuration(snapshot)
                    if (value == null || asset == null || asset.sourceType != "DOWNLOADED" || asset.trackId != snapshot.trackId || expected <= 0) {
                        skipped++
                        continue
                    }
                    val uri = Uri.parse(value)
                    if (ownedMedia(uri)?.pending != false) { skipped++; continue }
                    var fingerprint = integrityChecks.fingerprint(snapshot, expected)
                    if (!forceScan && asset.isAvailable && integrityChecks.wasChecked(snapshot.id, fingerprint)) {
                        skipped++
                        continue
                    }
                    checked++
                    var actualDuration: Long? = null
                    var failure: String? = null
                    var stable = false
                    for (attempt in 0..1) {
                        actualDuration = null
                        failure = try {
                            val audio = AndroidAudioProbe.inspect(context, uri, validatePackets = true)
                            actualDuration = audio.durationMs
                            AudioCompleteness.failure(expected, audio.durationMs)
                        } catch (e: CancellationException) { throw e }
                        catch (e: Exception) {
                            val reason = e.message.orEmpty()
                            // Decoder/provider failures can be temporary. Only explicit packet or
                            // duration evidence authorizes replacing a previously published file.
                            if (reason !in setOf("WAV 文件内容被截断", "音频末尾不完整，请重新下载",
                                    "音频文件没有完整数据帧", "音频数据帧无效", "文件没有有效音频时长")) throw e
                            reason
                        }
                        repairCheckpoint?.invoke("INSPECTED", snapshot.id)
                        val after = integrityChecks.fingerprint(snapshot, expected)
                        if (fingerprint == null || fingerprint == after) { stable = true; break }
                        if (attempt == 0) {
                            // MediaProvider may publish its size/generation after the file has
                            // already changed. Re-inspect once in this scan instead of deferring
                            // a known-short file until the next foreground event.
                            delay(100)
                            fingerprint = integrityChecks.fingerprint(snapshot, expected)
                        }
                    }
                    if (!stable) {
                        skipped++
                        errors.add(DownloadRepairFailure(snapshot.id, snapshot.title, "检查期间文件仍在变化，请稍后重新检查"))
                        continue
                    }
                    if (failure == null) {
                        fingerprint?.let { integrityChecks.passed(snapshot.id, it) }
                        continue
                    }
                    val supported = capabilities[snapshot.platform] ?: sourceManager.supportedQualities(snapshot.platform)
                        .also { capabilities[snapshot.platform] = it }
                    val canDownload = snapshot.targetQuality in supported
                    val changed = commands.withLock { database.withTransaction {
                        val current = downloadDao.getTaskById(snapshot.id) ?: return@withTransaction false
                        if (current.status != "COMPLETED" || current.targetUri != snapshot.targetUri ||
                            current.executionGeneration != snapshot.executionGeneration || current.trackId in blockedTracks)
                            return@withTransaction false
                        val currentAsset = database.localAssetDao().getAssetByUri(value) ?: return@withTransaction false
                        if (currentAsset.id != asset.id || currentAsset.sourceType != "DOWNLOADED" ||
                            currentAsset.trackId != current.trackId || ownedMedia(uri)?.pending != false) return@withTransaction false
                        val currentExpected = expectedDuration(current)
                        if (currentExpected <= 0 || actualDuration?.let { AudioCompleteness.failure(currentExpected, it) == null } == true)
                            return@withTransaction false
                        database.localAssetDao().updateAvailability(asset.id, false, "下载文件不完整，已保留旧文件：$failure")
                        val status = if (canDownload) "PENDING" else "FAILED"
                        val message = if (canDownload) "检测到下载音频不完整，正在重新下载"
                            else "下载音频不完整，当前音源不支持原下载音质 ${current.targetQuality}，请换源后重试"
                        val replacement = DownloadLease.invalidate(current, status, message).copy(targetUri = null,
                            publishToken = null, publishStage = null, resourceEtag = null, tempFilePath = null,
                            downloadedBytes = 0, totalBytes = 0, actualQuality = null, durationMs = currentExpected)
                        downloadDao.insertOrUpdate(replacement)
                        if (canDownload) pendingGenerations[current.id] = replacement.executionGeneration
                        true
                    } }
                    if (!changed) { skipped++; continue }
                    integrityChecks.forget(snapshot.id)
                    if (canDownload) {
                        requeued++
                        repairCheckpoint?.invoke("REQUEUED", snapshot.id)
                    } else {
                        errors.add(DownloadRepairFailure(snapshot.id, snapshot.title, "当前音源不支持原下载音质 ${snapshot.targetQuality}，请换源后重试"))
                    }
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) {
                    skipped++
                    errors.add(DownloadRepairFailure(snapshot.id, snapshot.title, e.message ?: "暂时无法检查下载文件"))
                }
            }
            integrityChecks.retain(downloadDao.getAllTasksSync().map { it.id }.toSet())
            DownloadRepairReport(checked, requeued, skipped, errors)
        }
        if (scheduleNow) schedulePendingRepairs()
        report
    }

    suspend fun schedulePendingRepairs(): Boolean {
        if (downloadDao.getPendingTasks().isEmpty()) return false
        if (scheduleOverride == null && !context.getSystemService(JobScheduler::class.java).canRunUserInitiatedJobs()) return false
        return schedule(force = true)
    }
    private suspend fun reconcileCompleted(task: DownloadTaskEntity) {
        val access = task.targetUri?.let { com.pickaudio.data.repository.checkAssetAccess(context, Uri.parse(it)) }
        if (access?.available == true) return
        commands.withLock { database.withTransaction {
            val current = downloadDao.getTaskById(task.id) ?: return@withTransaction
            if (current.status != "COMPLETED" || current.targetUri != task.targetUri) return@withTransaction
            task.targetUri?.let { uri -> database.localAssetDao().getAssetByUri(uri)?.let { asset ->
                database.localAssetDao().updateAvailability(asset.id, false, access?.reason ?: "下载文件地址缺失")
            } }
            downloadDao.insertOrUpdate(DownloadLease.invalidate(current, "FAILED", "下载文件不可用：${access?.reason ?: "文件地址缺失"}，可重新下载或关联文件")
                .copy(targetUri = null, publishToken = null, publishStage = null, tempFilePath = null,
                    downloadedBytes = 0, totalBytes = 0, resourceEtag = null))
        } }
    }
    suspend fun resumeAndSchedule(id: String, scheduleNow: Boolean = true) {
        commands.withLock {
            val task = downloadDao.getTaskById(id) ?: return@withLock
            if (task.status in listOf("PAUSED", "FAILED")) {
                val pending = DownloadLease.invalidate(task, "PENDING")
                downloadDao.insertOrUpdate(pending)
                pendingGenerations[id] = pending.executionGeneration
            } else if (task.status == "PENDING") downloadDao.insertOrUpdate(task.copy(errorMessage = null))
        }
        if (scheduleNow) schedule(force = true)
        wake.trySend(Unit)
    }

    fun cancelTask(id: String) { scope.launch { cancelAndWait(id) } }
    suspend fun cancelAndWait(id: String) {
        val cancelled = commands.withLock {
            val task = downloadDao.getTaskById(id) ?: return@withLock null
            if (task.status == "COMPLETED") return@withLock null
            val result = DownloadLease.invalidate(task, "CANCELLED")
            downloadDao.insertOrUpdate(result)
            pendingGenerations.remove(id)
            workers[id]?.job?.cancel()
            result to workers[id]?.job
        } ?: return
        cancelled.second?.join()
        var cancelledTask = cancelled.first
        cancelled.first.targetUri?.let { value ->
            val uri = Uri.parse(value)
            val ticket = PublicationTicket.decode(cancelled.first.publishToken)
            if (ownedMedia(uri)?.pending == false) {
                val failure = try {
                    require(ticket != null) { "下载校验信息缺失，请重新下载" }
                    verifyOutput(uri, cancelled.first.totalBytes, ticket.sha256)
                    inspectDownload(cancelled.first, uri)
                    null
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) { e.message ?: "音频文件校验失败" }
                if (failure == null) {
                    finalizePublication(cancelled.first, uri, null)
                    return
                }
                commands.withLock {
                    val current = downloadDao.getTaskById(id) ?: return
                    if (current.status != "CANCELLED" || current.executionGeneration != cancelled.first.executionGeneration) return
                    // Keep an exposed invalid file and its repair record when cancelling.
                    cancelledTask = abandonPublication(current, failure)
                    downloadDao.insertOrUpdate(cancelledTask)
                }
            }
        }
        commands.withLock {
            val current = downloadDao.getTaskById(id) ?: return
            if (current.status != "CANCELLED" || current.executionGeneration != cancelled.first.executionGeneration) return
            cleanupOutput(cancelledTask)
            part(id).delete()
            downloadDao.deleteTask(id)
        }
        _versionCandidates.update { it - id }
    }

    suspend fun cancelForTrackAndWait(trackId: String) {
        downloadDao.getAllTasksSync().filter { it.trackId == trackId && it.status != "COMPLETED" }.forEach { cancelAndWait(it.id) }
    }
    suspend fun suspendTrackOperations(ids: Set<String>) {
        commands.withLock { ids.forEach { blockedTracks[it] = (blockedTracks[it] ?: 0) + 1 } }
        try { ids.forEach { cancelForTrackAndWait(it) } }
        catch (e: Exception) {
            withContext(NonCancellable) { releaseTrackOperations(ids) }
            throw e
        }
    }
    suspend fun releaseTrackOperations(ids: Set<String>) = commands.withLock {
        ids.forEach { id ->
            val count = (blockedTracks[id] ?: 1) - 1
            if (count <= 0) blockedTracks.remove(id) else blockedTracks[id] = count
        }
    }
    fun pauseAll(ids: List<String>) { scope.launch { ids.forEach { pauseAndWait(it) } } }
    fun resumeAll(ids: List<String>) { scope.launch { ids.forEach { resumeAndSchedule(it) } } }
    fun cancelAll(ids: List<String>) { scope.launch { ids.forEach { cancelAndWait(it) } } }
    suspend fun controlBatch(ids: List<String>, command: DownloadCommand): DownloadControlReport = withContext(Dispatchers.IO) {
        var changed = 0; var skipped = 0
        val failures = mutableListOf<String>()
        for (id in ids.distinct()) {
            currentCoroutineContext().ensureActive()
            try {
                val before = downloadDao.getTaskById(id)
                val allowed = before != null && when (command) {
                    DownloadCommand.PAUSE -> before.status == "PENDING" || before.status in ACTIVE_STATES
                    DownloadCommand.RESUME -> before.status in listOf("PAUSED", "FAILED", "PENDING")
                    DownloadCommand.CANCEL -> before.status != "COMPLETED"
                }
                if (!allowed) { skipped++; continue }
                when (command) {
                    DownloadCommand.PAUSE -> pauseAndWait(id)
                    DownloadCommand.RESUME -> resumeAndSchedule(id, scheduleNow = false)
                    DownloadCommand.CANCEL -> cancelAndWait(id)
                }
                val after = downloadDao.getTaskById(id)
                val applied = when (command) {
                    DownloadCommand.PAUSE -> after?.status == "PAUSED"
                    DownloadCommand.RESUME -> after?.status == "PENDING" || after?.status in ACTIVE_STATES
                    DownloadCommand.CANCEL -> after == null || after.status == "CANCELLED"
                }
                if (applied) changed++ else skipped++
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { failures += e.message ?: "任务处理失败" }
        }
        val scheduled = try { command != DownloadCommand.RESUME || changed == 0 || schedule(force = true) }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) { failures += e.message ?: "系统调度失败"; false }
        DownloadControlReport(changed, skipped, failures, scheduled)
    }
    fun dismissCandidates(id: String) { _versionCandidates.update { it - id } }

    suspend fun confirmVersion(taskId: String, item: SearchSongItem) {
        val original = downloadDao.getTaskById(taskId) ?: return
        val track = item.toTrack()
        enqueueDownload(track.id, track.title, track.artist, track.album, track.coverUri,
            item.platform, item.songId, original.targetQuality, item.durationMs)
        cancelAndWait(taskId)
    }

    private fun reserve(id: String, bytes: Long) = synchronized(budgetLock) {
        val others = reservations.filterKeys { it != id }.values.sum()
        val available = minOf(StatFs(context.filesDir.path).availableBytes,
            context.getExternalFilesDir(null)?.let { StatFs(it.path).availableBytes } ?: Long.MAX_VALUE)
        check(available > bytes.coerceAtLeast(0) + others + MIN_SPACE) { "空间不足以保存临时和公开文件，请释放空间后继续" }
        reservations[id] = bytes.coerceAtLeast(0)
    }

    private suspend fun executeDownload(id: String, generation: Long, network: Network?, enforceNetwork: Boolean) {
        val file = part(id)
        try {
            var task = downloadDao.getTaskById(id) ?: return
            if (enforceNetwork) {
                check(network != null) { "下载网络已断开，请连接后继续" }
                if (preferences.wifiOnlyDownload.first()) {
                    val capabilities = context.getSystemService(ConnectivityManager::class.java).getNetworkCapabilities(network)
                    check(capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true) { "仅允许 Wi-Fi 下载，请连接 Wi-Fi 后继续" }
                }
            }
            require(database.trackDao().getTrackById(task.trackId) != null) { "歌曲记录不存在，请重新添加歌曲" }
            if (task.publishStage == "REGISTERED" && task.targetUri != null) {
                val uri = Uri.parse(task.targetUri)
                try {
                    verifyOutput(uri, task.totalBytes, PublicationTicket.decode(task.publishToken)?.sha256)
                    inspectDownload(task, uri)
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) {
                    val abandoned = abandonPublication(task, e.message ?: "音频文件校验失败")
                    mutate(id, generation) { abandoned.copy(executionGeneration = it.executionGeneration) }
                    throw e
                }
                finalizePublication(task, uri, generation)
                file.delete()
                return
            }
            val ticket = PublicationTicket.decode(task.publishToken)
            val verifiedPartial = task.publishStage == "VERIFIED" && file.isFile &&
                task.totalBytes > 0 && file.length() == task.totalBytes && ticket != null && digest(file) == ticket.sha256
            if (!verifiedPartial) {
                val url = sourceManager.resolveMusicUrl(task.platform, task.platformSongId, task.targetQuality, task.title, task.artist, network)
                val networkClient = sourceManager.audioClient(client, network)
                transfer(id, generation, task, file, url, networkClient)
            }
            mutate(id, generation) { it.copy(status = "VERIFYING") }
            var inspected = try { inspectDownload(task, Uri.fromFile(file)) }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                // Failed content must be resolved and fetched again, including old VERIFIED files.
                mutate(id, generation) { it.copy(publishToken = null, publishStage = null, resourceEtag = null) }
                throw e
            }
            if (!verifiedPartial && inspected.info.extension in setOf("mp3", "flac") &&
                runCatching { preferences.embedDownloadTags.first() }.getOrDefault(false)
            ) {
                val tagged = File(file.parentFile, "${file.name}.tagged")
                try {
                    val coverPair = task.coverUri?.takeIf { it.startsWith("http") }?.let { coverUrl ->
                        runCatching {
                            withTimeout(4_000) {
                                val req = okhttp3.Request.Builder().url(coverUrl)
                                    .apply { if (coverUrl.contains("qq.com")) header("Referer", "https://y.qq.com/") }
                                    .build()
                                sourceManager.audioClient(client, network).newCall(req).execute().use { resp ->
                                    if (!resp.isSuccessful) return@use null
                                    val bytes = resp.body?.bytes()?.takeIf { it.size in 1..(2 * 1024 * 1024) } ?: return@use null
                                    bytes to resp.header("Content-Type")?.substringBefore(';')?.trim()
                                }
                            }
                        }.getOrNull()
                    }
                    val lyricText = runCatching {
                        val cached = database.lyricDao().getLyricForTrack(task.trackId)?.content
                        if (!cached.isNullOrBlank()) {
                            if (cached.trimStart().startsWith("{")) {
                                com.google.gson.Gson().fromJson(cached, com.pickaudio.data.repository.LyricPayload::class.java)?.original
                            } else cached
                        } else withTimeout(4_000) {
                            if (task.platform == "wy") com.pickaudio.online.NetEaseSearchAdapter.getLyric(task.platformSongId).first
                            else com.pickaudio.online.QqMusicSearchAdapter.getLyric(task.platformSongId).first
                        }
                    }.getOrNull()?.takeIf { it.isNotBlank() }
                    val embedded = AudioTagEmbedder.embed(
                        extension = inspected.info.extension,
                        input = file,
                        output = tagged,
                        metadata = EmbedTagMetadata(
                            title = task.title,
                            artist = task.artist,
                            album = task.album,
                            coverBytes = coverPair?.first,
                            coverMime = coverPair?.second,
                            lyrics = lyricText
                        )
                    )
                    if (embedded && tagged.isFile && tagged.length() > 0L) {
                        val rechecked = inspectDownload(task, Uri.fromFile(tagged))
                        if (tagged.renameTo(file) || (file.delete() && tagged.renameTo(file))) {
                            inspected = rechecked
                        }
                    }
                } catch (e: CancellationException) {
                    tagged.delete()
                    throw e
                } catch (_: Exception) {
                    // Tag embedding is best-effort; retain original verified audio file on failure.
                } finally {
                    if (tagged.exists()) tagged.delete()
                }
            }
            val format = inspected.info
            // Keep a trusted full-song duration through durable publication checkpoints.
            val duration = expectedDuration(task).takeIf { it > 0 } ?: inspected.durationMs
            val actual = format.label + (format.qualityNotice(task.targetQuality)?.let { " · $it" } ?: "")
            val publication = ticket?.takeIf { verifiedPartial } ?: PublicationTicket.create(digest(file))
            task = mutate(id, generation) { it.copy(status = "PUBLISHING", publishStage = "VERIFIED",
                publishToken = publication.encode(), actualQuality = actual, durationMs = duration,
                downloadedBytes = file.length(), totalBytes = file.length(), bytesPerSecond = 0, etaSeconds = null) }
            publicationCheckpoint?.invoke("VERIFIED")
            publish(task, generation, file, format, publication)
            file.delete()
        } catch (e: CancellationException) {
            withContext(NonCancellable) { failLease(id, generation, "PAUSED", "已暂停，下载进度已保留") }
            throw e
        } catch (e: AlternativeVersionException) {
            _versionCandidates.update { it + (id to e.candidates) }
            failLease(id, generation, "FAILED", "原版本暂不可用，可确认其他版本或配置专用音源")
        } catch (e: Exception) {
            if (!currentCoroutineContext().isActive) {
                withContext(NonCancellable) { failLease(id, generation, "PAUSED", "下载已暂停，进度已保留") }
                throw CancellationException("下载已暂停", e)
            }
            failLease(id, generation, "FAILED", e.message ?: "下载失败，请重试")
        } finally {
            reservations.remove(id)
            liveProgress.update { if (it[id]?.generation == generation) it - id else it }
        }
    }

    private suspend fun transfer(id: String, generation: Long, original: DownloadTaskEntity, file: File,
        url: String, networkClient: OkHttpClient) {
        val validator = ResourceValidator.decode(original.resourceEtag)
        var offset = file.takeIf { it.isFile }?.length() ?: 0
        if (validator?.url != url || validator.etag == null || validator.representationUrl == null ||
            validator.etag.startsWith("W/", true)) offset = 0
        while (true) {
            val request = Request.Builder().url(url).header("Accept-Encoding", "identity")
            if (offset > 0) request.header("Range", "bytes=${offset}-").header("If-Range", validator!!.etag!!)
            val received = networkClient.withResponse(request.build()) { response ->
                if (offset > 0 && (validator!!.representationUrl != response.request.url.toString() ||
                    !ResumePolicy.canResume(offset, validator.etag, response.code,
                        response.header("Content-Range"), response.header("ETag")))) return@withResponse false
                check(response.isSuccessful) { "下载服务返回 ${response.code}，请重试或换源" }
                val body = response.body ?: error("音源返回空内容")
                val length = body.contentLength()
                var total = if (length >= 0) offset + length else 0
                if (response.code == 206) {
                    val match = Regex("bytes (\\d+)-(\\d+)/(\\d+)").matchEntire(response.header("Content-Range").orEmpty())
                        ?: error("服务器返回无效的文件范围")
                    require(match.groupValues[1].toLong() == offset &&
                        match.groupValues[2].toLong() + 1 == match.groupValues[3].toLong() &&
                        (length < 0 || total == match.groupValues[3].toLong())) { "服务器返回不完整的文件范围" }
                    total = match.groupValues[3].toLong()
                }
                require(total <= MAX_AUDIO_BYTES) { "音频文件超过允许大小" }
                reserve(id, if (total > 0) total - offset + total else MIN_SPACE)
                mutate(id, generation) { it.copy(status = "DOWNLOADING", tempFilePath = file.path,
                    resourceEtag = ResourceValidator(url, response.header("ETag"), response.request.url.toString()).encode(), downloadedBytes = offset,
                    totalBytes = total, publishToken = null, publishStage = null, targetUri = null) }
                var bytes = offset
                var lastBytes = bytes
                var lastTime = System.nanoTime()
                var checkpointTime = lastTime
                FileOutputStream(file, offset > 0).use { output ->
                    body.byteStream().use { input ->
                        val buffer = ByteArray(32768)
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val count = input.read(buffer)
                            if (count < 0) break
                            output.write(buffer, 0, count)
                            bytes += count
                            require(bytes <= MAX_AUDIO_BYTES) { "音频文件超过允许大小" }
                            val now = System.nanoTime()
                            if (now - lastTime >= 500_000_000L) {
                                reserve(id, if (total > 0) total - bytes + total else bytes)
                                val speed = (bytes - lastBytes) * 1_000_000_000L / (now - lastTime)
                                val eta = if (total > bytes && speed > 0) (total - bytes) / speed else null
                                liveProgress.update { it + (id to TransferProgress(generation, bytes, total, speed, eta)) }
                                if (now - checkpointTime >= 5_000_000_000L) {
                                    mutate(id, generation) { it.copy(downloadedBytes = bytes, totalBytes = total, bytesPerSecond = speed, etaSeconds = eta) }
                                    checkpointTime = now
                                }
                                lastBytes = bytes
                                lastTime = now
                            }
                        }
                    }
                    output.fd.sync()
                }
                check(bytes > 0 && (total <= 0 || bytes == total)) { "下载不完整，请继续" }
                mutate(id, generation) { it.copy(downloadedBytes = bytes, totalBytes = bytes, bytesPerSecond = 0, etaSeconds = null) }
                true
            }
            if (received) return
            offset = 0
        }
    }

    private suspend fun digest(file: File): String = file.inputStream().use { input ->
        val hash = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(32768)
        while (true) {
            currentCoroutineContext().ensureActive()
            val count = input.read(buffer)
            if (count < 0) break
            hash.update(buffer, 0, count)
        }
        hash.digest().joinToString("") { "%02x".format(it) }
    }

    private suspend fun expectedDuration(task: DownloadTaskEntity): Long {
        val metadata = database.onlineRefDao().getByPlatformId(task.platform, task.platformSongId)?.platformMetadataJson ?: "{}"
        return AudioCompleteness.expectedDurationMs(task.platform, metadata, task.durationMs)
    }

    private suspend fun inspectDownload(task: DownloadTaskEntity, uri: Uri): InspectedAudio {
        val inspected = AndroidAudioProbe.inspect(context, uri, validatePackets = true)
        AudioFormatProbe.requireRequestedQuality(task.targetQuality, inspected.info)
        AudioCompleteness.requireComplete(expectedDuration(task), inspected.durationMs)
        return inspected
    }

    private suspend fun abandonPublication(task: DownloadTaskEntity, reason: String): DownloadTaskEntity {
        task.targetUri?.let { value ->
            val uri = Uri.parse(value)
            database.localAssetDao().getAssetByUri(value)?.let { database.localAssetDao().updateAvailability(it.id, false, reason) }
            // An exposed file belongs to the user's music collection; retain it for repair.
            if (ownedMedia(uri)?.pending == true) context.contentResolver.delete(uri, null, null)
        }
        return task.copy(targetUri = null, publishToken = null, publishStage = null, resourceEtag = null)
    }

    private suspend fun publish(task: DownloadTaskEntity, generation: Long, file: File,
        format: DetectedAudioFormat, ticket: PublicationTicket) {
        reserve(task.id, file.length())
        var current = mutate(task.id, generation) { it.copy(publishStage = "ALLOCATED") }
        publicationCheckpoint?.invoke("ALLOCATED")
        val values = ContentValues().apply {
            put(MediaStore.Audio.Media.DISPLAY_NAME, ticket.pendingName + "." + format.extension)
            put(MediaStore.Audio.Media.TITLE, task.title); put(MediaStore.Audio.Media.ARTIST, task.artist)
            put(MediaStore.Audio.Media.ALBUM, task.album); put(MediaStore.Audio.Media.MIME_TYPE, format.mimeType)
            put(MediaStore.Audio.Media.RELATIVE_PATH, "Music/PickAudio"); put(MediaStore.Audio.Media.IS_PENDING, 1)
        }
        val uri = context.contentResolver.insert(collection, values) ?: error("无法创建音乐文件")
        try {
            current = mutate(task.id, generation) { it.copy(targetUri = uri.toString(), publishStage = "CREATED") }
            publicationCheckpoint?.invoke("CREATED")
            context.contentResolver.openOutputStream(uri)?.use { output ->
                file.inputStream().use { input ->
                    val buffer = ByteArray(32768)
                    var copied = 0L
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val count = input.read(buffer)
                        if (count < 0) break
                        output.write(buffer, 0, count)
                        copied += count
                        reservations[task.id] = (file.length() - copied).coerceAtLeast(0)
                    }
                }
            } ?: error("无法写入音乐文件")
            verifyOutput(uri, file.length(), ticket.sha256)
            current = mutate(task.id, generation) { it.copy(publishStage = "COPIED") }
            publicationCheckpoint?.invoke("COPIED")
            commands.withLock {
                val row = downloadDao.getTaskById(task.id)
                if (!DownloadLease.canWrite(row, generation)) throw CancellationException("任务已暂停")
                database.withTransaction {
                    require(database.trackDao().getTrackById(task.trackId) != null) { "歌曲记录已被移除" }
                    database.localAssetDao().insertOrUpdate(LocalAssetEntity(trackId = task.trackId, uri = uri.toString(),
                        sourceType = "DOWNLOADED", fileSize = file.length(), mimeType = format.mimeType,
                        format = format.extension, isAvailable = false, fileHash = ticket.sha256, folderName = "Music/PickAudio",
                        folderId = "media:external_primary:Music/PickAudio", audioInfoJson = format.encode()))
                    current = row!!.copy(publishStage = "REGISTERED")
                    downloadDao.insertOrUpdate(current)
                }
            }
            publicationCheckpoint?.invoke("REGISTERED")
            finalizePublication(current, uri, generation)
        } catch (e: Exception) {
            withContext(NonCancellable) {
                val row = downloadDao.getTaskById(task.id)
                if (row?.publishStage != "REGISTERED" && row?.status != "COMPLETED") {
                    if (ownedMedia(uri)?.pending == true) context.contentResolver.delete(uri, null, null)
                    database.localAssetDao().deleteByUri(uri.toString())
                    commands.withLock {
                        val latest = downloadDao.getTaskById(task.id)
                        if (latest?.targetUri == uri.toString()) downloadDao.insertOrUpdate(latest.copy(targetUri = null, publishStage = "VERIFIED"))
                    }
                }
            }
            throw e
        }
    }

    private suspend fun finalizePublication(task: DownloadTaskEntity, uri: Uri, generation: Long?) = withContext(NonCancellable) {
        commands.withLock {
            val row = downloadDao.getTaskById(task.id) ?: error("下载任务不存在")
            if (generation != null && !DownloadLease.canWrite(row, generation)) throw CancellationException("任务已暂停")
            // A newer enqueue may supersede cancellation while its exposed file is inspected.
            if (task.status == "CANCELLED" &&
                (row.status != "CANCELLED" || row.executionGeneration != task.executionGeneration)) return@withLock
            require(ownedMedia(uri) != null) { "目标文件不属于此下载" }
            val safe = { value: String -> value.replace(Regex("[\\\\/:*?\"<>|]"), "_").take(60) }
            val existingAsset = database.localAssetDao().getAssetByUri(uri.toString())
            val mimeSub = context.contentResolver.getType(uri)?.substringAfterLast('/')?.lowercase()
            val extension = existingAsset?.format?.takeIf { it.isNotBlank() } ?: when (mimeSub) {
                "mpeg", "mp3" -> "mp3"
                "mp4", "x-m4a", "m4a" -> "m4a"
                "flac", "x-flac" -> "flac"
                "wav", "x-wav", "vnd.wave" -> "wav"
                "aac", "mp4a-latm", "x-aac" -> "aac"
                "ogg", "opus" -> "ogg"
                else -> mimeSub?.removePrefix("x-") ?: "audio"
            }
            val update = ContentValues().apply {
                put(MediaStore.Audio.Media.DISPLAY_NAME, "${safe(row.artist)} - ${safe(row.title)} [${row.targetQuality}].$extension")
                put(MediaStore.Audio.Media.IS_PENDING, 0)
            }
            check(context.contentResolver.update(uri, update, null, null) > 0) { "无法公开音乐文件，请继续下载以重试" }
            publicationCheckpoint?.invoke("EXPOSED")
            val duration = expectedDuration(row).takeIf { it > 0 } ?: row.durationMs
            database.withTransaction {
                val asset = database.localAssetDao().getAssetByUri(uri.toString())
                if (asset != null) database.localAssetDao().updateAvailability(asset.id, true)
                else database.localAssetDao().insertOrUpdate(LocalAssetEntity(trackId = row.trackId, uri = uri.toString(),
                    sourceType = "DOWNLOADED", fileSize = row.totalBytes, mimeType = context.contentResolver.getType(uri),
                    format = extension, fileHash = PublicationTicket.decode(row.publishToken)?.sha256, folderName = "Music/PickAudio"))
                database.trackDao().getTrackById(row.trackId)?.let { database.trackDao().insertOrUpdate(it.copy(durationMs = duration.takeIf { it > 0 } ?: it.durationMs)) }
                if (runCatching { preferences.autoAddDownloadToLibrary.first() }.getOrDefault(false)) {
                    database.trackDao().addToLibrary(row.trackId, System.currentTimeMillis())
                }
                downloadDao.insertOrUpdate(row.copy(status = "COMPLETED", targetUri = uri.toString(), publishStage = "COMPLETED",
                    durationMs = duration, downloadedBytes = row.totalBytes, bytesPerSecond = 0, etaSeconds = null, errorMessage = null, updatedAt = System.currentTimeMillis()))
            }
        }
    }

    private data class OwnedMedia(val pending: Boolean)
    private val collection get() = MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
    private fun ownedMedia(uri: Uri): OwnedMedia? {
        if (uri.scheme != "content" || uri.authority != "media") return null
        return context.contentResolver.query(uri, arrayOf(MediaStore.MediaColumns.OWNER_PACKAGE_NAME, MediaStore.MediaColumns.IS_PENDING), null, null, null)?.use {
            if (!it.moveToFirst() || it.getString(0) != context.packageName) null else OwnedMedia(it.getInt(1) != 0)
        }
    }
    private fun findPending(ticket: PublicationTicket): Uri? = context.contentResolver.query(collection,
        arrayOf(MediaStore.Audio.Media._ID), "${MediaStore.MediaColumns.DISPLAY_NAME} LIKE ? AND ${MediaStore.MediaColumns.IS_PENDING} = 1 AND ${MediaStore.MediaColumns.OWNER_PACKAGE_NAME} = ?",
        arrayOf(ticket.pendingName + ".%", context.packageName), null)?.use {
        if (it.moveToFirst()) android.content.ContentUris.withAppendedId(collection, it.getLong(0)) else null
    }

    private suspend fun verifyOutput(uri: Uri, expectedBytes: Long, expectedHash: String?) {
        require(ownedMedia(uri) != null) { "音乐文件已移除或身份不匹配" }
        val hash = MessageDigest.getInstance("SHA-256")
        var count = 0L
        context.contentResolver.openInputStream(uri)?.use { input ->
            val buffer = ByteArray(32768)
            while (true) {
                currentCoroutineContext().ensureActive()
                val read = input.read(buffer)
                if (read < 0) break
                count += read
                require(count <= MAX_AUDIO_BYTES) { "文件超过允许大小" }
                hash.update(buffer, 0, read)
            }
        } ?: error("无法读取音乐文件")
        require(count > 0 && expectedBytes > 0 && count == expectedBytes) { "公开文件尚未完整" }
        expectedHash?.let { expected -> require(hash.digest().joinToString("") { "%02x".format(it) } == expected) { "公开文件校验失败" } }
    }

    private suspend fun cleanupOutput(task: DownloadTaskEntity) {
        task.targetUri?.let {
            val uri = Uri.parse(it)
            if (ownedMedia(uri)?.pending == true) context.contentResolver.delete(uri, null, null)
            database.localAssetDao().getAssetByUri(it)?.takeIf { !it.isAvailable }?.let { database.localAssetDao().deleteByUri(it.uri) }
        }
        PublicationTicket.decode(task.publishToken)?.let { ticket ->
            findPending(ticket)?.let { context.contentResolver.delete(it, null, null) }
        }
    }

    private fun isAccessible(value: String?): Boolean {
        if (value == null) return false
        val uri = Uri.parse(value)
        if (ownedMedia(uri)?.pending != false) return false
        return try { context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { true } ?: false }
        catch (_: FileNotFoundException) { false }
    }

    suspend fun deleteDownloadForTrack(trackId: String): Boolean {
        suspendTrackOperations(setOf(trackId))
        try {
            val dao = database.localAssetDao()
            val assets = dao.getAssetsForTrack(trackId).filter { it.sourceType == "DOWNLOADED" }
            if (assets.isEmpty()) return false
            for (asset in assets) {
                dao.updateAvailability(asset.id, false, com.pickaudio.data.repository.DELETION_PENDING)
                try {
                    com.pickaudio.data.repository.deleteAudioAsset(context, asset.uri)
                    withContext(NonCancellable) { database.withTransaction {
                        dao.deleteByUri(asset.uri)
                        downloadDao.getAllTasksSync().filter { it.trackId == trackId && it.targetUri == asset.uri }
                            .forEach { downloadDao.deleteTask(it.id) }
                    } }
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) {
                    val access = com.pickaudio.data.repository.checkAssetAccess(context, Uri.parse(asset.uri))
                    dao.finishDeletion(asset.id, access.available, access.reason)
                    return false
                }
            }
            downloadDao.deleteTasksByTrackId(trackId)
            return true
        } finally {
            withContext(NonCancellable) { releaseTrackOperations(setOf(trackId)) }
        }
    }

    companion object {
        const val JOB_ID = 2040
        val ACTIVE_STATES = DownloadLease.activeStates
        private const val MIN_SPACE = 4 * 1024 * 1024L
        private const val MAX_AUDIO_BYTES = 2 * 1024 * 1024 * 1024L
    }
}
