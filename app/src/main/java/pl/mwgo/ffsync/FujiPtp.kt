package pl.mwgo.ffsync

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.IOException
import java.io.OutputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * PTP over the camera's own Wi-Fi, the way a Fujifilm camera speaks it: a PTP/IP
 * init packet with Fuji's protocol version, then USB-style PTP containers on the
 * same TCP connection. One transaction at a time; every call blocks.
 */
class FujiPtp private constructor(private val socket: Socket) {

    private val input = DataInputStream(BufferedInputStream(socket.getInputStream(), INPUT_BUFFER))
    private val output: OutputStream = socket.getOutputStream()
    private var transaction = 1

    class Response(val code: Int, val params: List<Int>, val data: ByteArray)

    class PtpException(message: String, val code: Int = 0) : IOException(message)

    /** Standard ObjectInfo dataset, reduced to what is used here. */
    data class ObjectInfo(
        val handle: Int,
        val format: Int,
        val size: Long,
        val width: Int,
        val height: Int,
        val filename: String,
        val captureDate: String,
        val slot: Int = 0,
    ) {
        val isJpeg: Boolean get() = format == FORMAT_JPEG || filename.endsWith(".JPG", ignoreCase = true)
        val isVideo: Boolean get() = format == FORMAT_QUICKTIME || isVideoName(filename)
        val isRaw: Boolean get() = format == FORMAT_RAF || isRawName(filename)
    }

    /** Every operation and its answer, for the log. */
    var trace: ((String) -> Unit)? = null

    fun transact(code: Int, vararg params: Int, out: ByteArray? = null): Response {
        val id = transaction++
        trace?.invoke("-> 0x%04X %s%s".format(code, params.joinToString(" ") { "0x%X".format(it) }, out?.let { " +${it.size} B" } ?: ""))
        output.write(command(CONTAINER_COMMAND, code, id, params))
        if (out != null) output.write(container(CONTAINER_DATA, code, id, out))
        output.flush()
        // Zero-copy fast path: almost every PTP reply (including 1 MiB download chunks and
        // GetThumb) arrives in a single CONTAINER_DATA packet; avoid intermediate ByteArrayOutputStream copies.
        var firstData: ByteArray? = null
        var extraData: ByteArrayOutputStream? = null
        while (true) {
            val length = readU32()
            val type = readU16()
            val responseCode = readU16()
            readU32()
            val body = ByteArray(length - HEADER).also { input.readFully(it) }
            when (type) {
                CONTAINER_DATA -> {
                    val first = firstData
                    if (first == null) {
                        firstData = body
                    } else {
                        val stream = extraData ?: ByteArrayOutputStream(first.size + body.size).also {
                            it.write(first)
                            extraData = it
                        }
                        stream.write(body)
                    }
                }
                CONTAINER_RESPONSE -> {
                    val buffer = ByteBuffer.wrap(body).order(ByteOrder.LITTLE_ENDIAN)
                    val responseParams = List(body.size / 4) { buffer.int }
                    val payload = extraData?.toByteArray() ?: firstData ?: EMPTY_BYTES
                    trace?.invoke("<- 0x%04X data %d B".format(responseCode, payload.size))
                    return Response(responseCode, responseParams, payload)
                }
                else -> throw PtpException("Unexpected container type $type")
            }
        }
    }

    /** Like [transact], but anything other than OK is an exception. */
    fun call(code: Int, vararg params: Int, out: ByteArray? = null): Response {
        val response = transact(code, *params, out = out)
        if (response.code != RC_OK) {
            throw PtpException("Operation 0x%04X answered 0x%04X".format(code, response.code), response.code)
        }
        return response
    }

    fun getProperty(property: Int): ByteArray = call(OC_GET_DEVICE_PROP_VALUE, property).data

    fun getPropertyInt(property: Int): Int = le(getProperty(property)).let { buffer ->
        when (buffer.remaining()) {
            0 -> 0
            1 -> buffer.get().toInt() and 0xFF
            2, 3 -> buffer.short.toInt() and 0xFFFF
            else -> buffer.int
        }
    }

    fun setProperty8(property: Int, value: Int) {
        call(OC_SET_DEVICE_PROP_VALUE, property, out = byteArrayOf((value and 0xFF).toByte()))
    }

