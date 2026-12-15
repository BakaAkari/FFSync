package pl.mwgo.ffsync

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder

class FujiPtpTest {

    @Test
    fun `init packet carries fuji's version, guid and the name`() {
        val packet = FujiPtp.initPacket("Pixel")
        assertEquals(82, packet.size)
        assertArrayEquals(
            byteArrayOf(0x52, 0, 0, 0, 1, 0, 0, 0, 0xF2.toByte(), 0xE4.toByte(), 0x53, 0x8F.toByte()),
            packet.copyOfRange(0, 12),
        )
        assertArrayEquals(
            byteArrayOf(0xAD.toByte(), 0xA5.toByte(), 0x48, 0x5D, 0x87.toByte(), 0xB2.toByte(), 0x7F, 0x0B),
            packet.copyOfRange(12, 20),
        )
        assertArrayEquals(byteArrayOf(0, 0, 0, 0), packet.copyOfRange(24, 28))
        assertEquals("Pixel", String(packet.copyOfRange(28, 38), Charsets.UTF_16LE))
        assertEquals(0, packet[38].toInt())
    }

    @Test
    fun `init packet embeds client ipv4 in reverse byte order at offset 24`() {
        val packet = FujiPtp.initPacket("OPPO-Find-N6", InetAddress.getByName("192.168.0.132"))
        assertEquals(82, packet.size)
        assertArrayEquals(
            byteArrayOf(0x84.toByte(), 0x00, 0xA8.toByte(), 0xC0.toByte()),
            packet.copyOfRange(24, 28),
        )
        assertEquals("OPPO-Find-N6", String(packet.copyOfRange(28, 52), Charsets.UTF_16LE))
        assertEquals(0, packet[52].toInt())
    }

