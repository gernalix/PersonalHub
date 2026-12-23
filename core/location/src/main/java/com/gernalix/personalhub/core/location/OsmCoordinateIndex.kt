package com.gernalix.personalhub.core.location

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import kotlin.math.roundToInt

private fun mapTemporary(directory: File, length: Long): java.nio.ByteBuffer {
    val scratch = File.createTempFile("public-osm-", ".tmp", directory)
    return try {
        RandomAccessFile(scratch, "rw").use { file ->
            file.channel.map(FileChannel.MapMode.READ_WRITE, 0L, length).order(ByteOrder.nativeOrder())
        }
    } finally {
        // Linux retains the mapping after unlink and reclaims it even if the process dies.
        check(scratch.delete())
    }
}

/**
 * Temporary OSM ID → E7 point lookup. BBBike orders each type by ID. Keep the several
 * million node positions off the managed heap, with no permanent copy of the source map.
 */
internal class OsmCoordinateIndex(directory: File, private val capacity: Int) {
    private val bytes = mapTemporary(directory, capacity * 16L)
    var size = 0
        private set
    private var previousId = 0L

    fun put(id: Long, point: Long) {
        require(id > previousId && size < capacity)
        bytes.putLong(size * 16, id)
        bytes.putLong(size * 16 + 8, point)
        previousId = id
        size++
    }

    operator fun get(id: Long): Long {
        var low = 0
        var high = size - 1
        while (low <= high) {
            val mid = (low + high) ushr 1
            val current = bytes.getLong(mid * 16)
            when {
                id < current -> high = mid - 1
                id > current -> low = mid + 1
                else -> return bytes.getLong(mid * 16 + 8)
            }
        }
        return 0L // A boundary way can extend beyond the extract.
    }

    companion object {
        private const val E7 = 10_000_000.0
        fun point(lat: Double, lon: Double): Long {
            require(lat in -90.0..90.0 && lon in -180.0..180.0)
            return ((lat * E7).roundToInt().toLong() shl 32) or ((lon * E7).roundToInt().toLong() and 0xffff_ffffL)
        }
        fun latitude(point: Long) = (point shr 32) / E7
        fun longitude(point: Long) = point.toInt() / E7
    }
}

/** Keep references, not just the first vertex of a polygon. Relations can span multiple ways. */
internal class OsmWayReferences(directory: File, capacity: Int) {
    private val refs = mapTemporary(directory, capacity * 8L).asLongBuffer()
    private var start = 0
    fun begin() { start = refs.position() }
    fun add(id: Long) { refs.put(id) }
    fun range() = (start.toLong() shl 32) or refs.position().toLong()
    fun closed(): Boolean = refs.position() - start >= 4 && refs[start] == refs[refs.position() - 1]
    fun append(range: Long, area: OsmArea, nodes: OsmCoordinateIndex) {
        val begin = (range ushr 32).toInt()
        val end = range.toInt()
        if (begin >= end) return
        for (i in begin until end) area.add(nodes[refs[i]])
        area.add(0L)
    }
}

/** Scan the widest interior interval, avoiding vertices. A zero separates boundary lines.
 * Even-odd crossings handle inner rings and concave buildings, independent of winding order. */
internal class OsmArea {
    private var refs = LongArray(32)
    private var size = 0
    private var south = Double.MAX_VALUE
    private var north = -Double.MAX_VALUE
    fun clear() {
        size = 0
        south = Double.MAX_VALUE
        north = -Double.MAX_VALUE
    }
    fun add(point: Long) {
        require(size < 524_288)
        if (size == refs.size) refs = refs.copyOf(size * 2)
        refs[size++] = point
        if (point == 0L) return
        val lat = OsmCoordinateIndex.latitude(point)
        south = minOf(south, lat)
        north = maxOf(north, lat)
    }

    /** Retain the footprint for larger destinations to reject stores outside a park, etc. */
    fun dimensions(center: Long): Pair<Int, String> {
        val lat = OsmCoordinateIndex.latitude(center)
        val lon = OsmCoordinateIndex.longitude(center)
        val east = PlaceRadius.east(lat)
        var extent = 0.0
        val outline = StringBuilder()
        var breakLine = false
        var last = 0L
        val ends = hashSetOf<Long>()
        for (i in 0 until size) {
            val point = refs[i]
            if (point == 0L) {
                breakLine = true
                last = 0L
                continue
            }
            if (point == last) continue
            val x = ((OsmCoordinateIndex.longitude(point) - lon) * east).roundToInt()
            val y = ((OsmCoordinateIndex.latitude(point) - lat) * PlaceRadius.NORTH).roundToInt()
            extent = maxOf(extent, kotlin.math.hypot(x.toDouble(), y.toDouble()))
            if (i == 0 || refs[i - 1] == 0L) if (!ends.add(point)) ends.remove(point)
            if (i + 1 == size || refs[i + 1] == 0L) if (!ends.add(point)) ends.remove(point)
            if (outline.isNotEmpty()) outline.append(if (breakLine) '/' else ';')
            outline.append(x).append(',').append(y)
            breakLine = false
            last = point
        }
        val shape = if (extent >= 40 && ends.isEmpty() && outline.length <= 512_000) outline.toString() else ""
        return kotlin.math.ceil(extent).toInt() to shape
    }

    fun point(): Long {
        if (north < south) return 0L
        val center = (south + north) / 2
        var lower = south
        var upper = north
        var first = 0L
        for (i in 0 until size) {
            if (refs[i] == 0L) continue
            if (first == 0L) first = refs[i]
            val lat = OsmCoordinateIndex.latitude(refs[i])
            if (lat <= center) lower = maxOf(lower, lat)
            if (lat > center) upper = minOf(upper, lat)
        }
        val y = (lower + upper) / 2
        val intersections = DoubleArray(size)
        var count = 0
        for (i in 1 until size) {
            val a = refs[i - 1]
            val b = refs[i]
            if (a == 0L || b == 0L) continue
            val y1 = OsmCoordinateIndex.latitude(a)
            val y2 = OsmCoordinateIndex.latitude(b)
            if ((y1 > y) == (y2 > y)) continue
            val x1 = OsmCoordinateIndex.longitude(a)
            val x2 = OsmCoordinateIndex.longitude(b)
            intersections[count++] = x1 + (y - y1) * (x2 - x1) / (y2 - y1)
        }
        if (count % 2 != 0) return first
        intersections.sort(0, count)
        var width = 0.0
        var result = first
        for (i in 1 until count step 2) {
            val span = intersections[i] - intersections[i - 1]
            if (span > width) {
                width = span
                result = OsmCoordinateIndex.point(y, intersections[i - 1] + span / 2)
            }
        }
        return result
    }
}
