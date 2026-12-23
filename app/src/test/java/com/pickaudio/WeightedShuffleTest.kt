package com.pickaudio

import com.pickaudio.data.model.PlaybackMode.SHUFFLE
import com.pickaudio.data.model.ShuffleWeight
import com.pickaudio.data.model.Track
import com.pickaudio.playback.PlaybackQueue
import org.junit.Assert.*
import org.junit.Test
import kotlin.random.Random

class WeightedShuffleTest {
    private fun song(id: String) = Track(id, id, "", "", 10000)

    @Test fun everyTicketMapsToTheCorrectDistinctSong() {
        val tracks = listOf(song("A"), song("B"), song("C"), song("B"), song("A"))
        val played = (0L until 101).map { ticket ->
            val q = PlaybackQueue { total -> assertEquals(101L, total); ticket }
            q.replace(tracks)
            q.setShuffleWeights(mapOf("A" to 77, "B" to 100, "C" to 1))
            q.next(SHUFFLE)
            q.current!!.track.id
        }
        assertEquals(mapOf("B" to 100, "C" to 1), played.groupingBy { it }.eachCount())
        assertEquals("C", played.last())
    }

    @Test fun oldLibraryHasEqualWeightsWithoutAnyMigration() {
        assertEquals(10, ShuffleWeight.DEFAULT)
        val selections = (0L until 20).map { ticket ->
            val q = PlaybackQueue { bound -> assertEquals(20L, bound); ticket }
            q.replace(listOf(song("A"), song("B"), song("C")))
            q.next(SHUFFLE, naturalEnd = true)
        }
        assertEquals(mapOf(1 to 10, 2 to 10), selections.groupingBy { it }.eachCount())
    }

    @Test fun editInvalidatesPendingDrawWithoutSkippingOrRestarting() {
        var draws = 0
        val q = PlaybackQueue { draws++; 15L }
        q.replace(listOf(song("A"), song("B"), song("C")))
        assertEquals(2, q.peekNext(SHUFFLE))
        repeat(3) { q.shuffleTimelineOrder(); q.peekNext(SHUFFLE) }
        assertEquals(1, draws)
        assertTrue(q.setShuffleWeights(mapOf("B" to 100)))
        assertFalse(q.setShuffleWeights(mapOf("B" to 100)))
        assertEquals(0, q.currentIndex)
        assertEquals(1, q.peekNext(SHUFFLE))
        assertEquals(1, q.next(SHUFFLE, naturalEnd = true))
        assertEquals(2, draws)
    }

    @Test fun onlineAliasesSharePreferenceAndNeverPlayBackToBack() {
        val a = song("online_wy_123")
        val linked = song("library-row").copy(platform = "wy", platformSongId = "123")
        assertEquals(ShuffleWeight.key(a), ShuffleWeight.key(linked))
        val q = PlaybackQueue { error("Only one distinct choice") }
        q.replace(listOf(a, linked, song("B"), song("B")))
        q.setShuffleWeights(mapOf(ShuffleWeight.key(a) to 100, "B" to 1))
        repeat(100) { step ->
            val before = ShuffleWeight.key(q.current!!.track)
            q.next(SHUFFLE, naturalEnd = step % 2 == 0)
            assertNotEquals(before, ShuffleWeight.key(q.current!!.track))
        }
    }

    @Test fun libraryIdentityIsPreservedAcrossMissingOrEnrichedMetadata() {
        val bare = song("local-row")
        val linked = bare.copy(platform = "wy", platformSongId = "123")
        val online = song("online_wy_123")
        val q = PlaybackQueue { error("Aliased entries should never multiply the tickets") }
        q.replace(listOf(bare, linked, online, song("different")))
        repeat(6) {
            q.next(SHUFFLE)
            assertEquals(it % 2 == 0, q.current!!.track.id == "different")
        }
    }

    @Test fun restoreDropsLegacyBagAndKeepsCurrentAndPlayHistory() {
        val q = PlaybackQueue { 0L }
        q.replace(listOf(song("A"), song("B"), song("C"), song("B")))
        q.next(SHUFFLE)
        val snapshot = q.snapshot().copy(shufflePool = q.entries.map { it.id })
        val restored = PlaybackQueue { 10L }
        restored.setShuffleWeights(mapOf("C" to 100))
        restored.restore(snapshot)
        assertEquals("B", restored.current!!.track.id)
        assertEquals(2, restored.peekNext(SHUFFLE))
        restored.previous(SHUFFLE)
        assertEquals("A", restored.current!!.track.id)
    }

    @Test fun repeatedRandomNextAndPreviousAlwaysChooseDifferentSongsWhenPossible() {
        val random = Random(37008)
        val q = PlaybackQueue { random.nextLong(it) }
        q.replace(listOf(song("A"), song("B"), song("A"), song("C"), song("D")))
        q.setShuffleWeights(mapOf("C" to 100, "A" to 1))
        repeat(3000) { i ->
            val last = q.current!!.track.id
            if (i % 11 == 0) q.previous(SHUFFLE) else q.next(SHUFFLE, i % 2 == 0)
            assertNotEquals(last, q.current!!.track.id)
        }
    }

    @Test fun singletonAndDuplicateOnlyLibrariesRemainPlayable() {
        val q = PlaybackQueue { error("No lottery necessary") }
        assertNull(q.next(SHUFFLE))
        for (songs in listOf(listOf(song("A")), listOf(song("A"), song("A")))) {
            q.replace(songs)
            repeat(10) {
                assertNotNull(q.next(SHUFFLE, naturalEnd = true))
                assertEquals("A", q.current!!.track.id)
                assertEquals(q.entries.indices.toList(), q.shuffleTimelineOrder().sorted())
            }
        }
    }
}
