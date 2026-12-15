package pl.mwgo.ffsync

/**
 * Composable gallery filter state combining media kind ([PhotoFilter]),
 * dual SD card slot ([slot]: 1 or 2, null for all), and Fujifilm film
 * simulation ([film]: exact simulation name from [FujifilmExif], null for all).
 *
 * Pure Kotlin so every combination and sanitization edge case is unit-tested
 * without Android framework dependencies.
 */
object GalleryFilter {

    data class State(
        val kind: PhotoFilter = PhotoFilter.ALL,
        val slot: Int? = null,
        val film: String? = null,
    ) {
        val isActive: Boolean
            get() = kind != PhotoFilter.ALL || slot != null || film != null
    }

    data class FilmOption(
        val name: String,
        val count: Int,
    )

    /**
     * Distinct card slots worth offering as filter pills.
     * Only offered when photos span 2 or more distinct positive slots (e.g. Slot 1 + Slot 2);
     * single-slot bodies or all-local lists return an empty list to avoid clutter.
     */
    fun offeredSlots(photos: List<CameraPhotos.Photo>): List<Int> {
        val slots = photos.asSequence()
            .map { it.slot }
            .filter { it > 0 }
            .distinct()
            .sorted()
            .toList()
        return if (slots.size >= 2) slots else emptyList()
    }

    /**
     * Film simulations detected among [photos] via [filmByKey], sorted by photo count
     * descending and then alphabetically so the most-used recipes appear first.
     */
    fun offeredFilms(
        photos: List<CameraPhotos.Photo>,
        filmByKey: Map<String, String>,
    ): List<FilmOption> {
        if (photos.isEmpty() || filmByKey.isEmpty()) return emptyList()
        val counts = LinkedHashMap<String, Int>()
        for (photo in photos) {
            val film = filmByKey[photo.key]?.trim().orEmpty()
            if (film.isNotEmpty()) {
                counts[film] = (counts[film] ?: 0) + 1
            }
        }
        return counts.entries
            .sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })
            .map { FilmOption(it.key, it.value) }
    }

    /**
     * Drops any active sub-filter that is no longer available in [photos] so the
     * user is never stranded on a stale filter after deleting/switching cameras.
     */
    fun sanitize(
        state: State,
        photos: List<CameraPhotos.Photo>,
        filmByKey: Map<String, String>,
    ): State {
        val kinds = PhotoFilter.offered(photos)
        val slots = offeredSlots(photos)
        val films = offeredFilms(photos, filmByKey).map { it.name }.toSet()
        return State(
            kind = if (state.kind in kinds) state.kind else PhotoFilter.ALL,
            slot = state.slot?.takeIf { it in slots },
            film = state.film?.takeIf { it in films },
        )
    }

    fun matches(
        state: State,
        photo: CameraPhotos.Photo,
        filmByKey: Map<String, String>,
    ): Boolean {
        if (!state.kind.matches(photo)) return false
        if (state.slot != null && photo.slot != state.slot) return false
        if (state.film != null && filmByKey[photo.key] != state.film) return false
        return true
    }

    fun apply(
        state: State,
        photos: List<CameraPhotos.Photo>,
        filmByKey: Map<String, String>,
    ): List<CameraPhotos.Photo> {
        if (!state.isActive) return photos
        return photos.filter { matches(state, it, filmByKey) }
    }

    /**
     * Compact pill label for long Fujifilm simulation names (e.g. "Provia / Standard" -> "Provia"),
     * keeping distinctive names like "Classic Chrome", "Classic Negative", "Reala Ace", "ACROS" intact.
     */
    fun shortFilmName(name: String): String {
        val slash = name.indexOf(" / ")
        return if (slash > 0) name.substring(0, slash).trim() else name.trim()
    }
}