    fun setProperty16(property: Int, value: Int) {
        call(OC_SET_DEVICE_PROP_VALUE, property, out = le(2).putShort(value.toShort()).array())
    }

    fun setProperty(property: Int, value: ByteArray) {
        call(OC_SET_DEVICE_PROP_VALUE, property, out = value)
    }

    /**
     * Reads Fuji's DualSlotStatus (0xD244, UINT8): 0 on single-slot bodies,
     * 1/2 for dual SD slots, 3/4 for dual-slot pair, 5/6/7 for triple-slot.
     * Returns null when the camera does not support 0xD244.
     */
    fun getDualSlotStatus(maxRetries: Int = 5, retryDelayMs: Long = 100L): Int? {
        repeat(maxRetries.coerceAtLeast(1)) { attempt ->
            val response = transact(OC_GET_DEVICE_PROP_VALUE, DPC_DUAL_SLOT_STATUS)
            if (response.code == RC_OK && response.data.isNotEmpty()) {
                return response.data[0].toInt() and 0xFF
            }
            if (response.code != RC_BUSY) return null
            if (attempt + 1 < maxRetries && retryDelayMs > 0) Thread.sleep(retryDelayMs)
        }
        return null
    }

    /**
     * Switches the active SD card slot via 0x1016 0xD244 (UINT8), retrying on
     * RC_BUSY (0x2019) just like XApp's ImportImageModel.setCardSlotStatus.
     */
    fun setDualSlotStatus(status: Int, maxRetries: Int = 6, retryDelayMs: Long = 150L): Boolean {
        val payload = byteArrayOf((status and 0xFF).toByte())
        repeat(maxRetries.coerceAtLeast(1)) { attempt ->
            val response = transact(OC_SET_DEVICE_PROP_VALUE, DPC_DUAL_SLOT_STATUS, out = payload)
            if (response.code == RC_OK) return true
            if (response.code != RC_BUSY) return false
            if (attempt + 1 < maxRetries && retryDelayMs > 0) Thread.sleep(retryDelayMs)
        }
        return false
    }

    /** Reads the camera's active search/filter criteria (0x9052 GetSearchModeAll), or null if unsupported. */
    fun getSearchMode(): ByteArray? {
        val response = transact(OC_FUJI_GET_SEARCH_MODE)
        return if (response.code == RC_OK) response.data else null
    }

    /**
     * Clears all camera-side image filters via 0x9051 SetSearchModeAll with a
     * 4-byte uint32 count = 0 payload (matches libFTLPTPIP.so FTL_PTP_SetSearchModeAll).
     */
    fun resetSearchMode(): Boolean =
        transact(OC_FUJI_SET_SEARCH_MODE, out = ByteArray(4)).code == RC_OK

    /** Standard PTP GetStorageIDs (0x1004); empty when unsupported. */
    fun storageIds(): List<Int> {
        val response = transact(OC_GET_STORAGE_IDS)
        return if (response.code == RC_OK) parseHandles(response.data) else emptyList()
    }

    /** Standard PTP GetObjectHandles (0x1007) fallback; empty when unsupported. */
    fun standardObjectHandles(storageId: Int = 0xFFFF_FFFF.toInt()): List<Int> {
        val response = transact(OC_GET_OBJECT_HANDLES, storageId, 0, 0)
        return if (response.code == RC_OK) parseHandles(response.data) else emptyList()
    }

    /** Property changes since the last call, as code to value. */
    fun events(): Map<Int, Int> = parseEvents(getProperty(DPC_EVENTS))

    fun objectInfo(handle: Int, slot: Int = 0): ObjectInfo =
        parseObjectInfo(handle, call(OC_GET_OBJECT_INFO, handle).data, slot)

    /**
     * Camera-generated thumbnail via standard PTP GetThumb (0x100A), matching
     * Fujifilm XApp's FTL_PTP_GetThumb: single round-trip with no prior
     * GetObjectInfo, serving JPEG, RAF, and MOV thumbnails (~8–25 KiB).
     * Returns null when the camera refuses or sends non-JPEG data.
     */
    fun thumb(handle: Int): ByteArray? {
        val response = transact(OC_GET_THUMB, handle)
        if (response.code != RC_OK || response.data.size < 4) return null
        if (response.data[0] != 0xFF.toByte() || response.data[1] != 0xD8.toByte()) return null
        return response.data
    }

