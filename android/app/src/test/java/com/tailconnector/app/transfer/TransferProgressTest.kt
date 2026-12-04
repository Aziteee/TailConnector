package com.tailconnector.app.transfer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TransferProgressTest {

    @Test
    fun formatsBytesAndSpeedAndSummary() {
        assertEquals("512 B", TransferFormatters.formatBytes(512L))
        assertEquals("4 KB", TransferFormatters.formatBytes(4096L))
        assertEquals("1.5 MB", TransferFormatters.formatBytes(1_572_864L))
        assertEquals("2.00 GB", TransferFormatters.formatBytes(2L * 1024L * 1024L * 1024L))
        assertEquals("", TransferFormatters.formatSpeed(0L))
        assertEquals("1.5 MB/s", TransferFormatters.formatSpeed(1_572_864L))

        val known = TransferProgressState(
            jobId = "job1",
            targetName = "DESKTOP",
            fileName = "archive.zip",
            fileIndex = 0,
            totalFiles = 2,
            bytesSent = 524_288L,
            totalBytes = 1_048_576L,
            speedBytesPerSec = 1_048_576L,
            status = TransferStatus.TRANSFERRING
        )
        assertEquals(50, known.percent)
        assertEquals("50% · 512 KB / 1.0 MB · 1.0 MB/s", TransferFormatters.formatProgressSummary(known))

        val unknown = known.copy(totalBytes = -1L)
        assertNull(unknown.percent)
        assertEquals("512 KB · 1.0 MB/s", TransferFormatters.formatProgressSummary(unknown))
    }
}
