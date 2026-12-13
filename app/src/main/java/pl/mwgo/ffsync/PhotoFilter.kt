package pl.mwgo.ffsync

/** Which of the pictures the gallery shows: all, those still only on the camera, or only the JPEGs, the raws or the films. */
enum class PhotoFilter(val label: Int) {
    ALL(R.string.photos_filter_all),
    UNIMPORTED(R.string.photos_filter_unimported),
    JPEG(R.string.photos_filter_jpeg),
    RAW(R.string.photos_filter_raw),
    VIDEO(R.string.photos_filter_video);

    fun matches(photo: CameraPhotos.Photo): Boolean = when (this) {
        ALL -> true
        UNIMPORTED -> photo.uri == null
        JPEG -> !photo.isRaw && !photo.isVideo
        RAW -> photo.isRaw
        VIDEO -> photo.isVideo
    }

    companion object {
        /**
         * The filters worth offering for [photos], after All: those still only on
         * the camera when some are already on the phone, and the kinds among them
         * when there are two or more. None when no filter would change what shows.
         */
        fun offered(photos: List<CameraPhotos.Photo>): List<PhotoFilter> {
            val hasUnimported = photos.any { it.uri == null } && photos.any { it.uri != null }
            val kinds = listOf(JPEG, RAW, VIDEO).filter { kind -> photos.any(kind::matches) }
            val options = buildList {
                if (hasUnimported) add(UNIMPORTED)
                if (kinds.size >= 2) addAll(kinds)
            }
            return if (options.isEmpty()) emptyList() else listOf(ALL) + options
        }
    }
}
