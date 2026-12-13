package pl.mwgo.ffsync

/** How a download off the camera goes on, chunk by chunk: kept apart from the session to be tested alone. */
internal object CameraTransfer {

    /**
     * Where a download carries on from what a partial file holds: its last 512
     * byte boundary, or the start when it holds more than the whole file.
     */
    fun resumeOffset(length: Long, size: Long): Long {
        val offset = FujiPtp.aligned(length.coerceAtLeast(0))
        return if (size > 0 && offset > size) 0 else offset
    }

    enum class Next { MORE, END, PROBE }

    /**
     * After a chunk of [chunk] bytes that brought the download to [offset].
     * A film's size in its object info is right, and the camera cuts a film's
     * chunks short now and then. A photo's is not to be trusted: a short chunk
     * that does not end exactly there is followed by one more read.
     */
    fun afterChunk(isVideo: Boolean, chunk: Int, offset: Long, size: Long): Next = when {
        chunk == 0 -> Next.END
        isVideo -> if (size > 0 && offset >= size) Next.END else Next.MORE
        chunk >= FujiPtp.CHUNK -> Next.MORE
        size > 0 && offset == size -> Next.END
        else -> Next.PROBE
    }
}
