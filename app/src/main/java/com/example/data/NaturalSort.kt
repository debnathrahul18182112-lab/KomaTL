package com.example.data

import java.math.BigInteger

/**
 * Natural numeric comparator so filenames sort as page 1, 2, ..., 10 rather than 1, 10, 2.
 */
object NaturalSort : Comparator<String> {

    private val chunkRegex = Regex("\\d+|\\D+")

    override fun compare(a: String?, b: String?): Int {
        if (a == b) return 0
        if (a == null) return -1
        if (b == null) return 1

        val chunksA = chunkRegex.findAll(a).map { it.value }.toList()
        val chunksB = chunkRegex.findAll(b).map { it.value }.toList()

        val limit = minOf(chunksA.size, chunksB.size)
        for (i in 0 until limit) {
            val partA = chunksA[i]
            val partB = chunksB[i]

            val isNumA = partA.firstOrNull()?.isDigit() == true
            val isNumB = partB.firstOrNull()?.isDigit() == true

            val cmp = if (isNumA && isNumB) {
                val bigA = BigInteger(partA)
                val bigB = BigInteger(partB)
                val numCmp = bigA.compareTo(bigB)
                if (numCmp != 0) numCmp else partA.length.compareTo(partB.length)
            } else {
                partA.compareTo(partB, ignoreCase = true)
            }

            if (cmp != 0) return cmp
        }

        return chunksA.size.compareTo(chunksB.size)
    }
}
