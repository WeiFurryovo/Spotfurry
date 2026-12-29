package com.weifurry.spotfurry.playback

import com.weifurry.spotfurry.data.spotify.LibraryBinding
import com.weifurry.spotfurry.data.spotify.SEARCH_LIMIT
import com.weifurry.spotfurry.data.spotify.SpotifyLibraryAlbum
import com.weifurry.spotfurry.data.spotify.SpotifyLibraryPage
import com.weifurry.spotfurry.data.spotify.SpotifyLibraryPlaylist
import com.weifurry.spotfurry.data.spotify.SpotifyLibraryQuery
import com.weifurry.spotfurry.data.spotify.SpotifyLibrarySong
import com.weifurry.spotfurry.data.spotify.SpotifyLibrarySource
import com.weifurry.spotfurry.data.spotify.TrackSearchPage
import com.weifurry.spotfurry.presentation.model.RepeatMode
import kotlin.random.Random
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** In-memory catalog coordinates only. Never serialize searches, names, or playlist identifiers. */
internal sealed class QueueFeed(
    val key: String, val label: String, val size: Int, val binding: LibraryBinding? = null
) {
    class Library(val source: SpotifyLibrarySource, binding: LibraryBinding? = null) : QueueFeed(
        source.webUrl, when (source) {
            is SpotifyLibraryAlbum -> source.name
            is SpotifyLibraryPlaylist -> source.name
            SpotifyLibrarySource.LikedSongs -> "已点赞的歌曲"
            else -> error("A library index is not a song list")
        }, SpotifyLibraryQuery(source).pageSize, binding
    )

    class Search(val term: String, val liked: Boolean, binding: LibraryBinding? = null) : QueueFeed(
        "search:$liked:$term", if (liked) "搜索 · 已点赞" else "搜索 · Spotify", SEARCH_LIMIT, binding
    )

    class Single : QueueFeed("single", "这只手表", 1)
}

internal data class WatchQueueItem(val slot: Int, val song: SpotifyLibrarySong)

internal class WatchQueuePage private constructor(
    val feed: QueueFeed,
    val offset: Int,
    private val songs: List<SpotifyLibrarySong?>,
    val total: Int?,
    val more: Boolean
) {
    val sourceKey get() = feed.key
    val end get() = offset + songs.size
    init {
        require(offset in 0..Int.MAX_VALUE - feed.size && offset % feed.size == 0)
        require(songs.size <= feed.size)
    }

    fun matches(source: String, slot: Int, index: Int) =
        source == sourceKey && index in songs.indices && slot == offset + index

    fun item(slot: Int): WatchQueueItem? = songs.getOrNull(slot - offset)?.takeIf { it.playable }
        ?.let { WatchQueueItem(slot, it) }

    fun select(index: Int): WatchQueueSeed? = if (index !in songs.indices) null else
        item(offset + index)?.let { WatchQueueSeed(this, it, false) }

    companion object {
        fun library(query: SpotifyLibraryQuery, page: SpotifyLibraryPage): WatchQueuePage {
            require(query.binding == null || query.binding == page.binding)
            return WatchQueuePage(
                QueueFeed.Library(query.source, page.binding), query.offset,
                page.entries.map { it as? SpotifyLibrarySong }, page.total, page.next != null
            )
        }

        fun search(term: String, liked: Boolean, offset: Int, page: TrackSearchPage) = WatchQueuePage(
            QueueFeed.Search(term, liked, page.binding), offset, page.songs.toList(), null, page.nextOffset != null
        )

        fun single(song: SpotifyLibrarySong) = WatchQueuePage(QueueFeed.Single(), 0, listOf(song), 1, false)
    }
}

internal class WatchQueueSeed(val page: WatchQueuePage, val item: WatchQueueItem, val shuffle: Boolean) {
    val song get() = item.song
    init { require(item == page.item(item.slot)) }
}

internal typealias QueuePageLoader = suspend (QueueFeed, Int, () -> Boolean) -> WatchQueuePage

/** Checked before and after I/O, including when a transport completes after cancellation. */
internal class QueuePages(first: WatchQueuePage, private val load: QueuePageLoader) {
    val feed = first.feed
    private val pages = LinkedHashMap<Int, WatchQueuePage>(4, .75f, true).apply { put(first.offset, first) }

    fun cached(offset: Int) = pages[offset]

    suspend fun get(offset: Int, valid: () -> Boolean): WatchQueuePage {
        currentCoroutineContext().ensureActive()
        check(valid())
        cached(offset)?.let { return it }
        val page = load(feed, offset, valid)
        currentCoroutineContext().ensureActive()
        check(valid() && page.sourceKey == feed.key && page.offset == offset)
        // The same playlist URL or search term can span accounts. Null is not a wildcard.
        check(page.feed.binding == feed.binding)
        pages[offset] = page
        if (pages.size > 4) pages.remove(pages.keys.first())
        return page
    }
}

