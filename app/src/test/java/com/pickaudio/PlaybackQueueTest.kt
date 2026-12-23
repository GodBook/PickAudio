package com.pickaudio

import com.pickaudio.data.model.*
import com.pickaudio.playback.PlaybackQueue
import org.junit.Assert.*
import org.junit.Test

class PlaybackQueueTest {
    private fun track(id: String) = Track(id, id, "", "", 120000)
    @Test fun batchInsertDoesNotDrawUntilNeededAndKeepsOccurrenceIdentity() {
        var shuffles = 0
        val queue = PlaybackQueue { shuffles++; 0L }
        queue.replace(listOf(track("A"), track("B")))
        queue.select(1)
        val current = queue.current!!.id
        val revision = queue.revision
        shuffles = 0
        queue.insertAll(List(1000) { track("A") })
        assertEquals(0, shuffles)
        assertEquals(revision + 1, queue.revision)
        assertEquals(current, queue.current!!.id)
        assertEquals(1002, queue.entries.map { it.id }.distinct().size)
        assertEquals(queue.entries.indices.toList(), queue.shuffleTimelineOrder().sorted())
        val snapshot = queue.snapshot()
        queue.insertAll(emptyList())
        assertEquals(snapshot, queue.snapshot())
    }
    @Test fun reorderedQueueRejectsConcurrentChangesAndRetainsCurrentIdentity() {
        val queue = PlaybackQueue { 0L }
        queue.replace(List(10000) { track("T${it % 100}") }, 4000)
        val before = queue.entries.map { it.id }
        val current = queue.current!!.id
        assertTrue(queue.reorder(before.reversed(), before))
        assertEquals(current, queue.current!!.id)
        assertEquals(5999, queue.currentIndex)
        assertFalse(queue.reorder(before, before))
        assertEquals(before.reversed(), queue.entries.map { it.id })
        assertEquals(queue.entries.indices.toList(), queue.shuffleTimelineOrder().sorted())
    }
    @Test fun duplicateOccurrenceSelectionAndRestoreAreExact() {
        val queue = PlaybackQueue()
        queue.replace(listOf(track("A"), track("B"), track("A")))
        queue.select(2)
        val snapshot = queue.snapshot()
        assertEquals(3, snapshot.entries.map { it.id }.distinct().size)
        val restored = PlaybackQueue()
        restored.restore(snapshot)
        assertEquals(2, restored.currentIndex)
        assertEquals(snapshot.currentEntryId, restored.current!!.id)
    }

    @Test fun naturalCompletionAndManualNextUseProductionModePolicy() {
        val queue = PlaybackQueue()
        queue.replace(listOf(track("A"), track("B")), 1)
        assertNull(queue.next(PlaybackMode.SEQUENTIAL, naturalEnd = true))
        assertEquals(1, queue.currentIndex)
        assertEquals(0, queue.next(PlaybackMode.SEQUENTIAL))
        assertEquals(0, queue.next(PlaybackMode.SINGLE_LOOP, naturalEnd = true))
        assertEquals(1, queue.next(PlaybackMode.SINGLE_LOOP))
        assertEquals(0, queue.next(PlaybackMode.LIST_LOOP, naturalEnd = true))
    }

    @Test fun moveAndRemoveKeepCurrentOccurrenceAndHistoryValid() {
        val queue = PlaybackQueue()
        queue.replace(listOf(track("A"), track("B"), track("A")), 2)
        val selected = queue.current!!.id
        queue.move(2, 0)
        assertEquals(selected, queue.current!!.id)
        assertEquals(0, queue.currentIndex)
        queue.remove(2)
        assertEquals(selected, queue.current!!.id)
        queue.remove(0)
        assertEquals("A", queue.current!!.track.id)
        queue.remove(0)
        assertEquals(-1, queue.currentIndex)
        assertNull(queue.current)
    }

