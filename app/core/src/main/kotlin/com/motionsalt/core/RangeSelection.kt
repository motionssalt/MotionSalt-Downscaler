package com.motionsalt.core

/**
 * Pure logic behind long-press, drag and range selection (kept out of the UI so it can be unit tested).
 *
 * Rules:
 * - Long-pressing a row with no anchor starts a drag from that row. The drag adds the rows it covers if the
 *   pressed row was unselected, and removes them if it was selected.
 * - Long-pressing another row while an anchor exists selects (or deselects, if the anchor row is unselected)
 *   everything between the anchor and that row, in either direction.
 * - Moving the finger back shrinks the range, because the result is recomputed from the untouched base set.
 * - The end of a gesture becomes the new anchor.
 */
class RangeSelection(
    private val ids: List<String>,
    private val base: Set<String>,
    anchor: Int?,
    pressed: Int,
) {
    private val from: Int
    private val adding: Boolean
    var current: Int = pressed
        private set

    init {
        require(pressed in ids.indices) { "pressed row out of range" }
        if (anchor != null && anchor != pressed && anchor in ids.indices) {
            from = anchor
            adding = ids[anchor] in base
        } else {
            from = pressed
            adding = ids[pressed] !in base
        }
    }

    /** The selection if the gesture currently ends at [index]. Out-of-range indices are clamped. */
    fun moveTo(index: Int): Set<String> {
        current = index.coerceIn(0, ids.lastIndex)
        return result()
    }

    fun result(): Set<String> {
        val lo = minOf(from, current)
        val hi = maxOf(from, current)
        val covered = ids.subList(lo, hi + 1)
        return if (adding) base + covered else base - covered.toSet()
    }
}
