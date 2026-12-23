package com.pickaudio.data.model

/** Positive tickets per distinct song. Missing preferences (including old installs) mean DEFAULT. */
object ShuffleWeight {
    const val DEFAULT = 10
    const val MIN = 1
    const val MAX = 100

    // Match the app's online search identity even after a source is linked to a local library row.
    fun key(track: Track): String =
        if (!track.platform.isNullOrBlank() && !track.platformSongId.isNullOrBlank())
            "online_${track.platform}_${track.platformSongId}"
        else track.id
}
