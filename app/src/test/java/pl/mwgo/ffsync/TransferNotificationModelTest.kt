package pl.mwgo.ffsync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TransferNotificationModelTest {

    @Test
    fun `idle state produces NONE snapshot`() {
        val snap = TransferNotificationModel.build(
            downloading = false,
            importing = null,
            progress = null,
            activeTransfers = 0,
            reconnecting = false,
        )
        assertEquals(TransferNotificationModel.Mode.NONE, snap.mode)
        assertNull(snap.percent)
        assertFalse(snap.canStop)
    }

    @Test
    fun `preparing bulk import shows indeterminate progress with stop`() {
        val snap = TransferNotificationModel.build(
            downloading = true,
            importing = null,
            progress = null,
            activeTransfers = 0,
            reconnecting = false,
        )
        assertEquals(TransferNotificationModel.Mode.PREPARING_IMPORT, snap.mode)
        assertNull(snap.percent)
        assertTrue(snap.canStop)
    }

    @Test
    fun `bulk import computes overall percent and filename detail`() {
        val progress = TransferProgress(
            filename = "DSCF0105.JPG",
            bytesDone = 10_000_000L,
            totalBytes = 20_000_000L,
            bytesPerSecond = 10_000_000.0,
            fileIndex = 2,
            fileCount = 10,
            key = "k105",
        )
        val snap = TransferNotificationModel.build(
            downloading = true,
            importing = 2 to 10,
            progress = progress,
            activeTransfers = 1,
            reconnecting = false,
        )
        assertEquals(TransferNotificationModel.Mode.BULK_IMPORT, snap.mode)
        assertEquals(25, snap.percent)
        assertEquals(2, snap.currentIndex)
        assertEquals(10, snap.totalCount)
        assertEquals("DSCF0105.JPG · 50% · 10.0 MB/s · 1s", snap.detail)
        assertTrue(snap.canStop)
    }

    @Test
    fun `single video download formats detailed percent, megabytes, speed, and eta`() {
        val progress = TransferProgress(
            filename = "DSCF0088.MOV",
            bytesDone = 150_000_000L,
            totalBytes = 300_000_000L,
            bytesPerSecond = 25_000_000.0,
            fileIndex = 0,
            fileCount = 1,
            key = "video-key",
        )
        val snap = TransferNotificationModel.build(
            downloading = false,
            importing = null,
            progress = progress,
            activeTransfers = 1,
            reconnecting = false,
        )
        assertEquals(TransferNotificationModel.Mode.SINGLE_DOWNLOAD, snap.mode)
        assertEquals(50, snap.percent)
        assertEquals("DSCF0088.MOV", snap.filename)
        assertEquals("50% · 150.0 MB / 300.0 MB · 25.0 MB/s · 6s", snap.detail)
        assertTrue(snap.canStop)
    }

    @Test
    fun `single download with gigabyte size and unknown speed omits speed and eta cleanly`() {
        val progress = TransferProgress(
            filename = "DSCF0099.MOV",
            bytesDone = 500_000_000L,
            totalBytes = 1_500_000_000L,
            bytesPerSecond = 0.0,
            fileIndex = 0,
            fileCount = 1,
        )
        assertEquals("33% · 500.0 MB / 1.50 GB", TransferNotificationModel.describeSingleFile(progress))
    }

    @Test
    fun `reconnecting takes precedence over active import with indeterminate bar`() {
        val snap = TransferNotificationModel.build(
            downloading = true,
            importing = 4 to 20,
            progress = null,
            activeTransfers = 1,
            reconnecting = true,
        )
        assertEquals(TransferNotificationModel.Mode.RECONNECTING, snap.mode)
        assertNull(snap.percent)
        assertEquals(4, snap.currentIndex)
        assertEquals(20, snap.totalCount)
        assertTrue(snap.canStop)
    }
}
