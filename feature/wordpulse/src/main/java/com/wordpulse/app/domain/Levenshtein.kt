package com.wordpulse.app.domain

import kotlin.math.min

object Levenshtein {
    fun distance(left: String, right: String): Int =
        checkNotNull(distanceAtMost(left, right, maxOf(left.length, right.length)))

    /** Exact distance within the limit. Cells outside the permitted diagonal band cannot qualify. */
    internal fun distanceAtMost(left: String, right: String, limit: Int, checkpoint: (() -> Unit)? = null): Int? {
        val rows = if (left.length >= right.length) left else right
        val columns = if (left.length >= right.length) right else left
        if (rows.length - columns.length > limit) return null
        if (left == right) return 0
        if (columns.isEmpty()) return rows.length

        val bound = min(limit, rows.length)
        val outside = bound + 1
        var previous = IntArray(columns.length + 1) { if (it <= bound) it else outside }
        var current = IntArray(columns.length + 1)

        for (i in 1..rows.length) {
            checkpoint?.invoke()
            val first = maxOf(1, i - bound)
            val last = if (columns.length - i <= bound) columns.length else i + bound
            current[first - 1] = if (i <= bound) i else outside
            val rowCharacter = rows[i - 1]
            for (j in first..last) {
                val substitutionCost = if (rowCharacter == columns[j - 1]) 0 else 1
                current[j] = min(
                    min(
                        current[j - 1] + 1,
                        previous[j] + 1,
                    ),
                    previous[j - 1] + substitutionCost,
                )
            }
            if (last < columns.length) current[last + 1] = outside
            val swap = previous
            previous = current
            current = swap
        }

        return previous[columns.length].takeIf { it <= bound }
    }

    fun similarity(left: String, right: String): Double = similarity(left, right, distance(left, right))

    internal fun similarity(left: String, right: String, distance: Int): Double {
        val maxLength = maxOf(left.length, right.length)
        if (maxLength == 0) return 1.0
        return 1.0 - (distance.toDouble() / maxLength.toDouble())
    }
}
