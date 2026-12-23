package com.pickaudio.playback

import com.pickaudio.data.model.PlaybackMode
import com.pickaudio.data.model.Track
import com.pickaudio.data.model.ShuffleWeight
import java.util.concurrent.atomic.AtomicLong
import kotlin.random.Random

internal fun shouldRestartOnPrevious(progressMs: Long): Boolean = progressMs > 3000L

data class PlaybackQueueEntry(val id: Long, val track: Track)
data class QueueSnapshot(
    val entries: List<PlaybackQueueEntry>,
    val currentEntryId: Long?,
    val shufflePool: List<Long>,
    val shuffleHistory: List<Long>,
    val revision: Long
)

/** Production queue policy. Track identity and queue occurrence identity are separate. */
class PlaybackQueue(private val drawTicket: (Long) -> Long = { Random.nextLong(it) }) {
    private var aliases: Map<String, String>? = null
    private var items = emptyList<PlaybackQueueEntry>()
        set(value) { field = value; aliases = null }

    // A queue may contain both a library row before linking it to a provider and the same
    // row with its new metadata. Treat both occurrences and the search result as one song.
    private fun songKey(track: Track): String {
        val known = aliases ?: buildMap {
            for (entry in items) {
                val key = ShuffleWeight.key(entry.track)
                if (key != entry.track.id) put(entry.track.id, key)
            }
        }.also { aliases = it }
        return known[track.id] ?: ShuffleWeight.key(track)
    }

    private var currentId: Long? = null
    private var weights: Map<String, Int> = emptyMap()
    // Only one future choice is committed. Peeking from a MediaSession must not advance the RNG.
    private var pendingId: Long? = null
    private val history = mutableListOf<Long>()
    var revision = 0L
        private set
    val entries: List<PlaybackQueueEntry> get() = items
    val currentIndex: Int get() = items.indexOfFirst { it.id == currentId }
    val current: PlaybackQueueEntry? get() = items.getOrNull(currentIndex)

    fun replace(tracks: List<Track>, startIndex: Int = 0) {
        items = tracks.map { PlaybackQueueEntry(ids.incrementAndGet(), it) }
        currentId = items.getOrNull(startIndex.coerceAtLeast(0).coerceAtMost((items.size - 1).coerceAtLeast(0)))?.id
        revision++
        history.clear()
        resetShuffle()
    }

    fun restore(snapshot: QueueSnapshot) {
        require(snapshot.entries.map { it.id }.distinct().size == snapshot.entries.size) { "队列条目编号重复" }
        items = snapshot.entries.toList()
        currentId = snapshot.currentEntryId?.takeIf { id -> items.any { it.id == id } }
        revision++
        val valid = items.map { it.id }.toSet()
        // Older versions stored an equal-weight shuffle round. Never replay a stale bag (or
        // a cached ticket from before a weight edit). History remains valid across upgrades.
        pendingId = null
        history.clear()
        history.addAll(snapshot.shuffleHistory.filter { it in valid }.takeLast(MAX_HISTORY))
        ids.updateAndGet { maxOf(it, items.maxOfOrNull { entry -> entry.id } ?: 0) }
    }

    fun snapshot() = QueueSnapshot(items.toList(), currentId, listOfNotNull(pendingId), history.toList(), revision)

    fun select(index: Int): Track? {
        val entry = items.getOrNull(index) ?: return null
        if (currentId != entry.id) pendingId = null
        currentId = entry.id
        return entry.track
    }

    fun insert(track: Track, index: Int = items.size): Int {
        val position = index.coerceIn(0, items.size)
        insertAll(listOf(track), position)
        return position
    }

    fun insertAll(tracks: List<Track>, index: Int = items.size) {
        if (tracks.isEmpty()) return
        val position = index.coerceIn(0, items.size)
        val added = tracks.map { PlaybackQueueEntry(ids.incrementAndGet(), it) }
        items = ArrayList<PlaybackQueueEntry>(items.size + added.size).apply {
            addAll(items.subList(0, position)); addAll(added); addAll(items.subList(position, items.size))
        }
        revision++
        resetShuffle()
    }

    fun reorder(order: List<Long>, expected: List<Long>): Boolean {
        if (items.map { it.id } != expected || order.size != items.size || order.toSet() != expected.toSet()) return false
        if (order == expected) return true
        val byId = items.associateBy { it.id }
        items = order.map { byId.getValue(it) }
        revision++
        return true
    }

    fun replaceCurrent(track: Track) {
        val index = currentIndex
        if (index < 0) select(insert(track))
        else {
            if (ShuffleWeight.key(items[index].track) != ShuffleWeight.key(track)) pendingId = null
            items = items.toMutableList().apply { this[index] = this[index].copy(track = track) }
            revision++
        }
    }
    fun refreshTrack(track: Track) {
        if (items.any { it.track.id == track.id && it.track != track }) {
            pendingId = null
            items = items.map { if (it.track.id == track.id) it.copy(track = track) else it }
            revision++
        }
    }
    fun canonicalize(mapping: Map<String, Track>): Boolean {
        val updated = items.map { entry -> mapping[entry.track.id]?.id?.takeIf { it != entry.track.id }
            ?.let { entry.copy(track = entry.track.copy(id = it)) } ?: entry }
        if (updated == items) return false
        items = updated
        pendingId = null
        revision++
        return true
    }