/** Resolve before showing the device chooser: even a tap on page 7 starts at the collection head.
 * A random tap samples the whole known range, not just the ten visible rows. */
internal suspend fun collectionSeed(
    visible: WatchQueuePage,
    shuffle: Boolean,
    load: QueuePageLoader,
    valid: () -> Boolean,
    random: Random = Random.Default
): WatchQueueSeed? {
    val pages = QueuePages(visible, load)
    val size = visible.feed.size
    val count = visible.total?.takeIf { it > 0 && it <= Int.MAX_VALUE - size }
    val first = if (shuffle && count != null && count <= 100_000) random.nextInt(count) else 0
    var offset = first / size * size
    var wrapped = false
    while (valid()) {
        val page = pages.get(offset, valid)
        val slots = (offset until page.end).filter { if (wrapped) it < first else it >= first }
        val candidates = slots.mapNotNull(page::item)
        val pick = if (shuffle && (count == null || count > 100_000)) candidates.randomOrNull(random)
            else candidates.firstOrNull()
        if (pick != null) return WatchQueueSeed(page, pick, shuffle)
        if (wrapped && offset + size >= first) break
        if (page.more && offset <= Int.MAX_VALUE - 2 * size) offset += size
        else if (first > 0 && !wrapped) { wrapped = true; offset = 0 }
        else break
    }
    return null
}

/** A position in the play order, not an index in a filtered list. Known-size collections use a
 * shuffled array of slot numbers only (no eager metadata reads). With unknown totals, shuffle
 * each page deterministically and follow its next signal. Both orders are reversible. */
internal class WatchQueueOrder private constructor(
    val seed: WatchQueueSeed,
    private val permutation: IntArray?,
    private val salt: Int,
    private val anchor: Int,
    private val rank: Int
) {
    val item get() = seed.item
    val page get() = seed.page
    val shuffle get() = seed.shuffle
    private val size get() = page.feed.size

    companion object {
        fun start(seed: WatchQueueSeed, random: Random = Random.Default): WatchQueueOrder {
            val slot = seed.item.slot
            val count = seed.page.total
            val order = if (seed.shuffle && count != null && count in (slot + 1)..100_000) {
                IntArray(count) { it }.apply {
                    shuffle(random)
                    val at = indexOf(slot)
                    this[at] = this[0]
                    this[0] = slot
                }
            } else null
            val rank = when {
                !seed.shuffle -> slot
                order != null -> 0
                else -> seed.page.offset
            }
            return WatchQueueOrder(seed, order, random.nextInt(), slot, rank)
        }
    }

    fun toggleShuffle() = start(WatchQueueSeed(page, item, !shuffle))

    private fun slotAt(index: Int): Int {
        if (!shuffle) return index
        if (permutation != null) return permutation[index]
        val offset = index / size * size
        val slots = IntArray(size) { offset + it }.apply { shuffle(Random(salt xor offset)) }
        val at = slots.indexOf(anchor)
        if (at >= 0) { slots[at] = slots[0]; slots[0] = anchor }
        return slots[index - offset]
    }

    private fun bound(p: WatchQueuePage): Int? = permutation?.size ?: when {
        p.more -> null
        shuffle -> p.offset + size
        else -> p.end
    }

    /** When looping, try at most one complete traversal (including a one-track queue).
     * Returning null from [read] stops a preview at the network budget; a real skip reads on. */
    suspend fun step(
        forward: Boolean,
        repeat: RepeatMode,
        natural: Boolean = false,
        read: suspend (Int) -> WatchQueuePage?
    ): WatchQueueOrder? {
        if (natural && repeat == RepeatMode.Track) return this
        var index = rank
        var cursor = page
        var wrapped = false
        while (true) {
            index += if (forward) 1 else -1
            val limit = bound(cursor)
            if (forward && limit != null && index >= limit || index < 0) {
                if (repeat != RepeatMode.Queue || wrapped) return null
                wrapped = true
                if (!forward && limit == null && page.total == null) {
                    // Searches don't give a reliable total. Resolve their tail on an explicit
                    // reverse wrap only; previews supply a cache-only reader for Previous.
                    while (cursor.more) {
                        if (cursor.offset > Int.MAX_VALUE - 2 * size) return null
                        cursor = read(cursor.offset + size) ?: return null
                    }
                    index = (bound(cursor) ?: return null) - 1
                } else index = if (forward) 0 else (limit ?: page.total ?: return null) - 1
                if (index < 0) return null
            }
            if (wrapped && (if (forward) index >= rank else index <= rank)) return this
            if (index > Int.MAX_VALUE - size) return null
            val slot = slotAt(index)
            val offset = slot / size * size
            if (cursor.offset != offset) cursor = if (page.offset == offset) page else read(offset) ?: return null
            val next = cursor.item(slot) ?: continue
            return WatchQueueOrder(WatchQueueSeed(cursor, next, shuffle), permutation, salt, anchor, index)
        }
    }
}