    @Test
    fun `open retries init on the same socket after RC_BUSY before succeeding`() {
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
            val initPackets = java.util.concurrent.CopyOnWriteArrayList<ByteArray>()
            val accepts = java.util.concurrent.atomic.AtomicInteger(0)
            val mockCamera = Thread {
                runCatching {
                    server.accept().use { accepted ->
                        accepts.incrementAndGet()
                        val input = java.io.DataInputStream(accepted.getInputStream())
                        val output = accepted.getOutputStream()
                        // First two Init_Command_Request packets answered with INIT_FAIL + RC_BUSY (0x2019).
                        repeat(2) {
                            val len = Integer.reverseBytes(input.readInt())
                            val rest = ByteArray(len - 4).also { input.readFully(it) }
                            initPackets += le(4).putInt(len).array() + rest
                            output.write(le(12).putInt(12).putInt(5).putInt(FujiPtp.RC_BUSY).array())
                            output.flush()
                        }
                        // Third Init_Command_Request succeeds with INIT_ACK (type 2).
                        val len = Integer.reverseBytes(input.readInt())
                        val rest = ByteArray(len - 4).also { input.readFully(it) }
                        initPackets += le(4).putInt(len).array() + rest
                        output.write(le(12).putInt(12).putInt(2).putInt(1).array())
                        output.flush()
                        // Then answer OpenSession (0x1002) with RC_OK.
                        val cmdLen = Integer.reverseBytes(input.readInt())
                        val cmdBody = ByteBuffer.wrap(ByteArray(cmdLen - 4).also { input.readFully(it) }).order(ByteOrder.LITTLE_ENDIAN)
                        cmdBody.short // type
                        cmdBody.short // code
                        val txId = cmdBody.int
                        output.write(FujiPtp.container(3, FujiPtp.RC_OK, txId, ByteArray(0)))
                        output.flush()
                    }
                }
            }.apply { start() }

            val ptp = FujiPtp.open(
                host = server.inetAddress.hostAddress!!,
                port = server.localPort,
                name = "OPPO-Find-N6",
                bind = {},
                timeoutMs = 2_000,
                busyRetryDelayMs = 10L,
            )
            ptp.abort()
            mockCamera.join(2_000)

            assertEquals("must reuse the same TCP socket across RC_BUSY retries", 1, accepts.get())
            assertEquals(3, initPackets.size)
            // Loopback 127.0.0.1 reversed is [1, 0, 0, 127].
            assertArrayEquals(byteArrayOf(1, 0, 0, 127), initPackets[0].copyOfRange(24, 28))
        }
    }

    @Test
    fun `command is a usb style container`() {
        val bytes = FujiPtp.command(1, 0x1015, 7, intArrayOf(0xD212))
        assertArrayEquals(byteArrayOf(16, 0, 0, 0, 1, 0, 0x15, 0x10, 7, 0, 0, 0, 0x12, 0xD2.toByte(), 0, 0), bytes)
    }

    @Test
    fun `events are a count and code value pairs`() {
        val data = le(2 + 12).putShort(2).putShort(0xDF00.toShort()).putInt(6).putShort(0xD222.toShort()).putInt(0x9E).array()
        assertEquals(mapOf(0xDF00 to 6, 0xD222 to 0x9E), FujiPtp.parseEvents(data))
    }

    @Test
    fun `handles are a ptp array`() {
        assertEquals(listOf(1, 2, 5), FujiPtp.parseHandles(le(16).putInt(3).putInt(1).putInt(2).putInt(5).array()))
        assertEquals(emptyList<Int>(), FujiPtp.parseHandles(ByteArray(0)))
    }

    @Test
    fun `object info yields name, date and size`() {
        val buffer = le(200)
            .putInt(0x10000001).putShort(0x3801).putShort(0).putInt(12_345_678)
            .putShort(0x3801).putInt(9000).putInt(160).putInt(120)
            .putInt(7728).putInt(5152).putInt(24).putInt(0).putShort(0).putInt(0).putInt(0)
        string(buffer, "DSCF0042.JPG")
        string(buffer, "20261101T105400")
        val info = FujiPtp.parseObjectInfo(42, buffer.array())
        assertEquals("DSCF0042.JPG", info.filename)
        assertEquals("20261101T105400", info.captureDate)
        assertEquals(12_345_678L, info.size)
        assertEquals(7728, info.width)
        assertEquals(true, info.isJpeg)
    }

    @Test
    fun `the thumbnail is cut out of the exif head`() {
        val thumb = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 1, 2, 3, 0xFF.toByte(), 0xD9.toByte())
        val head = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE1.toByte(), 9, 9) + thumb + byteArrayOf(7, 7)
        assertArrayEquals(thumb, FujiPtp.embeddedJpeg(head))
        assertEquals(null, FujiPtp.embeddedJpeg(byteArrayOf(1, 2, 3)))
    }

    @Test
    fun `a raw is known by fuji's format code or by its name`() {
        assertTrue(info(FujiPtp.FORMAT_RAF, "DSCF0042.RAF").isRaw)
        assertTrue(info(0x3800, "DSCF0042.raf").isRaw)
        assertFalse(info(FujiPtp.FORMAT_JPEG, "DSCF0042.JPG").isRaw)
        assertFalse(info(FujiPtp.FORMAT_QUICKTIME, "DSCF0042.MOV").isRaw)
        assertTrue(FujiPtp.isRawName("dscf0042.Raf"))
        assertFalse(FujiPtp.isRawName("DSCF0042.RAF.JPG"))
    }

    @Test
    fun `a raw has fuji's raw type, the others theirs`() {
        assertEquals("image/x-fuji-raf", FujiPtp.mimeType("DSCF0042.RAF"))
        assertEquals("image/jpeg", FujiPtp.mimeType("DSCF0042.JPG"))
        assertEquals("video/quicktime", FujiPtp.mimeType("DSCF0042.MOV"))
        assertEquals("video/mp4", FujiPtp.mimeType("DSCF0042.MP4"))
    }

    @Test
    fun `a raw's jpeg is where its head says`() {
        val raf = raf(at = 300)
        assertEquals(300L to JPEG.size, FujiPtp.rafJpegRange(raf))
        assertArrayEquals(JPEG, FujiPtp.rafEmbeddedJpeg(raf))
    }

    @Test
    fun `a head pointing past what was read is searched instead, past the exif thumbnail's end`() {
        val raf = raf(at = 300, declaredAt = 0x7FFF_FF00)
        assertArrayEquals(JPEG, FujiPtp.rafEmbeddedJpeg(raf))
    }

    @Test
    fun `a raw's jpeg cut short is none, not its thumbnail`() {
        val raf = raf(at = 300, declaredAt = 0x7FFF_FF00)
        assertNull(FujiPtp.rafEmbeddedJpeg(raf.copyOf(300 + JPEG.size - 4)))
    }

    @Test
    fun `anything else is no raw`() {
        assertNull(FujiPtp.rafEmbeddedJpeg(JPEG))
        assertNull(FujiPtp.rafEmbeddedJpeg(ByteArray(0)))
        assertNull(FujiPtp.rafEmbeddedJpeg("FUJIFILMCCD-RAW".toByteArray()))
        assertNull(FujiPtp.rafJpegRange(raf(at = 300, declaredLength = 0)))
        assertNull(FujiPtp.rafJpegRange(raf(at = 300, declaredAt = 10)))
        // A raw whose head points nowhere and with no JPEG after it.
        assertNull(FujiPtp.rafEmbeddedJpeg(raf(at = 300, declaredAt = 0x7FFF_FF00).copyOf(300)))
    }

    @Test
    fun `the jpeg's end is found past the thumbnail, stuffed bytes and restarts`() {
        assertEquals(JPEG.size, FujiPtp.jpegEnd(JPEG, 0))
        assertNull(FujiPtp.jpegEnd(JPEG.copyOf(JPEG.size - 1), 0))
    }

    @Test
    fun `a raw's jpeg is read alone, from a 512 byte boundary`() {
        val raf = raf(at = 1000, tail = 5000)
        val reads = mutableListOf<Pair<Long, Int>>()
        val jpeg = FujiPtp.rafJpeg(200) { offset, size ->
            reads += offset to size
            raf.copyOfRange(offset.toInt(), minOf(raf.size, offset.toInt() + size))
        }
        assertArrayEquals(JPEG, jpeg)
        assertEquals(0L to 200, reads[0])
        assertEquals(512L, reads[1].first)
        assertTrue(reads.all { (offset, size) -> offset + size <= 1000 + JPEG.size })
    }

    @Test
    fun `a file that is no raw is read no further than its head`() {
        val reads = mutableListOf<Long>()
        assertNull(FujiPtp.rafJpeg(0) { offset, size -> reads += offset; JPEG.copyOf(size) })
        assertEquals(listOf(0L), reads)
    }

    @Test
    fun `raf thumbnail head reads only one head chunk for a multi-megabyte raw`() {
        // Simulate a 2 MiB embedded JPEG starting at offset 200 inside a RAF, with an EXIF thumbnail in its header.
        val bigJpeg = JPEG.copyOf(JPEG.size - 2) + ByteArray(512 * 1024) { 0x22 } + bytes(0xFF, 0xD9)
        val raf = ByteArray(200 + bigJpeg.size + 64) { 0x11 }
        val header = ByteBuffer.wrap(raf).order(ByteOrder.BIG_ENDIAN)
        "FUJIFILMCCD-RAW 0201FF383501GFX100S II".toByteArray().copyInto(raf)
        raf.fill(0, 39, 84)
        header.putInt(84, 200).putInt(88, bigJpeg.size)
        bigJpeg.copyInto(raf, 200)

        val reads = mutableListOf<Pair<Long, Int>>()
        val jpegHead = FujiPtp.rafThumbnailHead(128 * 1024) { offset, size ->
            reads += offset to size
            raf.copyOfRange(offset.toInt(), minOf(raf.size, offset.toInt() + size))
        }
        assertEquals(1, reads.size)
        assertEquals(0L to 128 * 1024, reads.single())
        assertTrue(jpegHead != null && FujiPtp.embeddedJpeg(jpegHead) != null)
    }

    @Test
    fun `raf thumbnail head returns null when embedded jpeg has no exif thumbnail`() {
        val plainJpeg = bytes(0xFF, 0xD8, 0xFF, 0xDA, 0x00, 0x04, 0x01, 0x00, 0x12, 0x34, 0xFF, 0xD9)
        val raf = ByteArray(200 + plainJpeg.size) { 0x11 }
        val header = ByteBuffer.wrap(raf).order(ByteOrder.BIG_ENDIAN)
        "FUJIFILMCCD-RAW 0201FF383501GFX100S II".toByteArray().copyInto(raf)
        raf.fill(0, 39, 84)
        header.putInt(84, 200).putInt(88, plainJpeg.size)
        plainJpeg.copyInto(raf, 200)

        val head = FujiPtp.rafThumbnailHead(1024) { offset, size ->
            raf.copyOfRange(offset.toInt(), minOf(raf.size, offset.toInt() + size))
        }
        assertNull(head)
    }

    @Test
    fun `open closes its socket when init read times out`() {
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
            var clientSocket: Socket? = null
            val silentServer = Thread {
                runCatching {
                    server.accept().use { accepted ->
                        // Hold connection open silently until client closes on timeout.
                        accepted.soTimeout = 2_000
                        runCatching { accepted.getInputStream().readBytes() }
                    }
                }
            }.apply { start() }
            val error = runCatching {
                FujiPtp.open(
                    host = server.inetAddress.hostAddress!!,
                    port = server.localPort,
                    name = "Pixel",
                    bind = { clientSocket = it },
                    timeoutMs = 200,
                )
            }.exceptionOrNull()
            assertTrue("expected SocketTimeoutException, got $error", error is java.net.SocketTimeoutException)
            assertTrue("timed-out socket must be closed immediately", clientSocket?.isClosed == true)
            silentServer.join(2_000)
        }
    }

    @Test
    fun `the socket is bound and its buffer set before it connects`() {
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
            Socket().use { socket ->
                var boundUnconnected = false
                FujiPtp.prepare(socket) { boundUnconnected = !it.isConnected && it.receiveBufferSize < FujiPtp.RECEIVE_BUFFER * 2 }
                assertTrue(boundUnconnected)
                assertTrue(socket.receiveBufferSize >= FujiPtp.RECEIVE_BUFFER)
                assertTrue(socket.keepAlive)
                assertTrue(socket.tcpNoDelay)
                socket.connect(InetSocketAddress(server.inetAddress, server.localPort), 1_000)
                assertTrue(socket.isConnected)
                assertTrue(socket.receiveBufferSize >= FujiPtp.RECEIVE_BUFFER)
            }
        }
    }

    @Test
    fun `a socket that cannot be bound is not connected past the vpn`() {
        Socket().use { socket ->
            val error = runCatching { FujiPtp.prepare(socket) { throw java.net.SocketException("EPERM") } }.exceptionOrNull()
            assertTrue(error is java.net.SocketException)
            assertFalse(socket.isConnected)
        }
    }

    // region GetObjectPropValue

    @Test
    fun `a property's string is a count then utf-16`() {
        assertEquals("DSCF0001.RAF", FujiPtp.parsePropString(ptpString("DSCF0001.RAF")))
        assertEquals("20261213T195000", FujiPtp.parsePropString(ptpString("20261213T195000")))
        assertEquals("", FujiPtp.parsePropString(ByteArray(0)))
        assertEquals("", FujiPtp.parsePropString(byteArrayOf(0)))
        // Cut short by the camera: what came is kept.
        assertEquals("DSCF", FujiPtp.parsePropString(ptpString("DSCF0001.RAF").copyOf(1 + 8)))
    }

    @Test
    fun `a size is uint64, or uint32 on some bodies`() {
        assertEquals(123_456_789_012L, FujiPtp.parsePropSize(le(8).putLong(123_456_789_012L).array()))
        assertEquals(0xFFFF_FFF0L, FujiPtp.parsePropSize(le(4).putInt(0xFFFF_FFF0.toInt()).array()))
        assertEquals(118_000_000L, FujiPtp.parsePropSize(le(4).putInt(118_000_000).array()))
        assertEquals(0L, FujiPtp.parsePropSize(byteArrayOf(1, 2)))
        assertEquals(0L, FujiPtp.parsePropSize(ByteArray(0)))
    }

    @Test
    fun `a capture date is eight digits, a T and six more`() {
        assertTrue(FujiPtp.isValidCaptureDate("20261213T195000"))
        assertTrue(FujiPtp.isValidCaptureDate("20261213T195000.0"))
        assertFalse(FujiPtp.isValidCaptureDate("2"))
        assertFalse(FujiPtp.isValidCaptureDate(""))
        assertFalse(FujiPtp.isValidCaptureDate("2026"))
        assertFalse(FujiPtp.isValidCaptureDate("20261213 195000"))
        assertFalse(FujiPtp.isValidCaptureDate("2026121xT195000"))
        assertFalse(FujiPtp.isValidCaptureDate("20261213T1950"))
    }

    @Test
    fun `a format is told by the name`() {
        assertEquals(FujiPtp.FORMAT_RAF, FujiPtp.inferFormat("DSCF0001.RAF"))
        assertEquals(FujiPtp.FORMAT_JPEG, FujiPtp.inferFormat("DSCF0001.JPG"))
        assertEquals(FujiPtp.FORMAT_JPEG, FujiPtp.inferFormat("dscf0001.jpeg"))
        assertEquals(FujiPtp.FORMAT_QUICKTIME, FujiPtp.inferFormat("DSCF0001.MOV"))
        assertEquals(FujiPtp.FORMAT_QUICKTIME, FujiPtp.inferFormat("DSCF0001.MP4"))
        assertEquals(FujiPtp.FORMAT_UNDEFINED, FujiPtp.inferFormat("DSCF0001.HIF"))
        assertTrue(info(FujiPtp.inferFormat("DSCF0001.RAF"), "DSCF0001.RAF").isRaw)
        assertTrue(info(FujiPtp.inferFormat("DSCF0001.JPG"), "DSCF0001.JPG").isJpeg)
    }

    @Test
    fun `the quick info asks for date, name and size, in that order`() {
        FakeCamera { _, params ->
            when (params[1]) {
                FujiPtp.OPC_DATE_CREATED -> FujiPtp.RC_OK to ptpString("20261213T195000")
                FujiPtp.OPC_OBJECT_FILE_NAME -> FujiPtp.RC_OK to ptpString("DSCF0007.RAF")
                else -> FujiPtp.RC_OK to le(8).putLong(5_000_000_000L).array()
            }
        }.use { camera ->
            val info = camera.ptp().use { it.objectInfoFast(7) }
            assertEquals(FujiPtp.ObjectInfo(7, FujiPtp.FORMAT_RAF, 5_000_000_000L, 0, 0, "DSCF0007.RAF", "20261213T195000"), info)
            assertEquals(
                listOf(FujiPtp.OPC_DATE_CREATED, FujiPtp.OPC_OBJECT_FILE_NAME, FujiPtp.OPC_OBJECT_SIZE).map { FujiPtp.OC_GET_OBJECT_PROP_VALUE to listOf(7, it) },
                camera.asked,
            )
        }
    }

    @Test
    fun `a camera without GetObjectPropValue is found out in one round trip`() {
        FakeCamera { _, _ -> FujiPtp.RC_OPERATION_NOT_SUPPORTED to null }.use { camera ->
            assertNull(camera.ptp().use { it.objectInfoFast(3) })
            assertEquals(1, camera.asked.size)
        }
    }

    @Test
    fun `a placeholder date of 2 is no answer`() {
        FakeCamera { _, _ -> FujiPtp.RC_OK to ptpString("2") }.use { camera ->
            assertNull(camera.ptp().use { it.objectInfoFast(3) })
            assertEquals(listOf(FujiPtp.OC_GET_OBJECT_PROP_VALUE to listOf(3, FujiPtp.OPC_DATE_CREATED)), camera.asked)
        }
    }

    @Test
    fun `no name is no answer, no size is size 0`() {
        FakeCamera { _, params ->
            when (params[1]) {
                FujiPtp.OPC_DATE_CREATED -> FujiPtp.RC_OK to ptpString("20261213T195000")
                else -> 0x2002 to null
            }
        }.use { camera ->
            assertNull(camera.ptp().use { it.objectInfoFast(3) })
            assertEquals(2, camera.asked.size)
        }
        FakeCamera { _, params ->
            when (params[1]) {
                FujiPtp.OPC_DATE_CREATED -> FujiPtp.RC_OK to ptpString("20261213T195000")
                FujiPtp.OPC_OBJECT_FILE_NAME -> FujiPtp.RC_OK to ptpString("DSCF0003.JPG")
                else -> 0x2002 to null
            }
        }.use { camera ->
            val info = camera.ptp().use { it.objectInfoFast(3) }!!
            assertEquals(0L, info.size)
            assertEquals(FujiPtp.FORMAT_JPEG, info.format)
            assertTrue(info.isJpeg)
        }
    }

    @Test
    fun `a dropped link is no fallback but an error`() {
        FakeCamera(hangUp = true) { _, _ -> FujiPtp.RC_OK to null }.use { camera ->
            val error = runCatching { camera.ptp().use { it.objectInfoFast(3) } }.exceptionOrNull()
            assertTrue(error is java.io.IOException)
        }
    }

    @Test
    fun `thumb calls GetThumb 0x100A and returns jpeg bytes on OK`() {
        FakeCamera { _, _ -> FujiPtp.RC_OK to JPEG }.use { camera ->
            val bytes = camera.ptp().use { it.thumb(42) }
            assertArrayEquals(JPEG, bytes)
            assertEquals(listOf(FujiPtp.OC_GET_THUMB to listOf(42)), camera.asked)
        }
    }

    @Test
    fun `thumb returns null on error, empty, or non-jpeg payload`() {
        FakeCamera { _, _ -> FujiPtp.RC_OPERATION_NOT_SUPPORTED to null }.use { camera ->
            assertNull(camera.ptp().use { it.thumb(42) })
        }
        FakeCamera { _, _ -> FujiPtp.RC_OK to ByteArray(0) }.use { camera ->
            assertNull(camera.ptp().use { it.thumb(42) })
        }
        FakeCamera { _, _ -> FujiPtp.RC_OK to byteArrayOf(0x00, 0x01, 0x02, 0x03) }.use { camera ->
            assertNull(camera.ptp().use { it.thumb(42) })
        }
    }

    @Test
    fun `transact handles zero, single, and multi-packet data payloads`() {
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
            val mock = Thread {
                runCatching {
                    server.accept().use { accepted ->
                        val input = java.io.DataInputStream(accepted.getInputStream())
                        val output = accepted.getOutputStream()
                        repeat(3) { step ->
                            val length = Integer.reverseBytes(input.readInt())
                            val body = ByteBuffer.wrap(ByteArray(length - 4).also { input.readFully(it) }).order(ByteOrder.LITTLE_ENDIAN)
                            body.short
                            val code = body.short.toInt() and 0xFFFF
                            val id = body.int
                            when (step) {
                                0 -> { /* zero data packets */ }
                                1 -> output.write(FujiPtp.container(2, code, id, byteArrayOf(10, 20, 30)))
                                2 -> {
                                    output.write(FujiPtp.container(2, code, id, byteArrayOf(1, 2, 3)))
                                    output.write(FujiPtp.container(2, code, id, byteArrayOf(4, 5)))
                                }
                            }
                            output.write(FujiPtp.container(3, FujiPtp.RC_OK, id, ByteArray(0)))
                            output.flush()
                        }
                    }
                }
            }.apply { start() }
            Socket().use { socket ->
                socket.connect(InetSocketAddress(server.inetAddress, server.localPort), 1_000)
                socket.soTimeout = 2_000
                val ptp = FujiPtp.over(socket)
                assertArrayEquals(ByteArray(0), ptp.transact(FujiPtp.OC_GET_THUMB, 1).data)
                assertArrayEquals(byteArrayOf(10, 20, 30), ptp.transact(FujiPtp.OC_GET_THUMB, 2).data)
                assertArrayEquals(byteArrayOf(1, 2, 3, 4, 5), ptp.transact(FujiPtp.OC_GET_THUMB, 3).data)
            }
            mock.join(2_000)
        }
    }

    // region Dual-slot and search-mode helpers

    @Test
    fun `peerSlots maps Fujifilm DualSlotStatus 0 through 7 accurately`() {
        assertEquals(emptyList<Int>(), FujiPtp.peerSlots(0))
        assertEquals(listOf(2), FujiPtp.peerSlots(1))
        assertEquals(listOf(1), FujiPtp.peerSlots(2))
        assertEquals(listOf(4), FujiPtp.peerSlots(3))
        assertEquals(listOf(3), FujiPtp.peerSlots(4))
        assertEquals(listOf(6, 7), FujiPtp.peerSlots(5))
        assertEquals(listOf(5, 7), FujiPtp.peerSlots(6))
        assertEquals(listOf(5, 6), FujiPtp.peerSlots(7))
        assertEquals(emptyList<Int>(), FujiPtp.peerSlots(-1))
        assertEquals(emptyList<Int>(), FujiPtp.peerSlots(8))
    }

    @Test
    fun `searchFilterCount and hexPreview summarize raw PTP payloads`() {
        assertEquals(0, FujiPtp.searchFilterCount(null))
        assertEquals(0, FujiPtp.searchFilterCount(ByteArray(2)))
        assertEquals(0, FujiPtp.searchFilterCount(le(4).putInt(0).array()))
        assertEquals(3, FujiPtp.searchFilterCount(le(8).putInt(3).putInt(0xD601).array()))
        assertEquals("empty", FujiPtp.hexPreview(ByteArray(0)))
        assertEquals("01 02 03", FujiPtp.hexPreview(byteArrayOf(1, 2, 3), maxBytes = 4))
        assertEquals("01 02 ...", FujiPtp.hexPreview(byteArrayOf(1, 2, 3), maxBytes = 2))
    }

    @Test
    fun `getDualSlotStatus retries RC_BUSY and parses uint8 slot status`() {
        var calls = 0
        FakeCamera { _, _ ->
            if (++calls < 3) FujiPtp.RC_BUSY to null else FujiPtp.RC_OK to byteArrayOf(2)
        }.use { camera ->
            assertEquals(2, camera.ptp().use { it.getDualSlotStatus(maxRetries = 5, retryDelayMs = 1L) })
            assertEquals(3, calls)
            assertEquals(FujiPtp.OC_GET_DEVICE_PROP_VALUE to listOf(FujiPtp.DPC_DUAL_SLOT_STATUS), camera.asked.first())
        }
        FakeCamera { _, _ -> FujiPtp.RC_OPERATION_NOT_SUPPORTED to null }.use { camera ->
            assertNull(camera.ptp().use { it.getDualSlotStatus(maxRetries = 3, retryDelayMs = 1L) })
            assertEquals(1, camera.asked.size)
        }
    }

    @Test
    fun `setDualSlotStatus writes uint8 payload and retries RC_BUSY`() {
        var calls = 0
        FakeCamera(expectOutData = setOf(FujiPtp.OC_SET_DEVICE_PROP_VALUE)) { _, _ ->
            if (++calls == 1) FujiPtp.RC_BUSY to null else FujiPtp.RC_OK to null
        }.use { camera ->
            assertTrue(camera.ptp().use { it.setDualSlotStatus(2, maxRetries = 4, retryDelayMs = 1L) })
            assertEquals(2, calls)
            assertEquals(FujiPtp.OC_SET_DEVICE_PROP_VALUE to listOf(FujiPtp.DPC_DUAL_SLOT_STATUS), camera.asked[0])
            assertArrayEquals(byteArrayOf(2), camera.receivedData[0])
            assertArrayEquals(byteArrayOf(2), camera.receivedData[1])
        }
    }

    @Test
    fun `resetSearchMode sends 4 zero bytes to 0x9051 and getSearchMode reads 0x9052`() {
        val activeFilter = le(4).putInt(1).array()
        FakeCamera(expectOutData = setOf(FujiPtp.OC_FUJI_SET_SEARCH_MODE)) { code, _ ->
            when (code) {
                FujiPtp.OC_FUJI_GET_SEARCH_MODE -> FujiPtp.RC_OK to activeFilter
                FujiPtp.OC_FUJI_SET_SEARCH_MODE -> FujiPtp.RC_OK to null
                else -> FujiPtp.RC_OPERATION_NOT_SUPPORTED to null
            }
        }.use { camera ->
            camera.ptp().use { ptp ->
                assertArrayEquals(activeFilter, ptp.getSearchMode())
                assertTrue(ptp.resetSearchMode())
            }
            assertEquals(FujiPtp.OC_FUJI_GET_SEARCH_MODE to emptyList<Int>(), camera.asked[0])
            assertEquals(FujiPtp.OC_FUJI_SET_SEARCH_MODE to emptyList<Int>(), camera.asked[1])
            assertArrayEquals(ByteArray(4), camera.receivedData.single())
        }
    }

    @Test
    fun `storageIds and standardObjectHandles parse standard PTP arrays`() {
        FakeCamera { code, _ ->
            when (code) {
                FujiPtp.OC_GET_STORAGE_IDS -> FujiPtp.RC_OK to le(12).putInt(2).putInt(0x10000001).putInt(0x20000001).array()
                FujiPtp.OC_GET_OBJECT_HANDLES -> FujiPtp.RC_OK to le(12).putInt(2).putInt(10).putInt(20).array()
                else -> FujiPtp.RC_OPERATION_NOT_SUPPORTED to null
            }
        }.use { camera ->
            camera.ptp().use { ptp ->
                assertEquals(listOf(0x10000001, 0x20000001), ptp.storageIds())
                assertEquals(listOf(10, 20), ptp.standardObjectHandles())
            }
        }
    }

    // endregion

    /**
     * A camera on the loopback answering each operation as [answer] says: a
     * response code and the data, if any. [hangUp] closes the connection at
     * the first operation instead.
     */
    private class FakeCamera(
        private val hangUp: Boolean = false,
        private val expectOutData: Set<Int> = emptySet(),
        private val answer: (code: Int, params: List<Int>) -> Pair<Int, ByteArray?>,
    ) : AutoCloseable {
        private val server = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        val asked: MutableList<Pair<Int, List<Int>>> = java.util.concurrent.CopyOnWriteArrayList()
        val receivedData: MutableList<ByteArray> = java.util.concurrent.CopyOnWriteArrayList()
        private val thread = Thread {
            runCatching {
                server.accept().use { socket ->
                    val input = java.io.DataInputStream(socket.getInputStream())
                    val output = socket.getOutputStream()
                    while (true) {
                        val length = Integer.reverseBytes(input.readInt())
                        val body = ByteBuffer.wrap(ByteArray(length - 4).also { input.readFully(it) }).order(ByteOrder.LITTLE_ENDIAN)
                        body.short // type
                        val code = body.short.toInt() and 0xFFFF
                        val id = body.int
                        val params = List(body.remaining() / 4) { body.int }
                        if (code in expectOutData) {
                            val dataLen = Integer.reverseBytes(input.readInt())
                            val dataBody = ByteArray(dataLen - 4).also { input.readFully(it) }
                            receivedData += dataBody.copyOfRange(8, dataBody.size)
                        }
                        asked += code to params
                        if (hangUp) return@use
                        val (response, data) = answer(code, params)
                        if (data != null) output.write(FujiPtp.container(2, code, id, data))
                        output.write(FujiPtp.container(3, response, id, ByteArray(0)))
                        output.flush()
                    }
                }
            }
        }.apply { start() }

        fun ptp(): FujiPtp {
            val socket = Socket()
            socket.connect(InetSocketAddress(server.inetAddress, server.localPort), 1_000)
            socket.soTimeout = 2_000
            return FujiPtp.over(socket)
        }

        override fun close() {
            server.close()
            thread.join(2_000)
        }
    }

    private fun <T> FujiPtp.use(block: (FujiPtp) -> T): T = try {
        block(this)
    } finally {
        abort()
    }

    private fun ptpString(text: String): ByteArray {
        val buffer = le(1 + (text.length + 1) * 2)
        string(buffer, text)
        return buffer.array()
    }

    // endregion

    private fun info(format: Int, name: String) = FujiPtp.ObjectInfo(1, format, 0, 0, 0, name, "")

    /** A RAF: its head, the JPEG at [at] (or where [declaredAt] says), then raw data with an end marker of its own. */
    private fun raf(at: Int, declaredAt: Int = at, declaredLength: Int = JPEG.size, tail: Int = 64): ByteArray {
        val bytes = ByteArray(at + JPEG.size + tail) { 0x11 }
        val head = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
        "FUJIFILMCCD-RAW 0201FF383501GFX100S II".toByteArray().copyInto(bytes)
        bytes.fill(0, 39, 84)
        head.putInt(84, declaredAt).putInt(88, declaredLength)
        JPEG.copyInto(bytes, at)
        bytes[bytes.size - 2] = 0xFF.toByte()
        bytes[bytes.size - 1] = 0xD9.toByte()
        return bytes
    }

    private fun string(buffer: ByteBuffer, text: String) {
        buffer.put((text.length + 1).toByte())
        text.forEach { buffer.putChar(it) }
        buffer.putShort(0)
    }

    private fun le(size: Int) = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN)

    private companion object {
        private fun bytes(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }

        /** SOI, an APP1 holding a whole thumbnail of its own, a scan with a stuffed FF and a restart, EOI. */
        val JPEG = bytes(0xFF, 0xD8) +
            bytes(0xFF, 0xE1, 0x00, 0x0E) + "Exif".toByteArray() + bytes(0, 0, 0xFF, 0xD8, 0x01, 0x02, 0xFF, 0xD9) +
            bytes(0xFF, 0xDA, 0x00, 0x04, 0x01, 0x00) +
            bytes(0x12, 0xFF, 0x00, 0x34, 0xFF, 0xD0, 0x56) +
            bytes(0xFF, 0xD9)
    }
}