    fun remove(index: Int) {
        val removed = items.getOrNull(index) ?: return
        items = items.toMutableList().apply { removeAt(index) }
        if (currentId == removed.id) currentId = items.getOrNull(if (index < items.size) index else 0)?.id
        history.removeAll { it == removed.id }
        revision++
        resetShuffle()
    }

    fun move(from: Int, to: Int) {
        if (from !in items.indices || to !in items.indices || from == to) return
        items = items.toMutableList().apply { add(to, removeAt(from)) }
        revision++
        // History and current occurrence remain valid when order changes.
    }

    fun clear() {
        items = emptyList()
        currentId = null
        pendingId = null
        history.clear()
        revision++
    }

    fun setShuffleWeights(values: Map<String, Int>): Boolean {
        if (weights == values) return false
        weights = values.toMap()
        pendingId = null
        return true
    }

    fun resetShuffle(clearHistory: Boolean = false) {
        pendingId = null
        if (clearHistory) history.clear()
    }

    private fun pendingIndex(): Int {
        pendingId?.let { id -> items.indexOfFirst { it.id == id }.takeIf { it >= 0 }?.let { return it } }
        val currentIndex = currentIndex
        val currentKey = songKey(items[currentIndex].track)
        val seen = hashSetOf(currentKey)
        var total = 0L
        val candidates = buildList {
            for ((index, entry) in items.withIndex()) {
                val key = songKey(entry.track)
                if (!seen.add(key)) continue
                total += (weights[key] ?: weights[entry.track.id])?.coerceIn(ShuffleWeight.MIN, ShuffleWeight.MAX) ?: ShuffleWeight.DEFAULT
                add(index to total)
            }
        }
        // With no distinct alternative, the only song may play again.
        val next = if (candidates.isEmpty()) (currentIndex + 1) % items.size
            else if (candidates.size == 1) candidates.first().first
            else {
                val ticket = drawTicket(total)
                require(ticket in 0 until total)
                candidates.first { (_, upper) -> ticket < upper }.first
            }
        pendingId = items[next].id
        return next
    }

    /** A finite Media3 permutation, with the current weighted choice immediately after current. */
    fun shuffleTimelineOrder(): List<Int> {
        val index = currentIndex
        if (index < 0 || items.size < 2) return items.indices.toList()
        val next = pendingIndex()
        val previous = peekPrevious(PlaybackMode.SHUFFLE)?.takeIf { it != index && it != next }
        return buildList {
            addAll(items.indices.filter { it != previous && it != index && it != next })
            previous?.let { add(it) }
            add(index)
            add(next)
        }
    }

    fun peekNext(mode: PlaybackMode): Int? {
        if (items.isEmpty()) return null
        if (currentIndex < 0) return 0
        return if (mode == PlaybackMode.SHUFFLE) pendingIndex() else (currentIndex + 1) % items.size
    }

    private fun previousHistoryIndex(): Int {
        if (history.isEmpty()) return -1
        val key = current?.let { songKey(it.track) }
        val previousIds = items.asSequence().filter { songKey(it.track) != key }.map { it.id }.toHashSet()
        return history.indexOfLast { it in previousIds }
    }

    fun peekPrevious(mode: PlaybackMode): Int? {
        if (items.isEmpty()) return null
        val index = currentIndex
        val fallback = if (index > 0) index - 1 else items.lastIndex
        if (mode != PlaybackMode.SHUFFLE) return fallback
        val historical = previousHistoryIndex()
        if (historical >= 0) return items.indexOfFirst { it.id == history[historical] }
        val key = current?.let { songKey(it.track) }
        return (0 until items.size).asSequence().map { (fallback - it + items.size) % items.size }
            .firstOrNull { songKey(items[it].track) != key } ?: fallback
    }

    fun next(mode: PlaybackMode, naturalEnd: Boolean = false): Int? {
        if (items.isEmpty()) return null
        val index = currentIndex
        val next = when {
            index < 0 -> 0
            naturalEnd && mode == PlaybackMode.SINGLE_LOOP -> index
            naturalEnd && mode == PlaybackMode.SEQUENTIAL && index == items.lastIndex -> return null
            mode == PlaybackMode.SHUFFLE -> pendingIndex()
            else -> (index + 1) % items.size
        }
        if (mode == PlaybackMode.SHUFFLE && currentId != null && next != index) {
            history.add(currentId!!)
            if (history.size > MAX_HISTORY) history.removeAt(0)
        }
        select(next)
        return next
    }

    fun previous(mode: PlaybackMode): Int? {
        if (items.isEmpty()) return null
        val index = peekPrevious(mode) ?: return null
        if (mode == PlaybackMode.SHUFFLE) {
            val historical = previousHistoryIndex()
            if (historical >= 0) history.subList(historical, history.size).clear() else history.clear()
        }
        select(index)
        return index
    }

    companion object {
        private val ids = AtomicLong(System.currentTimeMillis())
        private const val MAX_HISTORY = 1000
    }
}
