package com.streambd.iptv.torrent

import org.junit.Assert.*
import org.junit.Test

class TorrentSeasonTest {
    @Test fun naturalOrder() {
        val l = listOf("Show.S01E10.mkv", "Show.S01E2.mkv", "show.s01e01.mkv", "Show.S01E03.mkv")
        val sorted = l.sortedWith { a, b -> MagnetUtil.naturalCompare(a, b) }
        assertEquals(listOf("show.s01e01.mkv", "Show.S01E2.mkv", "Show.S01E03.mkv", "Show.S01E10.mkv"), sorted)
    }

    @Test fun candidatesOrderedAndSamplesDropped() {
        val names = listOf("P/E10.mkv", "P/E2.mkv", "P/Sample/sample.mkv", "P/info.nfo", "P/E1.mkv", "P/sub.srt")
        val mb = 1024L * 1024
        val sizes = listOf(900 * mb, 900 * mb, 20 * mb, 1L, 900 * mb, 1L)
        val c = MagnetUtil.videoCandidates(names, sizes)
        assertEquals(listOf(4, 1, 0), c) // E1, E2, E10
    }

    @Test fun smallSampleOnlyKeepsEverythingIfAllWouldBeDropped() {
        val c = MagnetUtil.videoCandidates(listOf("sample.mp4"), listOf(1000L))
        assertEquals(listOf(0), c)
    }

    @Test fun largeFileNamedSampleKept() {
        val big = 800L * 1024 * 1024
        assertEquals(listOf(0), MagnetUtil.videoCandidates(listOf("Sample Movie.mkv"), listOf(big)))
    }

    @Test fun humanSizes() {
        assertEquals("1.5 GB", MagnetUtil.humanSize((1.5 * 1024 * 1024 * 1024).toLong()))
        assertEquals("700 MB", MagnetUtil.humanSize(700L * 1024 * 1024))
        assertEquals("5 KB", MagnetUtil.humanSize(5L * 1024))
    }
}