    /**
     * What [objectInfo] says of a picture, read property by property with
     * GetObjectPropValue: on some bodies many times faster. Null where the
     * camera does not answer so, or answers nonsense, as a date of "2": the
     * listing then goes on with [objectInfo]. The date is asked first, so a
     * camera that cannot is found out in one round trip. No width and height:
     * nothing that reads a file trusts the listing's, it asks [objectInfo] again.
     */
    fun objectInfoFast(handle: Int, slot: Int = 0): ObjectInfo? {
        val date = transact(OC_GET_OBJECT_PROP_VALUE, handle, OPC_DATE_CREATED)
        if (date.code != RC_OK) return null
        val captureDate = parsePropString(date.data)
        if (!isValidCaptureDate(captureDate)) return null
        val name = transact(OC_GET_OBJECT_PROP_VALUE, handle, OPC_OBJECT_FILE_NAME)
        if (name.code != RC_OK) return null
        val filename = parsePropString(name.data)
        if (filename.isBlank()) return null
        val size = transact(OC_GET_OBJECT_PROP_VALUE, handle, OPC_OBJECT_SIZE)
            .let { if (it.code == RC_OK) parsePropSize(it.data) else 0L }
        return ObjectInfo(handle, inferFormat(filename), size, 0, 0, filename, captureDate, slot)
    }


    fun partial(handle: Int, offset: Long, size: Int): ByteArray =
        call(OC_GET_PARTIAL_OBJECT, handle, offset.toInt(), size).data

    /** How long a reply may take; the camera may be waiting for a tap on its own screen. */
    var timeoutMs: Int
        get() = socket.soTimeout
        set(value) {
            socket.soTimeout = value
        }

    fun close() {
        runCatching { transact(OC_CLOSE_SESSION) }
        runCatching { socket.close() }
    }

    /** The connection cut without closing the session first: for one already dead, whose reply would only be waited out. */
    fun abort() {
        runCatching { socket.close() }
    }

    private fun readU32(): Int = Integer.reverseBytes(input.readInt())

    private fun readU16(): Int = java.lang.Short.reverseBytes(input.readShort()).toInt() and 0xFFFF

