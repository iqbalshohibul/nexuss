package com.example.engine.core

import com.example.data.local.JobHistoryEntity
import com.example.data.model.WorkerTelemetry
import com.example.data.repository.NexusRepository
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Collections
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

enum class JobLane { COMMAND, MEDIA }

data class DispatchedJob(
    val id: String = UUID.randomUUID().toString().take(12),
    val dedupKey: String? = null,
    val lane: JobLane,
    val jobType: String,
    val title: String,
    val priority: Int = 5,
    val timeoutMs: Long = 30_000L,
    val maxRetries: Int = 0,
    val block: suspend () -> String
)

/**
 * Bounded event dispatcher isolating fast text/command workers from heavy media encoding workers.
 * Includes deduplication, back-pressure, per-job timeouts, bounded retries, graceful shutdown,
 * and live RAM/CPU/uptime telemetry.
 */
class EventDispatcher(
    private val repo: NexusRepository,
    private val cacheSizeProvider: () -> Long
) {
    private val startedAtMs = System.currentTimeMillis()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private var commandChannel = Channel<DispatchedJob>(capacity = 128)
    private var mediaChannel = Channel<DispatchedJob>(capacity = 32)
    private val workerJobs = mutableListOf<Job>()

    private val commandQueueDepth = AtomicInteger(0)
    private val mediaQueueDepth = AtomicInteger(0)
    private val activeCommandWorkers = AtomicInteger(0)
    private val activeMediaWorkers = AtomicInteger(0)
    private val totalMessagesProcessed = AtomicLong(0L)
    private var commandWorkersTotal = 4
    private var mediaWorkersTotal = 2

    private val dedupCache: MutableSet<String> = Collections.synchronizedSet(
        object : LinkedHashMap<String, Boolean>(512, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Boolean>?): Boolean = size > 500
        }.let { Collections.newSetFromMap(it) }
    )

    private val _telemetry = MutableStateFlow(WorkerTelemetry())
    val telemetry: StateFlow<WorkerTelemetry> = _telemetry.asStateFlow()

    @Volatile
    private var running = false

    private var lastCpuTimeNs = 0L
    private var lastWallTimeNs = 0L

    fun start(commandWorkers: Int = 4, mediaWorkers: Int = 2, queueCapacity: Int = 128) {
        if (running) return
        running = true
        commandWorkersTotal = commandWorkers.coerceIn(1, 12)
        mediaWorkersTotal = mediaWorkers.coerceIn(1, 6)
        commandChannel = Channel(capacity = queueCapacity.coerceIn(16, 1024))
        mediaChannel = Channel(capacity = (queueCapacity / 2).coerceIn(8, 256))

        repeat(commandWorkersTotal) {
            workerJobs.add(scope.launch(Dispatchers.Default) {
                for (job in commandChannel) {
                    commandQueueDepth.decrementAndGet().coerceAtLeast(0)
                    activeCommandWorkers.incrementAndGet()
                    try {
                        executeJob(job)
                    } finally {
                        activeCommandWorkers.decrementAndGet()
                    }
                }
            })
        }

        repeat(mediaWorkersTotal) {
            workerJobs.add(scope.launch(Dispatchers.IO) {
                for (job in mediaChannel) {
                    mediaQueueDepth.decrementAndGet().coerceAtLeast(0)
                    activeMediaWorkers.incrementAndGet()
                    try {
                        executeJob(job)
                    } finally {
                        activeMediaWorkers.decrementAndGet()
                    }
                }
            })
        }

        workerJobs.add(scope.launch {
            while (isActive && running) {
                refreshTelemetry()
                delay(1_500L)
            }
        })
    }

    fun recordMessageProcessed() {
        totalMessagesProcessed.incrementAndGet()
    }

    /**
     * Enqueues a job without blocking. Returns false if rejected by deduplication or back-pressure.
     */
    fun enqueue(job: DispatchedJob): Boolean {
        if (!running) return false
        if (job.dedupKey != null && !dedupCache.add(job.dedupKey)) {
            return false
        }
        val sent = when (job.lane) {
            JobLane.COMMAND -> commandChannel.trySend(job).isSuccess.also { if (it) commandQueueDepth.incrementAndGet() }
            JobLane.MEDIA -> mediaChannel.trySend(job).isSuccess.also { if (it) mediaQueueDepth.incrementAndGet() }
        }
        if (!sent) {
            scope.launch {
                repo.log("WARN", "Dispatcher", "Antrean ${job.lane} penuh (back-pressure): ${job.title}")
            }
        }
        return sent
    }

    private suspend fun executeJob(job: DispatchedJob) {
        val createdAt = System.currentTimeMillis()
        repo.recordJob(
            JobHistoryEntity(
                jobId = job.id,
                jobType = job.jobType,
                title = job.title,
                priority = job.priority,
                status = "RUNNING",
                createdAt = createdAt
            )
        )

        var attempt = 0
        var lastErr = ""
        while (attempt <= job.maxRetries) {
            val start = System.currentTimeMillis()
            try {
                val output = withTimeout(job.timeoutMs) { job.block() }
                val duration = System.currentTimeMillis() - start
                repo.recordJob(
                    JobHistoryEntity(
                        jobId = job.id,
                        jobType = job.jobType,
                        title = job.title,
                        priority = job.priority,
                        status = "SUCCESS",
                        durationMs = duration,
                        outputInfo = output.take(300),
                        createdAt = createdAt,
                        finishedAt = System.currentTimeMillis()
                    )
                )
                return
            } catch (e: TimeoutCancellationException) {
                lastErr = "Timeout (${job.timeoutMs / 1000}s)"
                repo.recordJob(
                    JobHistoryEntity(
                        jobId = job.id,
                        jobType = job.jobType,
                        title = job.title,
                        priority = job.priority,
                        status = "TIMEOUT",
                        durationMs = System.currentTimeMillis() - start,
                        errorMessage = lastErr,
                        createdAt = createdAt,
                        finishedAt = System.currentTimeMillis()
                    )
                )
                repo.log("WARN", "Dispatcher", "Job timeout: ${job.title} ($lastErr)")
                return
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                lastErr = e.message ?: "Error tidak diketahui"
                if (attempt < job.maxRetries) {
                    attempt++
                    delay(400L * attempt)
                } else {
                    repo.recordJob(
                        JobHistoryEntity(
                            jobId = job.id,
                            jobType = job.jobType,
                            title = job.title,
                            priority = job.priority,
                            status = "FAILED",
                            durationMs = System.currentTimeMillis() - start,
                            errorMessage = lastErr.take(300),
                            createdAt = createdAt,
                            finishedAt = System.currentTimeMillis()
                        )
                    )
                    repo.log("ERROR", "Dispatcher", "Job gagal [${job.jobType}]: ${job.title} -> $lastErr")
                    return
                }
            }
        }
    }

    fun refreshTelemetry() {
        val rt = Runtime.getRuntime()
        val usedMb = ((rt.totalMemory() - rt.freeMemory()) / (1024L * 1024L)).coerceAtLeast(1L)
        val maxMb = (rt.maxMemory() / (1024L * 1024L)).coerceAtLeast(1L)

        val nowCpuNs = try {
            android.os.Process.getElapsedCpuTime() * 1_000_000L
        } catch (_: Exception) {
            0L
        }
        val nowWallNs = System.nanoTime()
        val cpuPct = if (lastWallTimeNs > 0 && nowWallNs > lastWallTimeNs) {
            val deltaCpu = (nowCpuNs - lastCpuTimeNs).coerceAtLeast(0L)
            val deltaWall = nowWallNs - lastWallTimeNs
            val cores = rt.availableProcessors().coerceAtLeast(1)
            ((deltaCpu.toFloat() / (deltaWall * cores)) * 100f).coerceIn(0f, 100f)
        } else {
            0f
        }
        lastCpuTimeNs = nowCpuNs
        lastWallTimeNs = nowWallNs

        _telemetry.value = WorkerTelemetry(
            uptimeMs = (System.currentTimeMillis() - startedAtMs).coerceAtLeast(0L),
            usedRamMb = usedMb,
            maxRamMb = maxMb,
            cpuPercent = cpuPct,
            commandQueueDepth = commandQueueDepth.get(),
            mediaQueueDepth = mediaQueueDepth.get(),
            activeCommandWorkers = activeCommandWorkers.get(),
            activeMediaWorkers = activeMediaWorkers.get(),
            commandWorkersTotal = commandWorkersTotal,
            mediaWorkersTotal = mediaWorkersTotal,
            messagesProcessed = totalMessagesProcessed.get(),
            cacheSizeBytes = cacheSizeProvider()
        )
    }

    suspend fun shutdown() {
        running = false
        commandChannel.close()
        mediaChannel.close()
        workerJobs.forEach { it.cancel() }
        workerJobs.clear()
        scope.cancel()
    }
}
