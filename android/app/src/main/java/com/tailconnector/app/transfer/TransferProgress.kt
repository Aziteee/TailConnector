package com.tailconnector.app.transfer

import java.util.Locale

enum class TransferStatus {
    PREPARING,
    TRANSFERRING,
    COMPLETED,
    FAILED,
    CANCELLED
}

data class TransferProgressState(
    val jobId: String,
    val targetName: String,
    val fileName: String,
    val fileIndex: Int,
    val totalFiles: Int,
    val bytesSent: Long,
    val totalBytes: Long,
    val speedBytesPerSec: Long,
    val status: TransferStatus,
    val succeededCount: Int = 0,
    val errorMessage: String? = null
) {
    val fraction: Float?
        get() = if (totalBytes > 0L) (bytesSent.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f) else null

    val percent: Int?
        get() = fraction?.let { (it * 100f).toInt().coerceIn(0, 100) }

    val isActive: Boolean
        get() = status == TransferStatus.PREPARING || status == TransferStatus.TRANSFERRING
}

object TransferFormatters {

    fun formatBytes(bytes: Long): String {
        val safe = bytes.coerceAtLeast(0L)
        return when {
            safe < 1024L -> "$safe B"
            safe < 1024L * 1024L -> "${safe / 1024L} KB"
            safe < 1024L * 1024L * 1024L -> {
                val mb = safe.toDouble() / (1024.0 * 1024.0)
                String.format(Locale.US, "%.1f MB", mb)
            }
            else -> {
                val gb = safe.toDouble() / (1024.0 * 1024.0 * 1024.0)
                String.format(Locale.US, "%.2f GB", gb)
            }
        }
    }

    fun formatSpeed(bytesPerSec: Long): String {
        if (bytesPerSec <= 0L) return ""
        return "${formatBytes(bytesPerSec)}/s"
    }

    fun formatProgressSummary(state: TransferProgressState): String {
        val parts = mutableListOf<String>()
        state.percent?.let { parts.add("$it%") }
        if (state.totalBytes > 0L) {
            parts.add("${formatBytes(state.bytesSent)} / ${formatBytes(state.totalBytes)}")
        } else if (state.bytesSent > 0L) {
            parts.add(formatBytes(state.bytesSent))
        }
        val speed = formatSpeed(state.speedBytesPerSec)
        if (speed.isNotEmpty()) {
            parts.add(speed)
        }
        return parts.joinToString(" · ")
    }
}
