package com.gernalix.personalhub.core.location

import java.io.InputStream
import java.io.Writer
import java.util.TreeMap

/** Copenhagen WFS, active DAR entrance records ordered by objectid. Reject schema drift. */
class CopenhagenEntranceData(val expected: Int) {
    private val entries = TreeMap<String, MutableMap<Pair<Int, String>, String>>()
    private var lastId = 0L
    var count = 0
        private set

    init { require(expected in 1..160_000) }

    fun readPage(input: InputStream) {
        val before = count
        input.bufferedReader().use { reader ->
            require(reader.readLine()?.removePrefix("\uFEFF") == HEADER)
            reader.forEachLine { line ->
                // None of the selected fields contain CSV quoting. Refuse an unexpected format.
                require(line.length <= 1024 && '"' !in line && '\t' !in line)
                val columns = line.split(',')
                require(columns.size == 9 && count < expected)
                val id = columns[1].toLong()
                require(id > lastId)
                lastId = id
                val road = columns[2]
                val number = columns[3].toInt()
                val suffix = columns[4]
                val zip = columns[5]
                val district = columns[6]
                val lon = columns[7]
                val lat = columns[8]
                require(road.isNotBlank() && district.isNotBlank() && zip.length == 4 && zip.all(Char::isDigit))
                require(number > 0 && suffix.length <= 1 && suffix.all(Char::isUpperCase))
                require(lat.toDouble() in 55.56..55.81 && lon.toDouble() in 12.4..12.77)
                val houses = entries.getOrPut("$road\t$zip $district") {
                    TreeMap(compareBy<Pair<Int, String>> { it.first }.thenBy { it.second })
                }
                require(houses.put(number to suffix, "$number$suffix,$lat,$lon") == null)
                count++
            }
        }
        require(count > before)
    }

    fun writeTo(writer: Writer) {
        require(count == expected)
        for ((street, houses) in entries) {
            writer.write(street)
            writer.write("\t")
            writer.write(houses.values.joinToString(" "))
            writer.write("\n")
        }
    }

    private companion object {
        const val HEADER = "FID,objectid,vejnavn,husnummer,husbogstav,postnummer,postdistrikt,longitude,latitude"
    }
}
