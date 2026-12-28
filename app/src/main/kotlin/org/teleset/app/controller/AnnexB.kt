// SPDX-FileCopyrightText: 2026 The Teleset authors
// SPDX-License-Identifier: Apache-2.0

package org.teleset.app.controller

/**
 * Minimal H.264 Annex-B parsing: finds NAL units (separated by 00 00 01 or
 * 00 00 00 01 start codes) so the decoder can be given the SPS/PPS it needs.
 */
object AnnexB {
    const val NAL_SPS = 7
    const val NAL_PPS = 8

    /** A NAL unit as `[start, end)` offsets, including its start code. */
    data class Nal(val type: Int, val start: Int, val end: Int)

    fun nals(data: ByteArray, length: Int = data.size): List<Nal> {
        val starts = mutableListOf<Pair<Int, Int>>() // (start-code offset, payload offset)
        var i = 0
        while (i + 3 <= length) {
            if (data[i].toInt() == 0 && data[i + 1].toInt() == 0) {
                if (data[i + 2].toInt() == 1) {
                    starts += i to i + 3
                    i += 3
                    continue
                }
                if (i + 4 <= length && data[i + 2].toInt() == 0 && data[i + 3].toInt() == 1) {
                    starts += i to i + 4
                    i += 4
                    continue
                }
            }
            i++
        }
        return starts.mapIndexedNotNull { idx, (start, payload) ->
            val end = if (idx + 1 < starts.size) starts[idx + 1].first else length
            if (payload >= end) null else Nal(data[payload].toInt() and 0x1F, start, end)
        }
    }

    /** The SPS and PPS (with start codes) at the front of a keyframe, or null. */
    fun parameterSets(data: ByteArray, length: Int = data.size): Pair<ByteArray, ByteArray>? {
        val units = nals(data, length)
        val sps = units.firstOrNull { it.type == NAL_SPS } ?: return null
        val pps = units.firstOrNull { it.type == NAL_PPS } ?: return null
        return data.copyOfRange(sps.start, sps.end) to data.copyOfRange(pps.start, pps.end)
    }
}
