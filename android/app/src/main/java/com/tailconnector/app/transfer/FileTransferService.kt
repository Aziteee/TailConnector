package com.tailconnector.app.transfer

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.provider.OpenableColumns
import androidx.core.app.NotificationCompat
import com.tailconnector.app.TailConnectorApp
import com.tailconnector.app.root.ITransferCallback
import com.tailconnector.app.ui.MainActivity
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean

data class TransferJob(
    val id: String,
    val targetStableId: String,
    val targetName: String,
    val uris: List<Uri>
)

class FileTransferService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val queue = ConcurrentLinkedQueue<TransferJob>()
    private val isProcessing = AtomicBoolean(false)
    private val cancelRequested = AtomicBoolean(false)

    @Volatile
    private var activeTransferId: String? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_CANCEL) {
            cancelRequested.set(true)
            activeTransferId?.let { id ->
                TailConnectorApp.instance.tailscaleRepository.cancelTransfer(id)
            }
            return START_NOT_STICKY
        }

        val jobId = intent?.getStringExtra(EXTRA_JOB_ID) ?: UUID.randomUUID().toString()
        val targetId = intent?.getStringExtra(EXTRA_TARGET_STABLE_ID)
        val targetName = intent?.getStringExtra(EXTRA_TARGET_NAME) ?: "Tailscale Peer"
        val uris: ArrayList<Uri>? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent?.getParcelableArrayListExtra(EXTRA_URIS, Uri::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent?.getParcelableArrayListExtra(EXTRA_URIS)
        }

        if (targetId.isNullOrBlank() || uris.isNullOrEmpty()) {
            if (!isProcessing.get() && queue.isEmpty()) stopSelf()
            return START_NOT_STICKY
        }

        val notif = buildProgressNotification(
            title = "Sending to $targetName",
            text = "Preparing ${uris.size} file(s)...",
            progress = 0,
            max = 0,
            indeterminate = true
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(PROGRESS_NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(PROGRESS_NOTIF_ID, notif)
        }

        _transferState.value = TransferProgressState(
            jobId = jobId,
            targetName = targetName,
            fileName = "Preparing...",
            fileIndex = 0,
            totalFiles = uris.size,
            bytesSent = 0L,
            totalBytes = -1L,
            speedBytesPerSec = 0L,
            status = TransferStatus.PREPARING
        )

        queue.add(
            TransferJob(
                id = jobId,
                targetStableId = targetId,
                targetName = targetName,
                uris = uris
            )
        )
        processQueueIfNeeded()
        return START_NOT_STICKY
    }

    private fun processQueueIfNeeded() {
        if (!isProcessing.compareAndSet(false, true)) return
        scope.launch {
            try {
                while (true) {
                    val job = queue.poll() ?: break
                    cancelRequested.set(false)
                    executeJob(job)
                }
            } finally {
                isProcessing.set(false)
                if (queue.isEmpty()) {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
            }
        }
    }

    private suspend fun executeJob(job: TransferJob) {
        val repo = TailConnectorApp.instance.tailscaleRepository
        val nm = getSystemService(NotificationManager::class.java)
        var succeeded = 0
        var lastError: String? = null
        var lastFileName = ""
        var lastFileSize = -1L
        var lastSent = 0L

        for ((index, uri) in job.uris.withIndex()) {
            if (cancelRequested.get()) break

            val (fileName, fileSize) = queryFileMeta(uri)
            lastFileName = fileName
            lastFileSize = fileSize
            lastSent = 0L

            val transferId = "${job.id}-$index"
            activeTransferId = transferId

            val pfd = try {
                contentResolver.openFileDescriptor(uri, "r")
            } catch (t: Throwable) {
                lastError = t.message ?: "Failed to open file"
                continue
            }
            if (pfd == null) {
                lastError = "Cannot open $fileName"
                continue
            }

            val initialState = TransferProgressState(
                jobId = job.id,
                targetName = job.targetName,
                fileName = fileName,
                fileIndex = index,
                totalFiles = job.uris.size,
                bytesSent = 0L,
                totalBytes = fileSize,
                speedBytesPerSec = 0L,
                status = TransferStatus.TRANSFERRING,
                succeededCount = succeeded
            )
            _transferState.value = initialState

            nm.notify(
                PROGRESS_NOTIF_ID,
                buildProgressNotification(
                    title = "Sending $fileName (${index + 1}/${job.uris.size}) → ${job.targetName}",
                    text = if (fileSize > 0) "0% · 0 B / ${TransferFormatters.formatBytes(fileSize)}" else "Starting...",
                    progress = 0,
                    max = if (fileSize > 0) 100 else 0,
                    indeterminate = fileSize <= 0
                )
            )

            val fileStartMs = System.currentTimeMillis()
            val done = CompletableDeferred<Pair<Boolean, String?>>()

            repo.pushFile(
                transferId = transferId,
                targetStableId = job.targetStableId,
                fileName = fileName,
                pfd = pfd,
                totalBytes = fileSize,
                callback = object : ITransferCallback.Stub() {
                    override fun onProgress(bytesSent: Long, totalBytes: Long) {
                        lastSent = bytesSent
                        val elapsedMs = (System.currentTimeMillis() - fileStartMs).coerceAtLeast(1L)
                        val speed = (bytesSent * 1000L) / elapsedMs
                        val state = TransferProgressState(
                            jobId = job.id,
                            targetName = job.targetName,
                            fileName = fileName,
                            fileIndex = index,
                            totalFiles = job.uris.size,
                            bytesSent = bytesSent,
                            totalBytes = totalBytes,
                            speedBytesPerSec = speed,
                            status = TransferStatus.TRANSFERRING,
                            succeededCount = succeeded
                        )
                        _transferState.value = state
                        val pct = state.percent ?: 0
                        val summary = TransferFormatters.formatProgressSummary(state)
                        nm.notify(
                            PROGRESS_NOTIF_ID,
                            buildProgressNotification(
                                title = "Sending $fileName (${index + 1}/${job.uris.size}) → ${job.targetName}",
                                text = summary.ifEmpty { "Transferring..." },
                                progress = pct,
                                max = 100,
                                indeterminate = totalBytes <= 0
                            )
                        )
                    }

                    override fun onComplete(success: Boolean, errorMessage: String?) {
                        done.complete(success to errorMessage)
                    }
                }
            )

            val (ok, err) = done.await()
            if (ok) {
                succeeded++
                if (fileSize > 0L) lastSent = fileSize
            } else {
                lastError = err ?: "Transfer failed"
            }
            activeTransferId = null
        }

        val finalStatus = when {
            cancelRequested.get() -> TransferStatus.CANCELLED
            succeeded == job.uris.size -> TransferStatus.COMPLETED
            else -> TransferStatus.FAILED
        }

        _transferState.value = TransferProgressState(
            jobId = job.id,
            targetName = job.targetName,
            fileName = lastFileName,
            fileIndex = (job.uris.size - 1).coerceAtLeast(0),
            totalFiles = job.uris.size,
            bytesSent = lastSent,
            totalBytes = lastFileSize,
            speedBytesPerSec = 0L,
            status = finalStatus,
            succeededCount = succeeded,
            errorMessage = if (finalStatus == TransferStatus.CANCELLED) "Cancelled" else lastError
        )

        val summaryText = when (finalStatus) {
            TransferStatus.COMPLETED -> "Sent $succeeded file(s) to ${job.targetName}"
            TransferStatus.CANCELLED -> "Transfer to ${job.targetName} cancelled ($succeeded/${job.uris.size} sent)"
            else -> "Sent $succeeded/${job.uris.size} to ${job.targetName}: ${lastError ?: "failed"}"
        }
        nm.notify(
            SUMMARY_NOTIF_ID,
            NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_upload_done)
                .setContentTitle("Taildrop Transfer")
                .setContentText(summaryText)
                .setAutoCancel(true)
                .build()
        )
    }

    private fun queryFileMeta(uri: Uri): Pair<String, Long> {
        var name = "file_${System.currentTimeMillis()}"
        var size = -1L
        if (uri.scheme == "file") {
            val filePath = uri.path
            if (!filePath.isNullOrBlank()) {
                val f = java.io.File(filePath)
                name = f.name
                size = f.length()
                return name to size
            }
        }
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)
            ?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (nameIdx >= 0 && !cursor.isNull(nameIdx)) {
                        name = cursor.getString(nameIdx)
                    }
                    if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) {
                        size = cursor.getLong(sizeIdx)
                    }
                }
            }
        return name to size
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "File Transfers",
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                description = "Taildrop file sending progress"
                setSound(null, null)
                enableVibration(false)
            }
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    private fun buildProgressNotification(
        title: String,
        text: String,
        progress: Int,
        max: Int,
        indeterminate: Boolean
    ): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val cancelIntent = PendingIntent.getService(
            this,
            2,
            Intent(this, FileTransferService::class.java).setAction(ACTION_CANCEL),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentTitle(title)
            .setContentText(text)
            .setProgress(max, progress, indeterminate)
            .setOngoing(true)
            .setSilent(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openIntent)
            .addAction(0, "Cancel", cancelIntent)
            .build()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val CHANNEL_ID = "file_transfer_progress_v2"
        private const val PROGRESS_NOTIF_ID = 2001
        private const val SUMMARY_NOTIF_ID = 2002

        const val ACTION_CANCEL = "com.tailconnector.app.action.CANCEL_TRANSFER"
        const val EXTRA_JOB_ID = "extra_job_id"
        const val EXTRA_TARGET_STABLE_ID = "extra_target_stable_id"
        const val EXTRA_TARGET_NAME = "extra_target_name"
        const val EXTRA_URIS = "extra_uris"

        private val _transferState = MutableStateFlow<TransferProgressState?>(null)
        val transferState: StateFlow<TransferProgressState?> = _transferState.asStateFlow()

        fun clearFinishedState() {
            val cur = _transferState.value
            if (cur != null && !cur.isActive) {
                _transferState.value = null
            }
        }

        fun cancelActive(context: Context) {
            val intent = Intent(context, FileTransferService::class.java).setAction(ACTION_CANCEL)
            context.startService(intent)
        }

        fun enqueue(context: Context, targetStableId: String, targetName: String, uris: List<Uri>): String {
            val jobId = UUID.randomUUID().toString()
            val intent = Intent(context, FileTransferService::class.java).apply {
                putExtra(EXTRA_JOB_ID, jobId)
                putExtra(EXTRA_TARGET_STABLE_ID, targetStableId)
                putExtra(EXTRA_TARGET_NAME, targetName)
                putParcelableArrayListExtra(EXTRA_URIS, ArrayList(uris))
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                if (uris.isNotEmpty()) {
                    val clip = ClipData.newRawUri("shared_files", uris.first())
                    for (i in 1 until uris.size) {
                        clip.addItem(ClipData.Item(uris[i]))
                    }
                    clipData = clip
                }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
            return jobId
        }
    }
}