    @Test fun shuffleAvoidsImmediateRepeatsAndRestoresHistory() {
        val queue = PlaybackQueue { 0L }
        queue.replace(List(5) { track("T$it") })
        val visited = mutableListOf(queue.current!!.id)
        repeat(4) {
            queue.next(PlaybackMode.SHUFFLE)
            visited.add(queue.current!!.id)
        }
        assertTrue(visited.zipWithNext().all { (a, b) -> a != b })
        val restored = PlaybackQueue { 0L }
        restored.restore(queue.snapshot())
        restored.previous(PlaybackMode.SHUFFLE)
        assertEquals(visited[3], restored.current!!.id)
        restored.previous(PlaybackMode.SHUFFLE)
        assertEquals(visited[2], restored.current!!.id)
    }

    @Test fun restoredIdsCannotCollideWithAppendedEntries() {
        val queue = PlaybackQueue()
        queue.replace(listOf(track("A")))
        val original = queue.snapshot()
        val futureId = Long.MAX_VALUE / 2
        queue.restore(original.copy(entries = listOf(original.entries[0].copy(id = futureId)), currentEntryId = futureId))
        queue.insert(track("B"))
        assertTrue(queue.entries[1].id > futureId)
    }

    @Test fun shuffleTimelineIsACompletePermutationAcrossRoundsAndDuplicateTracks() {
        val queue = PlaybackQueue { 0L }
        queue.replace(listOf(track("A"), track("B"), track("A"), track("C")), 3)
        repeat(30) {
            val order = queue.shuffleTimelineOrder()
            assertEquals(listOf(0, 1, 2, 3), order.sorted())
            val position = order.indexOf(queue.currentIndex)
            assertEquals(queue.peekNext(PlaybackMode.SHUFFLE), order[(position + 1) % order.size])
            val snapshot = queue.snapshot()
            assertEquals(order, queue.shuffleTimelineOrder())
            assertEquals(snapshot, queue.snapshot())
            queue.next(PlaybackMode.SHUFFLE, naturalEnd = true)
        }
    }

    @Test fun manualSelectionRedrawsFromTheNewCurrentSong() {
        val queue = PlaybackQueue { 0L }
        queue.replace(listOf(track("A"), track("B"), track("C")))
        assertEquals(1, queue.peekNext(PlaybackMode.SHUFFLE))
        queue.select(1)
        assertEquals(0, queue.peekNext(PlaybackMode.SHUFFLE))
        assertEquals(listOf(0, 1, 2), queue.shuffleTimelineOrder().sorted())
    }

    @Test fun shuffleTimelineSurvivesHistoryEditsAndRestore() {
        val queue = PlaybackQueue { 0L }
        queue.replace(List(5) { track("T$it") })
        repeat(3) { queue.next(PlaybackMode.SHUFFLE) }
        queue.previous(PlaybackMode.SHUFFLE)
        var order = queue.shuffleTimelineOrder()
        // A fresh weighted draw may also be the song just played; a finite Media3
        // permutation represents it on the next side, while Previous follows real history.
        if (queue.peekPrevious(PlaybackMode.SHUFFLE) != queue.peekNext(PlaybackMode.SHUFFLE)) {
            assertEquals(queue.peekPrevious(PlaybackMode.SHUFFLE), order[order.indexOf(queue.currentIndex) - 1])
        }
        queue.move(4, 0)
        queue.remove(1)
        val restored = PlaybackQueue { 0L }
        restored.restore(queue.snapshot())
        order = restored.shuffleTimelineOrder()
        assertEquals(restored.entries.indices.toList(), order.sorted())
        assertEquals(restored.peekNext(PlaybackMode.SHUFFLE), order[(order.indexOf(restored.currentIndex) + 1) % order.size])
    }

    @Test fun emptyAndSingleSongShuffleTimelinesRemainValid() {
        val queue = PlaybackQueue { 0L }
        assertTrue(queue.shuffleTimelineOrder().isEmpty())
        queue.replace(listOf(track("A")))
        assertEquals(listOf(0), queue.shuffleTimelineOrder())
        val restored = PlaybackQueue { 0L }
        restored.restore(queue.snapshot().copy(shufflePool = emptyList(), shuffleHistory = listOf(queue.current!!.id)))
        assertEquals(listOf(0), restored.shuffleTimelineOrder())
    }
}
