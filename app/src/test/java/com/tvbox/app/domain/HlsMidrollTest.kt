package com.tvbox.app.domain

import com.tvbox.app.data.HlsMidrollSession
import java.io.ByteArrayInputStream
import java.net.URI
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HlsMidrollTest {
    private val base = URI("https://example.test/movie/index.m3u8")

    @Test fun explicitMarkedGroupUsesOriginalTimelineAndDoesNotRetryInsideSameGroup() {
        val playlist = vod(
            parts("episode", 2),
            "# ppvod-ad-injected v1\n" + parts("/ad/clip", 3),
            parts("resume", 2),
        )
        val candidate = HlsMidroll.candidates(base, playlist).single()
        assertEquals(8_000L, candidate.startMs)
        assertEquals(20_000L, candidate.endMs)
        assertTrue(candidate.confirmedByPlaylist)

        val playback = HlsMidrollSession(OkHttpClient())
        playback.observe(base, playlist.toByteArray(), 28_000_000L)
        assertNull(playback.skipTarget(7_999L, 28_000L, 800L))
        assertNull(playback.skipTarget(8_001L, 25_000L, 900L))
        assertEquals(20_000L, playback.skipTarget(8_001L, 28_000L, 1_000L))
        assertNull(playback.skipTarget(8_020L, 28_000L, 1_500L))
        assertNull(playback.skipTarget(22_000L, 28_000L, 2_100L))
        assertEquals(20_000L, playback.skipTarget(16_000L, 28_000L, 3_000L))
    }

    @Test fun recurringForeignClearGroupWorksWithEncryptedProgramme() {
        val same = parts("/advert/clip", 3)
        val playlist = vod(
            "#EXT-X-KEY:METHOD=AES-128,URI=\"keys/a\"\n" + parts("main", 2),
            "#EXT-X-KEY:METHOD=NONE\n$same",
            "#EXT-X-KEY:METHOD=AES-128,URI=\"keys/a\"\n" + parts("other", 2),
            "#EXT-X-KEY:METHOD=NONE\n$same",
            "#EXT-X-KEY:METHOD=AES-128,URI=\"keys/a\"\n" + parts("finish", 2),
        )
        assertEquals(listOf(8_000L, 28_000L), HlsMidroll.candidates(base, playlist)
            .filter { it.confirmedByPlaylist }.map { it.startMs })
    }

    @Test fun liangziMarkerImmediatelyBeforeBoundaryBelongsToFollowingGroup() {
        val playlist = vod(
            parts("episode", 2) + "\n# ppvod-ad-injected v1",
            parts("/ad/clip", 3),
            parts("resume", 2),
        )
        val candidate = HlsMidroll.candidates(base, playlist).single()
        assertTrue(candidate.confirmedByPlaylist)
        assertEquals(8_000L, candidate.startMs)
        assertEquals(20_000L, candidate.endMs)

        val misplaced = vod(
            parts("episode", 1) + "\n# ppvod-ad-injected v1\n" + parts("more", 1),
            parts("clip", 3),
            parts("resume", 2),
        )
        assertFalse(HlsMidroll.candidates(base, misplaced).single().confirmedByPlaylist)
    }

    @Test fun sameDirectoryProbeNeedsStableProgrammeAndForeignSignal() {
        val candidate = HlsMidroll.candidates(base, vod(parts("before", 2), parts("break", 2), parts("after", 2))).single()
        assertFalse(candidate.confirmedByPlaylist)
        val headers = mapOf(
            "before1.ts" to HlsVideoHeader(9_000_000L, "main", "p"),
            "break0.ts" to HlsVideoHeader(133_200L, "insert", "p"),
            "break1.ts" to HlsVideoHeader(493_200L, "insert", "p"),
            "after0.ts" to HlsVideoHeader(9_360_000L, "main", "p"),
        )
        assertTrue(candidate.confirmsWith { headers[it.uri.path.substringAfterLast('/')] })
        val legitimateChange = headers + ("after0.ts" to HlsVideoHeader(10_080_000L, "main", "p"))
        assertFalse(candidate.confirmsWith { legitimateChange[it.uri.path.substringAfterLast('/')] })
        // Encoding differs but PTS does not reset: still foreign, programme resumes seamlessly.
        val noReverseJump = headers + mapOf(
            "break0.ts" to HlsVideoHeader(9_360_000L, "insert", "p"),
            "break1.ts" to HlsVideoHeader(9_720_000L, "insert", "p"),
        )
        assertTrue(candidate.confirmsWith { noReverseJump[it.uri.path.substringAfterLast('/')] })
        // Same encoding as programme but PTS restarts near zero: also foreign.
        val ptsResetOnly = headers + mapOf(
            "break0.ts" to HlsVideoHeader(133_200L, "main", "p"),
            "break1.ts" to HlsVideoHeader(493_200L, "main", "p"),
        )
        assertTrue(candidate.confirmsWith { ptsResetOnly[it.uri.path.substringAfterLast('/')] })
        // Neither signal: looks like ordinary programme segments, do not skip.
        val neitherSignal = headers + mapOf(
            "break0.ts" to HlsVideoHeader(9_360_000L, "main", "p"),
            "break1.ts" to HlsVideoHeader(9_720_000L, "main", "p"),
        )
        assertFalse(candidate.confirmsWith { neitherSignal[it.uri.path.substringAfterLast('/')] })
    }

    @Test fun repeatingGroupConfirmsEvenInProgrammeDirectory() {
        val clip = parts("clip", 3)
        val playlist = vod(parts("main", 2), clip, parts("other", 2), clip, parts("finish", 2))
        val candidates = HlsMidroll.candidates(base, playlist)
        assertEquals(listOf(8_000L, 28_000L), candidates.filter { it.confirmedByPlaylist }.map { it.startMs })
        // The programme group between the two repeats is not confirmed.
        assertFalse(candidates.single { it.startMs == 20_000L }.confirmedByPlaylist)
    }

    @Test fun separateDirectoryGroupConfirmsWithoutMarkerOrRepeat() {
        val playlist = vod(parts("main", 2), parts("/advert/clip", 3), parts("finish", 2))
        assertTrue(HlsMidroll.candidates(base, playlist).single().confirmedByPlaylist)
        // Neighbours in different directories, group in a third: still inserted.
        val thirdDirectory = vod(parts("/a/main", 2), parts("/advert/clip", 3), parts("/b/finish", 2))
        assertTrue(HlsMidroll.candidates(base, thirdDirectory).single().confirmedByPlaylist)
        // Group sharing the preceding programme directory is not confirmed by directory.
        val sharedDirectory = vod(parts("/a/main", 2), parts("/a/clip", 3), parts("/b/finish", 2))
        assertFalse(HlsMidroll.candidates(base, sharedDirectory).single().confirmedByPlaylist)
        // Group segments scattered across directories are not confirmed by directory.
        val scattered = vod(
            parts("main", 2),
            parts("/x/clip", 2) + "\n" + parts("/y/clip", 1),
            parts("finish", 2),
        )
        assertFalse(HlsMidroll.candidates(base, scattered).single().confirmedByPlaylist)
    }

    @Test fun encryptedConfirmedGroupIsKeptAndSkipped() {
        val playlist = vod(
            "#EXT-X-KEY:METHOD=AES-128,URI=\"keys/a\"\n" + parts("main", 2),
            parts("/advert/clip", 3),
            parts("finish", 2),
        )
        val candidate = HlsMidroll.candidates(base, playlist).single()
        assertTrue(candidate.confirmedByPlaylist)
        val playback = HlsMidrollSession(OkHttpClient())
        playback.observe(base, playlist.toByteArray(), 28_000_000L)
        assertEquals(20_000L, playback.skipTarget(9_000L, 28_000L, 1_000L))
    }

    @Test fun headTailAndOutOfRangeGroupsAreNotCandidates() {
        val clip = parts("/advert/clip", 3)
        // Repeated clip at head and tail only: no mid-programme candidate is confirmed.
        val headTail = vod(clip, parts("main", 2), parts("other", 2), clip)
        assertTrue(HlsMidroll.candidates(base, headTail).none { it.confirmedByPlaylist })
        // Too long (40s), too short (4s, one segment), too many segments (13 x 2s).
        assertTrue(HlsMidroll.candidates(base, vod(parts("main", 2), parts("/advert/clip", 10), parts("finish", 2))).isEmpty())
        assertTrue(HlsMidroll.candidates(base, vod(parts("main", 2), parts("/advert/clip", 1), parts("finish", 2))).isEmpty())
        val many = (0 until 13).joinToString("\n") { "#EXTINF:2,\n/advert/clip$it.ts" }
        assertTrue(HlsMidroll.candidates(base, vod(parts("main", 2), many, parts("finish", 2))).isEmpty())
    }

    @Test fun verifiedAiqiyiClipNeedsExactOrderedSegmentsAndAnIsolatedGroup() {
        val source = URI("https://play.ly166.com:65/episode/index.m3u8")
        val path = "/stream/20261119/6afe980906206cf1f5be2124/2916b8"
        val segments = listOf(
            "indexcaf6203710cb7D15.jpeg", "indexgfG883Ec6416D2Ea.jpeg", "index83a6fD1DD2G3d3Gf.jpeg",
            "index1EGbED6DD9CG96eE.jpeg", "indexBD73CEba5E152gEf.jpeg",
        ).mapIndexed { index, name -> "#EXTINF:${if (index == 4) "1.566667" else "4"},\n$path/$name" }
        val before = parts("main", 2)
        val after = parts("after", 2)
        val whole = vod(before, segments.joinToString("\n"), after)
        val candidate = HlsMidroll.candidates(source, whole).single()
        assertTrue(candidate.confirmedByPlaylist)
        assertEquals(25_567L, candidate.endMs)

        // A changed duration no longer matches the fingerprint, but the group is still
        // served from its own directory, so directory separation confirms it.
        val changed = whole.replace("#EXTINF:1.566667,", "#EXTINF:1.600000,")
        assertTrue(HlsMidroll.candidates(source, changed).single().confirmedByPlaylist)
    }

    @Test fun groupSplitAcrossDiscontinuitiesCannotConfirmEitherHalf() {
        val candidates = HlsMidroll.candidates(base, vod(
            parts("before", 2), parts("breakA", 2), parts("breakB", 2), parts("after", 2),
        ))
        val headers = mapOf(
            "before1.ts" to HlsVideoHeader(9_000_000L, "main", "p"),
            "breakA0.ts" to HlsVideoHeader(133_200L, "insert", "p"),
            "breakA1.ts" to HlsVideoHeader(493_200L, "insert", "p"),
            "breakB0.ts" to HlsVideoHeader(853_200L, "insert", "p"),
            "breakB1.ts" to HlsVideoHeader(1_213_200L, "insert", "p"),
            "after0.ts" to HlsVideoHeader(9_360_000L, "main", "p"),
        )
        assertEquals(2, candidates.size)
        assertTrue(candidates.none { it.confirmedByPlaylist || it.confirmsWith { segment ->
            headers[segment.uri.path.substringAfterLast('/')]
        } })
    }

    @Test fun slidingPlaylistAndTerminalGroupKeepOriginalPlayback() {
        val playlist = vod(parts("before", 2), "# ppvod-ad-injected v1\n" + parts("/ad/clip", 2))
        assertTrue(HlsMidroll.candidates(base, playlist).isEmpty())
        assertTrue(HlsMidroll.candidates(base, playlist.replace("#EXT-X-ENDLIST", "")).isEmpty())
    }

    @Test fun parsesH264ConfigAndPtsFromTransportStreamWithPrefix() {
        val offset = 75
        val bytes = ByteArray(offset + 188 * 3) { 0xff.toByte() }
        for (packet in 0..2) {
            val i = offset + packet * 188
            bytes[i] = 0x47
            bytes[i + 1] = if (packet == 0) 0x41 else 0x01
            bytes[i + 2] = if (packet == 0) 0 else 1
            bytes[i + 3] = 0x10
        }
        val video = byteArrayOf(
            0, 0, 1, 0xe0.toByte(), 0, 0, 0x80.toByte(), 0x80.toByte(), 5,
            0x21, 0x00, 0x09, 0x10, 0xa1.toByte(),
            0, 0, 0, 1, 0x67, 0x12, 0x34,
            0, 0, 0, 1, 0x68, 0x23, 0x45,
            0, 0, 1, 0x65, 0x11,
        )
        video.copyInto(bytes, offset + 4)
        val header = TsVideoHeader.read(bytes)
        assertNotNull(header)
        assertEquals(133_200L, header?.pts90k)
        assertEquals("g\u00124", header?.sps)
        assertEquals("h#E", header?.pps)
        assertNull(TsVideoHeader.read(bytes.copyOf(50)))
    }

    @Test fun readsLaterVideoConfigWithinBoundedPrefixAndKeepsFirstPts() {
        val bytes = ByteArray(188 * 300) { 0xff.toByte() }
        for (index in 0 until 300) {
            val packet = index * 188
            bytes[packet] = 0x47
            bytes[packet + 1] = if (index == 0 || index == 290) 0x41 else 0x1f
            bytes[packet + 2] = if (index == 0 || index == 290) 0 else 0xff.toByte()
            bytes[packet + 3] = 0x10
        }
        byteArrayOf(
            0, 0, 1, 0xe0.toByte(), 0, 0, 0x80.toByte(), 0x80.toByte(), 5,
            0x21, 0, 9, 0x10, 0xa1.toByte(), 0, 0, 1, 0x61, 1,
        ).copyInto(bytes, 4)
        byteArrayOf(
            0, 0, 1, 0xe0.toByte(), 0, 0, 0x80.toByte(), 0, 0,
            0, 0, 1, 0x67, 0x12, 0x34, 0, 0, 1, 0x68, 0x23, 0x45, 0, 0, 1, 0x65, 0x11,
        ).copyInto(bytes, 290 * 188 + 4)
        assertNull(TsVideoHeader.read(bytes.copyOf(48 * 1_024)))
        assertEquals(HlsVideoHeader(133_200L, "g\u00124", "h#E"), TsVideoHeader.readFrom(ByteArrayInputStream(bytes)))
    }

    private fun parts(stem: String, count: Int): String =
        (0 until count).joinToString("\n") { "#EXTINF:4,\n$stem$it.ts" }

    private fun vod(vararg groups: String): String =
        "#EXTM3U\n" + groups.joinToString("\n#EXT-X-DISCONTINUITY\n") + "\n#EXT-X-ENDLIST\n"
}
