package pl.mwgo.ffsync

/** Which of the pictures the gallery shows: all, or only the JPEGs, the raws or the films. */
enum class PhotoFilter(val label: Int) {
    ALL(R.string.photos_filter_all),
    JPEG(R.string.photos_filter_jpeg),
    RAW(R.string.photos_filter_raw),
    VIDEO(R.string.photos_filter_video);

    fun matches(photo: CameraPhotos.Photo): Boolean = when (this) {
        ALL -> true
        JPEG -> !photo.isRaw && !photo.isVideo
        RAW -> photo.isRaw
        VIDEO -> photo.isVideo
    }

    companion object {
        /**
         * The filters worth offering for [photos]: the kinds among them after
         * All, or none when they are all of one kind and a filter would change nothing.
         */
        fun offered(photos: List<CameraPhotos.Photo>): List<PhotoFilter> {
            val kinds = listOf(JPEG, RAW, VIDEO).filter { kind -> photos.any(kind::matches) }
            return if (kinds.size < 2) emptyList() else listOf(ALL) + kinds
        }
    }
}