    companion object {
        const val HOST = "192.168.0.1"
        const val PORT = 55740

        const val OC_OPEN_SESSION = 0x1002
        const val OC_CLOSE_SESSION = 0x1003
        const val OC_GET_STORAGE_IDS = 0x1004
        const val OC_GET_NUM_OBJECTS = 0x1006
        const val OC_GET_OBJECT_HANDLES = 0x1007
        const val OC_GET_OBJECT_INFO = 0x1008
        const val OC_GET_THUMB = 0x100A
        const val OC_DELETE_OBJECT = 0x100B
        const val OC_GET_DEVICE_PROP_VALUE = 0x1015
        const val OC_SET_DEVICE_PROP_VALUE = 0x1016
        const val OC_GET_PARTIAL_OBJECT = 0x101B
        /** MTP's GetObjectPropValue: a handle and one of the OPC_ codes. */
        const val OC_GET_OBJECT_PROP_VALUE = 0x9803
        const val OPC_OBJECT_SIZE = 0xDC04
        const val OPC_OBJECT_FILE_NAME = 0xDC07
        const val OPC_DATE_CREATED = 0xDC08
        const val OC_FUJI_IMPORT_FOLDERS = 0x9050
        const val OC_FUJI_SET_SEARCH_MODE = 0x9051
        const val OC_FUJI_GET_SEARCH_MODE = 0x9052
        const val OC_FUJI_IMPORT_DATES = 0x9053
        const val OC_FUJI_EXTENSION_INFO = 0x9054
        const val OC_FUJI_EXTENSION_THUMB = 0x9055
        /** What the extension operations take for the newest picture. */
        const val LATEST = 0x10000001
        const val DPC_UNKNOWN_D22B = 0xD22B
        /** Active SD card slot status on multi-slot bodies (UINT8: 0 single, 1/2 dual, 3/4 pair, 5/6/7 triple). */
        const val DPC_DUAL_SLOT_STATUS = 0xD244

        const val RC_OK = 0x2001
        const val RC_OPERATION_NOT_SUPPORTED = 0x2005
        const val RC_STORE_NOT_AVAILABLE = 0x2013
        const val RC_BUSY = 0x2019
        const val RC_SESSION_OPEN = 0x201E

        /** Changed properties, polled: a count, then code and value pairs. */
        const val DPC_EVENTS = 0xD212
        /** What a full size download is: 2 the original, 1 a resized copy. */
        const val DPC_COMPRESS = 0xD226
        const val DPC_CORRECT_SIZE = 0xD227
        const val DPC_OBJECT_COUNT = 0xD620
        const val DPC_OBJECT_HANDLES = 0xD621
        /** The client's mode; 20 is XApp viewing the camera's pictures. */
        const val DPC_CLIENT_STATE = 0xDF01
        const val DPC_PHOTO_VIEW_VERSION = 0xDF28
        const val CLIENT_IMAGE_VIEW_XAPP = 20

        const val FORMAT_JPEG = 0x3801
        /** The camera's MOV films. */
        const val FORMAT_QUICKTIME = 0x300D
        /** Fuji's own code for its RAF raws; some bodies list them as undefined 0x3800, known then by name. */
        const val FORMAT_RAF = 0xB103
        const val FORMAT_UNDEFINED = 0x3800

        /**
         * Other selectable slot status codes belonging to the same multi-slot
         * configuration as [slotStatus] (exact XApp ImportImageModel mapping):
         * 1<->2 (dual SD), 3<->4 (dual pair), 5<->6<->7 (triple), 0 = single.
         */
        fun peerSlots(slotStatus: Int): List<Int> = when (slotStatus) {
            1 -> listOf(2)
            2 -> listOf(1)
            3 -> listOf(4)
            4 -> listOf(3)
            5 -> listOf(6, 7)
            6 -> listOf(5, 7)
            7 -> listOf(5, 6)
            else -> emptyList()
        }

        fun slotLabel(slotStatus: Int): String = when (slotStatus) {
            0 -> "single"
            1, 3, 5 -> "slot1($slotStatus)"
            2, 4, 6 -> "slot2($slotStatus)"
            7 -> "slot3(7)"
            else -> "slot($slotStatus)"
        }

        /** Number of active filter entries reported by 0x9052 GetSearchModeAll (first uint32). */
        fun searchFilterCount(data: ByteArray?): Int {
            if (data == null || data.size < 4) return 0
            return le(data).int
        }

        /** Compact hex preview for diagnostic logs. */
        fun hexPreview(data: ByteArray, maxBytes: Int = 24): String {
            if (data.isEmpty()) return "empty"
            val shown = minOf(data.size, maxBytes)
            val hex = (0 until shown).joinToString(" ") { "%02x".format(data[it]) }
            return if (data.size > shown) "$hex ..." else hex
        }

        fun isVideoName(filename: String): Boolean =
            filename.endsWith(".MOV", ignoreCase = true) || filename.endsWith(".MP4", ignoreCase = true)

        fun isRawName(filename: String): Boolean = filename.endsWith(".RAF", ignoreCase = true)

        /** The format code GetObjectInfo would give, from the name alone, as GetObjectPropValue is not asked for it. */
        fun inferFormat(filename: String): Int = when {
            isRawName(filename) -> FORMAT_RAF
            isVideoName(filename) -> FORMAT_QUICKTIME
            filename.endsWith(".JPG", ignoreCase = true) || filename.endsWith(".JPEG", ignoreCase = true) -> FORMAT_JPEG
            else -> FORMAT_UNDEFINED
        }

        /** "20261213T195000" and longer; never the "2" some firmware answers for every picture. */
        fun isValidCaptureDate(date: String): Boolean =
            date.length >= 15 && date[8] == 'T' && (0 until 8).all { date[it].isAsciiDigit() } && (9 until 15).all { date[it].isAsciiDigit() }

        private fun Char.isAsciiDigit() = this in '0'..'9'

        /** A property's string: a count of UTF-16 characters, the closing zero among them, then those. */
        fun parsePropString(data: ByteArray): String = le(data).ptpString()

        /** An object's size: uint64 as MTP has it, or the uint32 of some bodies; 0 for anything shorter. */
        fun parsePropSize(data: ByteArray): Long = when {
            data.size >= 8 -> le(data).long
            data.size >= 4 -> le(data).int.toLong() and 0xFFFFFFFFL
            else -> 0L
        }

        fun mimeType(filename: String): String = when {
            filename.endsWith(".MOV", ignoreCase = true) -> "video/quicktime"
            filename.endsWith(".MP4", ignoreCase = true) -> "video/mp4"
            isRawName(filename) -> "image/x-fuji-raf"
            else -> "image/jpeg"
        }
        const val CHUNK = 0x100000
        /** Asked for before connecting: the window the SYN offers is fixed then, see [prepare]. */
        const val RECEIVE_BUFFER = 1024 * 1024
        private const val INPUT_BUFFER = 64 * 1024
        private val EMPTY_BYTES = ByteArray(0)

        private const val HEADER = 12
        private const val ALIGNMENT = 512L
        private val RAF_MAGIC = "FUJIFILMCCD-RAW ".toByteArray(Charsets.US_ASCII)
        /** Through the JPEG's offset and length, big-endian at 84 and 88. */
        private const val RAF_HEADER = 92
        private const val RAF_JPEG_OFFSET = 84
        /** Larger than any preview a camera puts in its raw: past this the head is not believed. */
        private const val RAF_JPEG_MAX = 64L * 1024 * 1024
        private const val CONTAINER_COMMAND = 1
        private const val CONTAINER_DATA = 2
        private const val CONTAINER_RESPONSE = 3
        private const val INIT_COMMAND_REQUEST = 1
        private const val INIT_FAIL = 5
        private const val INIT_BUSY_RETRIES = 6
        private const val INIT_BUSY_DELAY_MS = 500L
        private const val FUJI_PROTOCOL_VERSION = 0x8F53E4F2.toInt()
        private val GUID = intArrayOf(0x5D48A5AD, 0x0B7FB287, 0xD0DED5D3.toInt(), 0)

        /**
         * Connects, introduces this phone by [name] (the name the camera was
         * paired with, or it answers busy) and opens session 1.
         *
         * Any failure after TCP connect MUST close the socket immediately:
         * Fujifilm cameras only serve one PTP client at a time, so a leaked
         * socket blocks every subsequent retry until the session window expires.
         */
        fun open(name: String, bind: (Socket) -> Unit, timeoutMs: Int = 7_000): FujiPtp =
            open(HOST, PORT, name, bind, timeoutMs)

        internal fun open(
            host: String,
            port: Int,
            name: String,
            bind: (Socket) -> Unit,
            timeoutMs: Int = 7_000,
            busyRetryDelayMs: Long = INIT_BUSY_DELAY_MS,
        ): FujiPtp {
            val socket = Socket()
            try {
                prepare(socket, bind)
                socket.connect(InetSocketAddress(host, port), minOf(5_000, timeoutMs))
                socket.soTimeout = timeoutMs
                val packet = initPacket(name, socket.localAddress)
                val output = socket.getOutputStream()
                val stream = DataInputStream(socket.getInputStream())
                var busyAttempts = 0
                while (true) {
                    output.write(packet)
                    output.flush()
                    val length = Integer.reverseBytes(stream.readInt())
                    if (length < 8 || length > 64 * 1024) {
                        throw PtpException("Unexpected init packet length $length")
                    }
                    val reply = ByteArray(length - 4).also { stream.readFully(it) }
                    val type = le(reply).int
                    if (type != INIT_FAIL) break
                    val reason = if (reply.size >= 8) le(reply).apply { position(4) }.int else 0
                    // Matches libFTLPTPIP.so MngPTP::Open(): retry Init_Command_Request on the
                    // same TCP socket when the camera answers RC_BUSY (0x2019), avoiding a
                    // disconnect that triggers a ~2 s TCP listener restart on the body.
                    if (reason == RC_BUSY && ++busyAttempts < INIT_BUSY_RETRIES) {
                        if (busyRetryDelayMs > 0) Thread.sleep(busyRetryDelayMs)
                        continue
                    }
                    throw PtpException("The camera refused the connection (0x%X)".format(reason), reason)
                }
                val ptp = FujiPtp(socket)
                // Fuji needs a moment between the init and the session.
                Thread.sleep(50)
                val session = ptp.transact(OC_OPEN_SESSION, 1)
                if (session.code != RC_OK && session.code != RC_SESSION_OPEN) {
                    ptp.close()
                    throw PtpException("OpenSession answered 0x%04X".format(session.code), session.code)
                }
                return ptp
            } catch (error: Throwable) {
                runCatching { socket.close() }
                throw error
            }
        }

        /** A session over [socket], connected and introduced already: for a camera played by a test. */
        internal fun over(socket: Socket): FujiPtp = FujiPtp(socket)

        /**
         * Everything that has to be set before connecting. Bound to the camera's
         * network, the socket goes past a VPN that would otherwise route
         * 192.168.0.1 into its tunnel. A receive buffer set only after the
         * connection leaves the window scale the SYN offered too small for a
         * 1 MiB chunk, and the transfer crawls.
         */
        fun prepare(socket: Socket, bind: (Socket) -> Unit) {
            bind(socket)
            socket.receiveBufferSize = RECEIVE_BUFFER
            socket.keepAlive = true
            socket.tcpNoDelay = true
        }

        /**
         * The small JPEG inside the EXIF segment at the head of a camera JPEG, cut
         * out by its own start and end markers; ExifInterface finds none in a file
         * that stops after its head.
         */
        fun embeddedJpeg(head: ByteArray): ByteArray? {
            if (head.size < 4 || head[0] != 0xFF.toByte() || head[1] != 0xD8.toByte()) return null
            val start = (2 until head.size - 1).firstOrNull { head[it] == 0xFF.toByte() && head[it + 1] == 0xD8.toByte() }
                ?: return null
            val end = (start + 2 until head.size - 1).firstOrNull { head[it] == 0xFF.toByte() && head[it + 1] == 0xD9.toByte() }
                ?: return null
            return head.copyOfRange(start, end + 2)
        }

        /** Every JPEG inside the head of another, from each start marker to the end marker after it. */
        fun embeddedJpegs(head: ByteArray): List<ByteArray> {
            val found = mutableListOf<ByteArray>()
            var at = 2
            while (at < head.size - 2) {
                if (head[at] == 0xFF.toByte() && head[at + 1] == 0xD8.toByte() && head[at + 2] == 0xFF.toByte()) {
                    val end = (at + 2 until head.size - 1).firstOrNull { head[it] == 0xFF.toByte() && head[it + 1] == 0xD9.toByte() }
                        ?: break
                    found += head.copyOfRange(at, end + 2)
                    at = end + 2
                } else {
                    at++
                }
            }
            return found
        }

        /** Where the JPEG a RAF carries is, as its head says: offset and length, or null when the head is not a RAF's or makes no sense. */
        fun rafJpegRange(head: ByteArray): Pair<Long, Int>? {
            if (!isRaf(head) || head.size < RAF_HEADER) return null
            val buffer = ByteBuffer.wrap(head) // big-endian, unlike PTP
            val offset = buffer.getInt(RAF_JPEG_OFFSET).toLong() and 0xFFFFFFFFL
            val length = buffer.getInt(RAF_JPEG_OFFSET + 4).toLong() and 0xFFFFFFFFL
            if (offset < RAF_HEADER || length < 4 || length > RAF_JPEG_MAX) return null
            return offset to length.toInt()
        }

        fun isRaf(head: ByteArray): Boolean =
            head.size >= RAF_MAGIC.size && (RAF_MAGIC.indices).all { head[it] == RAF_MAGIC[it] }

        /**
         * The JPEG inside a RAF's head: where the head says it is, or, when that
         * lies beyond what was read, the first whole JPEG found after the head.
         * A JPEG cut short by the end of what was read is none.
         */
        fun rafEmbeddedJpeg(head: ByteArray): ByteArray? {
            if (!isRaf(head)) return null
            rafJpegRange(head)?.let { (offset, length) ->
                if (offset + length <= head.size && isJpegStart(head, offset.toInt())) {
                    return head.copyOfRange(offset.toInt(), offset.toInt() + length)
                }
            }
            var at = RAF_HEADER
            while (at < head.size - 2) {
                if (isJpegStart(head, at)) {
                    val end = jpegWalk(head, at)
                    if (end > 0) return head.copyOfRange(at, end)
                    // Cut short: what follows is inside it, its EXIF thumbnail, not the preview.
                    if (end == CUT_SHORT) return null
                }
                at++
            }
            return null
        }

        /**
         * Reads only the head of the embedded JPEG inside a RAF (up to [headSize]
         * bytes, usually a single 128 KiB read from offset 0) for fast grid tiles
         * on RAW-only shots, avoiding downloading a multi-megabyte full preview.
         *
         * Returns the JPEG head slice when it contains at least one complete
         * embedded EXIF thumbnail (or the whole embedded JPEG if smaller than
         * [headSize]); returns null when the caller should fall back to [rafJpeg].
         */
        fun rafThumbnailHead(headSize: Int, read: (Long, Int) -> ByteArray): ByteArray? {
            val readSize = maxOf(headSize, RAF_HEADER)
            val head = read(0, readSize)
            if (!isRaf(head)) return null
            val (offset, length) = rafJpegRange(head) ?: return null
            // Fast path: if the embedded JPEG starts inside the initial head read and its EXIF
            // thumbnail is already complete within those bytes, avoid a second PTP read altogether.
            if (offset < head.size && isJpegStart(head, offset.toInt())) {
                val end = minOf(head.size.toLong(), offset + length).toInt()
                val slice = head.copyOfRange(offset.toInt(), end)
                if (embeddedJpegs(slice).isNotEmpty() || embeddedJpeg(slice) != null) return slice
                if (end.toLong() == offset + length) return null
            }
            val want = minOf(length, readSize)
            val start = offset and -ALIGNMENT
            val delta = (offset - start).toInt()
            val piece = read(start, delta + want)
            if (piece.size <= delta || !isJpegStart(piece, delta)) return null
            val jpegHead = piece.copyOfRange(delta, minOf(piece.size, delta + want))
            if (embeddedJpegs(jpegHead).isNotEmpty() || embeddedJpeg(jpegHead) != null) return jpegHead
            return null
        }

        /**
         * The JPEG inside a RAF, read through [read] (offset, size) without
         * reading the raw: the head first, then only the JPEG's own bytes, from a
         * 512 byte boundary as the camera serves fastest. Null for anything not a RAF.
         */
        fun rafJpeg(headSize: Int, read: (Long, Int) -> ByteArray): ByteArray? {
            val head = read(0, maxOf(headSize, RAF_HEADER))
            if (!isRaf(head)) return null
            val (offset, length) = rafJpegRange(head) ?: return rafEmbeddedJpeg(head)
            if (offset + length <= head.size) return rafEmbeddedJpeg(head)
            val start = offset and -ALIGNMENT
            val end = offset + length
            val bytes = ByteArrayOutputStream(length + ALIGNMENT.toInt())
            var at = start
            while (at < end) {
                val piece = read(at, minOf(CHUNK.toLong(), end - at).toInt())
                if (piece.isEmpty()) break
                bytes.write(piece)
                at += piece.size
            }
            val data = bytes.toByteArray()
            val from = (offset - start).toInt()
            if (data.size < from + length || !isJpegStart(data, from)) return null
            return data.copyOfRange(from, from + length)
        }

        private fun isJpegStart(data: ByteArray, at: Int): Boolean =
            at >= 0 && at + 2 < data.size && data[at] == 0xFF.toByte() && data[at + 1] == 0xD8.toByte() && data[at + 2] == 0xFF.toByte()

        /**
         * Just past the end marker of the JPEG starting at [start], walking its
         * segments so the EXIF thumbnail's own end marker is stepped over; null
         * when the data stops first or is no JPEG.
         */
        internal fun jpegEnd(data: ByteArray, start: Int): Int? = jpegWalk(data, start).takeIf { it > 0 }

        /** [jpegEnd], or [CUT_SHORT] or [NOT_JPEG]. */
        private fun jpegWalk(data: ByteArray, start: Int): Int {
            var at = start + 2
            while (at + 3 < data.size) {
                if (data[at] != 0xFF.toByte()) return NOT_JPEG
                val marker = data[at + 1].toInt() and 0xFF
                when {
                    marker == 0xFF -> at++
                    marker == 0xD9 -> return at + 2
                    marker in 0xD0..0xD7 || marker == 0x01 -> at += 2
                    else -> {
                        val length = ((data[at + 2].toInt() and 0xFF) shl 8) or (data[at + 3].toInt() and 0xFF)
                        if (length < 2) return NOT_JPEG
                        at += 2 + length
                        // After the scan header, the coded data up to the next marker that is not a stuffed zero or a restart.
                        if (marker == 0xDA) {
                            while (at + 1 < data.size) {
                                if (data[at] == 0xFF.toByte()) {
                                    val next = data[at + 1].toInt() and 0xFF
                                    if (next != 0 && next !in 0xD0..0xD7) break
                                }
                                at++
                            }
                        }
                    }
                }
            }
            return if (at + 1 < data.size && data[at] == 0xFF.toByte() && data[at + 1] == 0xD9.toByte()) at + 2 else CUT_SHORT
        }

        private const val CUT_SHORT = -1
        private const val NOT_JPEG = -2

        /** Down to a 512 byte boundary: read from anywhere else, the camera serves a file many times slower. */
        fun aligned(offset: Long): Long = offset and -ALIGNMENT

        fun initPacket(name: String, clientAddress: InetAddress? = null): ByteArray {
            val buffer = le(82).putInt(82).putInt(INIT_COMMAND_REQUEST).putInt(FUJI_PROTOCOL_VERSION)
            buffer.putInt(GUID[0]).putInt(GUID[1]).putInt(GUID[2])
            val ip = (clientAddress as? Inet4Address)?.address
            if (ip != null && ip.size == 4) {
                // Matches libFTLPTPIP.so MngTCPIP::GetHostAddress() + MngPTP::Open():
                // sin_addr byte-reversed and stored little-endian at offset 24..27.
                buffer.put(ip[3]).put(ip[2]).put(ip[1]).put(ip[0])
            } else {
                buffer.putInt(GUID[3])
            }
            val chars = name.take(26).toByteArray(Charsets.UTF_16LE)
            buffer.put(chars)
            return buffer.array()
        }

        fun command(type: Int, code: Int, id: Int, params: IntArray): ByteArray {
            val buffer = le(HEADER + params.size * 4)
                .putInt(HEADER + params.size * 4).putShort(type.toShort()).putShort(code.toShort()).putInt(id)
            params.forEach { buffer.putInt(it) }
            return buffer.array()
        }

        fun container(type: Int, code: Int, id: Int, payload: ByteArray): ByteArray =
            le(HEADER + payload.size)
                .putInt(HEADER + payload.size).putShort(type.toShort()).putShort(code.toShort()).putInt(id)
                .put(payload).array()

        fun parseEvents(data: ByteArray): Map<Int, Int> {
            if (data.size < 2) return emptyMap()
            val buffer = le(data)
            val count = buffer.short.toInt() and 0xFFFF
            val events = LinkedHashMap<Int, Int>()
            repeat(count) {
                if (buffer.remaining() < 6) return events
                events[buffer.short.toInt() and 0xFFFF] = buffer.int
            }
            return events
        }

        /** A PTP array: a uint32 count, then that many uint32 values. */
        fun parseHandles(data: ByteArray): List<Int> {
            if (data.size < 4) return emptyList()
            val buffer = le(data)
            val count = buffer.int
            return List(minOf(count, buffer.remaining() / 4)) { buffer.int }
        }

        fun parseObjectInfo(handle: Int, data: ByteArray, slot: Int = 0): ObjectInfo {
            val buffer = le(data)
            buffer.int // storage
            val format = buffer.short.toInt() and 0xFFFF
            buffer.short // protection
            val size = buffer.int.toLong() and 0xFFFFFFFFL
            buffer.short // thumb format
            buffer.int // thumb size
            buffer.int // thumb width
            buffer.int // thumb height
            val width = buffer.int
            val height = buffer.int
            buffer.int // bit depth
            buffer.int // parent
            buffer.short // association type
            buffer.int // association description
            buffer.int // sequence
            val filename = buffer.ptpString()
            val captureDate = buffer.ptpString()
            return ObjectInfo(handle, format, size, width, height, filename, captureDate, slot)
        }

        private fun ByteBuffer.ptpString(): String {
            if (!hasRemaining()) return ""
            val chars = get().toInt() and 0xFF
            if (chars == 0) return ""
            val bytes = ByteArray(minOf(chars * 2, remaining())).also { get(it) }
            return String(bytes, Charsets.UTF_16LE).trimEnd('\u0000')
        }

        private fun le(size: Int): ByteBuffer = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN)

        private fun le(data: ByteArray): ByteBuffer = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
    }
}
