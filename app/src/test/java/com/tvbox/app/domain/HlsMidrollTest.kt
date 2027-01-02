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
        // Repeated clip at head is now confirmed (strong signal); the tail
        // repeat is still never skipped.
        val headTail = vod(clip, parts("main", 2), parts("other", 2), clip)
        val headTailCandidates = HlsMidroll.candidates(base, headTail)
        assertEquals(listOf(0L), headTailCandidates.filter { it.confirmedByPlaylist }.map { it.startMs })
        // Strong signals (separate directory here) now widen to 1 segment / <=60s:
        // 40s, one 4s segment and 13 x 2s all confirm.
        assertTrue(HlsMidroll.candidates(base, vod(parts("main", 2), parts("/advert/clip", 10), parts("finish", 2)))
            .single().confirmedByPlaylist)
        assertTrue(HlsMidroll.candidates(base, vod(parts("main", 2), parts("/advert/clip", 1), parts("finish", 2)))
            .single().confirmedByPlaylist)
        val many = (0 until 13).joinToString("\n") { "#EXTINF:2,\n/advert/clip$it.ts" }
        assertTrue(HlsMidroll.candidates(base, vod(parts("main", 2), many, parts("finish", 2)))
            .single().confirmedByPlaylist)
        // Beyond the strong cap (64s) still no candidate, and a weak
        // (probe-only) group keeps the old 8-35s / 2-12 segment bounds.
        assertTrue(HlsMidroll.candidates(base, vod(parts("main", 2), parts("/advert/clip", 16), parts("finish", 2))).isEmpty())
        assertTrue(HlsMidroll.candidates(base, vod(parts("main", 2), parts("clip", 10), parts("finish", 2))).isEmpty())
        assertTrue(HlsMidroll.candidates(base, vod(parts("main", 2), parts("clip", 1), parts("finish", 2))).isEmpty())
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


    @Test fun explicitCueMarkersCreateCandidateWithoutDiscontinuity() {
        // No discontinuity anywhere: the marker alone must produce the candidate.
        val playlist = "#EXTM3U\n" + parts("main", 2) +
            "\n#EXT-X-CUE-OUT:12\n" + parts("clip", 3) +
            "\n#EXT-X-CUE-IN\n" + parts("finish", 2) + "\n#EXT-X-ENDLIST\n"
        val candidate = HlsMidroll.candidates(base, playlist).single()
        assertTrue(candidate.confirmedByPlaylist)
        assertEquals(8_000L, candidate.startMs)
        assertEquals(20_000L, candidate.endMs)
    }

    @Test fun explicitCueDurationSpellingsAndEarlyCueIn() {
        // :DURATION= spelling, planned 30s but CUE-IN after 12s wins.
        val early = "#EXTM3U\n" + parts("main", 2) +
            "\n#EXT-X-CUE-OUT:DURATION=30\n" + parts("clip", 3) +
            "\n#EXT-X-CUE-IN\n" + parts("finish", 2) + "\n#EXT-X-ENDLIST\n"
        assertEquals(20_000L, HlsMidroll.candidates(base, early).single().endMs)
        // No CUE-IN: planned duration bounds the range by EXTINF accumulation.
        val unclosed = "#EXTM3U\n" + parts("main", 2) +
            "\n#EXT-X-CUE-OUT:8\n" + parts("clip", 4) +
            "\n" + parts("finish", 2) + "\n#EXT-X-ENDLIST\n"
        val candidate = HlsMidroll.candidates(base, unclosed).single()
        assertEquals(8_000L, candidate.startMs)
        assertEquals(16_000L, candidate.endMs)
    }

    @Test fun explicitMarkerAllowsSingleSegmentAndUpTo120Seconds() {
        val single = "#EXTM3U\n" + parts("main", 2) +
            "\n#EXT-X-CUE-OUT:15\n#EXTINF:15,\nclip0.ts\n#EXT-X-CUE-IN\n" +
            parts("finish", 2) + "\n#EXT-X-ENDLIST\n"
        assertEquals(23_000L, HlsMidroll.candidates(base, single).single().endMs)
        // 100s marked range confirms; 124s exceeds the explicit cap.
        val long = "#EXTM3U\n" + parts("main", 2) +
            "\n#EXT-X-CUE-OUT:100\n" + parts("clip", 25) +
            "\n#EXT-X-CUE-IN\n" + parts("finish", 2) + "\n#EXT-X-ENDLIST\n"
        assertEquals(108_000L, HlsMidroll.candidates(base, long).single().endMs)
        val tooLong = long.replace("CUE-OUT:100", "CUE-OUT:124").replace(parts("clip", 25), parts("clip", 31))
        assertTrue(HlsMidroll.candidates(base, tooLong).isEmpty())
        // Explicitly marked head range is skipped; marked tail range is not.
        val head = "#EXTM3U\n#EXT-X-CUE-OUT:12\n" + parts("clip", 3) +
            "\n#EXT-X-CUE-IN\n" + parts("main", 2) + "\n#EXT-X-ENDLIST\n"
        val headCandidate = HlsMidroll.candidates(base, head).single()
        assertEquals(0L, headCandidate.startMs)
        assertEquals(12_000L, headCandidate.endMs)
        val tail = "#EXTM3U\n" + parts("main", 2) +
            "\n#EXT-X-CUE-OUT:12\n" + parts("clip", 3) + "\n#EXT-X-CUE-IN\n#EXT-X-ENDLIST\n"
        assertTrue(HlsMidroll.candidates(base, tail).isEmpty())
    }

    @Test fun daterangeScte35MarkersAndEabnIgnored() {
        val playlist = "#EXTM3U\n" + parts("main", 2) +
            "\n#EXT-X-DATERANGE:ID=\"ad1\",X-TYPE=\"EABN\",SCTE35-OUT=0xFC30" +
            "\n" + parts("more", 2) +
            "\n#EXT-X-DATERANGE:ID=\"ad1\",PLANNED-DURATION=12,SCTE35-OUT=0xFC30" +
            "\n" + parts("clip", 3) +
            "\n#EXT-X-DATERANGE:ID=\"ad1\",SCTE35-IN=0xFC30" +
            "\n" + parts("finish", 2) + "\n#EXT-X-ENDLIST\n"
        val candidate = HlsMidroll.candidates(base, playlist).single()
        // EABN early notification must not move the start into the programme.
        assertEquals(16_000L, candidate.startMs)
        assertEquals(28_000L, candidate.endMs)
        // Non-SCTE35 DATERANGE is not an ad.
        val notAd = playlist.replace("SCTE35-OUT", "X-CUSTOM").replace("SCTE35-IN", "X-CUSTOM")
        assertTrue(HlsMidroll.candidates(base, notAd).none { it.confirmedByPlaylist })
    }

    @Test fun cueOutContConfirmsExistingGroupOnly() {
        val playlist = vod(
            parts("main", 2),
            "#EXT-X-CUE-OUT-CONT:ElapsedTime=0,Duration=12\n" + parts("clip", 3),
            parts("finish", 2),
        )
        assertTrue(HlsMidroll.candidates(base, playlist).single().confirmedByPlaylist)
        // CONT alone in one unbroken group creates no candidate.
        val singleGroup = "#EXTM3U\n" + parts("main", 2) +
            "\n#EXT-X-CUE-OUT-CONT:4/12\n" + parts("clip", 3) +
            "\n" + parts("finish", 2) + "\n#EXT-X-ENDLIST\n"
        assertTrue(HlsMidroll.candidates(base, singleGroup).isEmpty())
    }

    @Test fun repeatedGroupWithSignedQueryTokensConfirms() {
        fun clip(token: String) = (0 until 3).joinToString("\n") {
            "#EXTINF:4,\nclip$it.ts?token=$token$it"
        }
        val playlist = vod(parts("main", 2), clip("a"), parts("other", 2), clip("b"), parts("finish", 2))
        val candidates = HlsMidroll.candidates(base, playlist)
        assertEquals(listOf(8_000L, 28_000L), candidates.filter { it.confirmedByPlaylist }.map { it.startMs })
    }

    @Test fun sameNameProgrammeSegmentsDifferingByQueryDoNotConfirm() {
        // Programme served as seg.ts?id=N: stripped groups "repeat" everywhere,
        // but within-group stripped names collide, so no confirmation.
        fun programme(from: Int) = (0 until 3).joinToString("\n") {
            "#EXTINF:4,\nseg.ts?id=${from + it}"
        }
        val playlist = vod(parts("main", 2), programme(1), parts("other", 2), programme(4), parts("finish", 2))
        assertTrue(HlsMidroll.candidates(base, playlist).none { it.confirmedByPlaylist })
    }

    @Test fun strongSignalWideningDoesNotConfirmProgrammeRecapByProbeAlone() {
        // A 40s same-directory recap group has no strong signal and exceeds
        // the probe-only cap, so it is not even a candidate.
        val playlist = vod(parts("main", 2), parts("recap", 10), parts("finish", 2))
        assertTrue(HlsMidroll.candidates(base, playlist).isEmpty())
    }

    @Test fun headAdSkipsOnlyOnStrongSignal() {
        // CK-like: head clip repeats as a mid-roll, separate directory.
        val clip = parts("/advert/clip", 3)
        val playlist = vod(clip, parts("main", 2), parts("other", 2), clip, parts("finish", 2))
        val candidates = HlsMidroll.candidates(base, playlist)
        assertEquals(listOf(0L, 28_000L), candidates.filter { it.confirmedByPlaylist }.map { it.startMs })
        // Playback at position 0 seeks past the head ad, without retrying.
        val playback = HlsMidrollSession(OkHttpClient())
        val durationMs = 48_000L
        playback.observe(base, playlist.toByteArray(), durationMs * 1_000)
        assertEquals(12_000L, playback.skipTarget(0L, durationMs, 1_000L))
        assertNull(playback.skipTarget(0L, durationMs, 1_500L))
        // Separate-directory head group alone is a strong signal.
        val separate = vod(parts("/advert/clip", 3), parts("main", 2), parts("finish", 2))
        assertEquals(0L, HlsMidroll.candidates(base, separate).single { it.confirmedByPlaylist }.startMs)
        // Same-directory head group with no signal: opening is never eaten.
        val plain = vod(parts("opening", 3), parts("main", 2), parts("finish", 2))
        assertTrue(HlsMidroll.candidates(base, plain).none { it.startMs == 0L })
    }

    @Test fun encryptionMismatchConfirmsSameDirectoryGroup() {
        // 360-like: clear ad group inside an AES-128 programme, same directory.
        val playlist = vod(
            "#EXT-X-KEY:METHOD=AES-128,URI=\"keys/a\"\n" + parts("main", 2),
            "#EXT-X-KEY:METHOD=NONE\n" + parts("clip", 3),
            "#EXT-X-KEY:METHOD=AES-128,URI=\"keys/a\"\n" + parts("finish", 2),
        )
        assertTrue(HlsMidroll.candidates(base, playlist).single().confirmedByPlaylist)
        // Reverse: encrypted group inside a clear programme.
        val reverse = vod(
            parts("main", 2),
            "#EXT-X-KEY:METHOD=AES-128,URI=\"keys/a\"\n" + parts("clip", 3),
            "#EXT-X-KEY:METHOD=NONE\n" + parts("finish", 2),
        )
        assertTrue(HlsMidroll.candidates(base, reverse).single().confirmedByPlaylist)
        // Head clear group before an AES programme also confirms.
        val head = vod(
            parts("/advert/clip", 3),
            "#EXT-X-KEY:METHOD=AES-128,URI=\"keys/a\"\n" + parts("main", 2),
            parts("finish", 2),
        )
        assertEquals(0L, HlsMidroll.candidates(base, head).single { it.confirmedByPlaylist }.startMs)
    }

    @Test fun keyRotationDoesNotConfirmByEncryption() {
        // KEY URI rotation with the same method is not a mismatch.
        val uriRotation = vod(
            "#EXT-X-KEY:METHOD=AES-128,URI=\"keys/a\"\n" + parts("main", 2),
            "#EXT-X-KEY:METHOD=AES-128,URI=\"keys/b\"\n" + parts("clip", 3),
            "#EXT-X-KEY:METHOD=AES-128,URI=\"keys/c\"\n" + parts("finish", 2),
        )
        assertTrue(HlsMidroll.candidates(base, uriRotation).none { it.confirmedByPlaylist })
        // Programme-side method change: neighbours disagree, no confirmation.
        val methodChange = vod(
            "#EXT-X-KEY:METHOD=AES-128,URI=\"keys/a\"\n" + parts("main", 2),
            "#EXT-X-KEY:METHOD=AES-128,URI=\"keys/b\"\n" + parts("clip", 3),
            "#EXT-X-KEY:METHOD=SAMPLE-AES,URI=\"keys/c\"\n" + parts("finish", 2),
        )
        assertTrue(HlsMidroll.candidates(base, methodChange).none { it.confirmedByPlaylist })
    }

    @Test fun denseDiscontinuityWeakCandidatesAreCapped() {
        // Ruyi-like: a discontinuity every 20s, all in one directory.
        val groups = (0 until 60).map { parts("seg$it-", 5) }
        val playlist = vod(*groups.toTypedArray())
        val candidates = HlsMidroll.candidates(base, playlist)
        assertTrue(candidates.none { it.confirmedByPlaylist })
        assertTrue("weak=${candidates.size}", candidates.size <= 16)
        // A single same-directory mid-roll (Feifan-like) is still probed.
        val single = vod(parts("main", 2), parts("break", 2), parts("after", 2))
        assertEquals(1, HlsMidroll.candidates(base, single).size)
    }

    @Test fun pmtAndAacBothDifferingConfirmsNormalizedGroup() {
        // Same directory, same SPS, PTS continuous: only PMT+AAC can tell.
        val candidate = HlsMidroll.candidates(base, vod(parts("before", 2), parts("break", 2), parts("after", 2))).single()
        fun header(pts: Long, tracks: String, audio: String?) =
            HlsVideoHeader(pts, "main", "p", tracks, audio)
        val programmeTracks = "27:256,15:257"
        val adTracks = "27:257,15:258"
        val headers = mapOf(
            "before1.ts" to header(9_000_000L, programmeTracks, "1/4/2"), // 44.1k? sf4=44100
            "break0.ts" to header(9_360_000L, adTracks, "1/3/2"),
            "break1.ts" to header(9_720_000L, adTracks, "1/3/2"),
            "after0.ts" to header(9_360_000L, programmeTracks, "1/4/2"),
        )
        assertTrue(candidate.confirmsWith { headers[it.uri.path.substringAfterLast('/')] })
        // Single signal only (legitimate recap / encoder restart changing
        // just the track table, or just the audio config) never confirms.
        val pmtOnly = headers + mapOf(
            "break0.ts" to header(9_360_000L, adTracks, "1/4/2"),
            "break1.ts" to header(9_720_000L, adTracks, "1/4/2"),
        )
        assertFalse(candidate.confirmsWith { pmtOnly[it.uri.path.substringAfterLast('/')] })
        val aacOnly = headers + mapOf(
            "break0.ts" to header(9_360_000L, programmeTracks, "1/3/2"),
            "break1.ts" to header(9_720_000L, programmeTracks, "1/3/2"),
        )
        assertFalse(candidate.confirmsWith { aacOnly[it.uri.path.substringAfterLast('/')] })
        // Programme before/after disagree: no three-way agreement, no skip.
        val programmeChanged = headers + ("after0.ts" to header(9_360_000L, adTracks, "1/3/2"))
        assertFalse(candidate.confirmsWith { programmeChanged[it.uri.path.substringAfterLast('/')] })
        // Mixed candidate group is not one inserted clip.
        val mixed = headers + ("break1.ts" to header(9_720_000L, programmeTracks, "1/4/2"))
        assertFalse(candidate.confirmsWith { mixed[it.uri.path.substringAfterLast('/')] })
    }

    @Test fun parsesPatPmtAndAdtsFromTransportStream() {
        // PAT (PMT pid 0x1000) + PMT (video 27:0x100, audio 15:0x101)
        // + audio PES with ADTS + video PES with SPS/PPS.
        val bytes = ByteArray(188 * 4) { 0xff.toByte() }
        fun packet(index: Int, pid: Int, payload: ByteArray) {
            val i = index * 188
            bytes[i] = 0x47
            bytes[i + 1] = (0x40 or (pid shr 8)).toByte()
            bytes[i + 2] = (pid and 0xff).toByte()
            bytes[i + 3] = 0x10
            payload.copyInto(bytes, i + 4)
        }
        // PAT: pointer 0, table 0, section len 13, tsid 1, ver, sec 0, last 0,
        // program 1 -> pid 0x1000, CRC placeholder.
        packet(0, 0, byteArrayOf(0, 0, 0xb0.toByte(), 13, 0, 1, 0xc1.toByte(), 0, 0,
            0, 1, 0xf0.toByte(), 0, 0, 0, 0, 0))
        // PMT: pointer 0, table 2, section len 23, program 1, ver, sec, last,
        // PCR pid 0x100, program info len 0, [27,0x100,0][15,0x101,0], CRC.
        packet(1, 0x1000, byteArrayOf(0, 2, 0xb0.toByte(), 23, 0, 1, 0xc1.toByte(), 0, 0,
            0xe1.toByte(), 0, 0xf0.toByte(), 0,
            27, 0xe1.toByte(), 0, 0xf0.toByte(), 0,
            15, 0xe1.toByte(), 1, 0xf0.toByte(), 0, 0, 0, 0, 0))
        // Audio PES stream 0xc0, header len 5, ADTS: profile1 sf3(48k) ch2.
        packet(2, 0x101, byteArrayOf(0, 0, 1, 0xc0.toByte(), 0, 0, 0x80.toByte(), 0x80.toByte(), 5,
            0x21, 0, 9, 0x10, 0xa1.toByte(),
            0xff.toByte(), 0xf1.toByte(), 0x4c, 0x80.toByte(), 0x02, 0xdf.toByte(), 0xfc.toByte()))
        packet(3, 0x100, byteArrayOf(
            0, 0, 1, 0xe0.toByte(), 0, 0, 0x80.toByte(), 0x80.toByte(), 5,
            0x21, 0x00, 0x09, 0x10, 0xa1.toByte(),
            0, 0, 0, 1, 0x67, 0x12, 0x34, 0, 0, 0, 1, 0x68, 0x23, 0x45, 0, 0, 1, 0x65, 0x11))
        val header = TsVideoHeader.read(bytes)
        assertNotNull(header)
        assertEquals("15:257,27:256", header?.trackTable)
        assertEquals("1/3/2", header?.audioConfig)
    }

    @Test fun probeKeepsReadingPast48kUntilAacEvidenceArrives() {
        // Packet order on a high-bitrate segment: PAT/PMT, then a large
        // keyframe PES, and the first audio PES only past the 48 KB
        // prefix. Stopping at SPS/PPS would starve PMT+AAC of its audio
        // half, so readFrom must keep reading within its budget. A PMT
        // with no ADTS AAC track can never complete the evidence and
        // must stop at 48 KB instead of draining the whole budget.
        fun packet(pid: Int, payload: ByteArray, pusi: Boolean = true): ByteArray {
            val bytes = ByteArray(188) { 0xff.toByte() }
            bytes[0] = 0x47
            bytes[1] = ((if (pusi) 0x40 else 0) or (pid shr 8)).toByte()
            bytes[2] = (pid and 0xff).toByte()
            bytes[3] = 0x10
            payload.copyInto(bytes, 4)
            return bytes
        }
        val pat = packet(0, byteArrayOf(0, 0, 0xb0.toByte(), 13, 0, 1, 0xc1.toByte(), 0, 0,
            0, 1, 0xf0.toByte(), 0, 0, 0, 0, 0))
        fun pmt(audioType: Int) = packet(0x1000, byteArrayOf(0, 2, 0xb0.toByte(), 23, 0, 1,
            0xc1.toByte(), 0, 0, 0xe1.toByte(), 0, 0xf0.toByte(), 0,
            27, 0xe1.toByte(), 0, 0xf0.toByte(), 0,
            audioType.toByte(), 0xe1.toByte(), 1, 0xf0.toByte(), 0, 0, 0, 0, 0))
        val video = packet(0x100, byteArrayOf(
            0, 0, 1, 0xe0.toByte(), 0, 0, 0x80.toByte(), 0x80.toByte(), 5,
            0x21, 0x00, 0x09, 0x10, 0xa1.toByte(),
            0, 0, 0, 1, 0x67, 0x12, 0x34, 0, 0, 0, 1, 0x68, 0x23, 0x45, 0, 0, 1, 0x65, 0x11))
        val audio = packet(0x101, byteArrayOf(0, 0, 1, 0xc0.toByte(), 0, 0, 0x80.toByte(),
            0x80.toByte(), 5, 0x21, 0, 9, 0x10, 0xa1.toByte(),
            0xff.toByte(), 0xf1.toByte(), 0x4c, 0x80.toByte(), 0x02, 0xdf.toByte(), 0xfc.toByte()))
        val nullPacket = packet(0x1fff, ByteArray(0), pusi = false)
        fun assemble(vararg parts: ByteArray): ByteArray =
            parts.fold(ByteArray(0)) { acc, part -> acc + part }

        // Audio PES starts after 283 packets (> 48 KB of keyframe/nulls).
        val lateAudio = assemble(pat, pmt(15), video,
            *Array(280) { nullPacket }, audio)
        assertNull(TsVideoHeader.read(lateAudio.copyOf(48 * 1_024))?.audioConfig)
        val header = TsVideoHeader.readFrom(ByteArrayInputStream(lateAudio))
        assertNotNull(header)
        assertEquals("15:257,27:256", header?.trackTable)
        assertEquals("1/3/2", header?.audioConfig)

        // AC-3 audio (stream type 6): no ADTS evidence exists, so the
        // probe stops at the first prefix instead of reading on.
        class CountingStream(bytes: ByteArray) : ByteArrayInputStream(bytes) {
            var consumed = 0
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                val count = super.read(b, off, len)
                if (count > 0) consumed += count
                return count
            }
        }
        val stream = CountingStream(assemble(pat, pmt(6), video, *Array(600) { nullPacket }))
        val ac3Header = TsVideoHeader.readFrom(stream)
        assertNotNull(ac3Header)
        assertEquals("27:256,6:257", ac3Header?.trackTable)
        assertNull(ac3Header?.audioConfig)
        assertTrue(stream.consumed <= 48 * 1_024)
    }

    @Test fun fmp4MapThreeWayComparisonConfirms() {
        fun fmp4(map: String, stem: String, count: Int) =
            "#EXT-X-MAP:URI=\"$map\"\n" + (0 until count).joinToString("\n") { "#EXTINF:4,\n$stem$it.m4s" }
        val playlist = vod(fmp4("init.mp4", "main", 2), fmp4("ad-init.mp4", "clip", 3), fmp4("init.mp4", "finish", 2))
        val candidate = HlsMidroll.candidates(base, playlist).single()
        assertTrue(candidate.confirmedByPlaylist)
        assertEquals(8_000L, candidate.startMs)
        // Same MAP throughout: no MAP confirmation (weak probe candidate only).
        val sameMap = vod(fmp4("init.mp4", "main", 2), fmp4("init.mp4", "clip", 3), fmp4("init.mp4", "finish", 2))
        assertTrue(HlsMidroll.candidates(base, sameMap).none { it.confirmedByPlaylist })
        // MAP differing only by signed query token is the same init segment.
        val queryOnly = vod(
            fmp4("init.mp4?token=a", "main", 2),
            fmp4("init.mp4?token=b", "clip", 3),
            fmp4("init.mp4?token=c", "finish", 2),
        )
        assertTrue(HlsMidroll.candidates(base, queryOnly).none { it.confirmedByPlaylist })
        // Playlist-level signals still work on fMP4 (explicit marker).
        val marked = "#EXTM3U\n" + fmp4("init.mp4", "main", 2) +
            "\n#EXT-X-CUE-OUT:12\n" + fmp4("init.mp4", "clip", 3) +
            "\n#EXT-X-CUE-IN\n" + fmp4("init.mp4", "finish", 2) + "\n#EXT-X-ENDLIST\n"
        assertTrue(HlsMidroll.candidates(base, marked).single().confirmedByPlaylist)
    }

    @Test fun fmp4WithSeparateAudioRenditionIsGatedOff() {
        fun fmp4(map: String, stem: String, count: Int) =
            "#EXT-X-MAP:URI=\"$map\"\n" + (0 until count).joinToString("\n") { "#EXTINF:4,\n$stem$it.m4s" }
        val playlist = "#EXTM3U\n#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"a\",NAME=\"audio\",URI=\"audio.m3u8\"\n" +
            listOf(fmp4("init.mp4", "main", 2), fmp4("ad-init.mp4", "clip", 3), fmp4("init.mp4", "finish", 2))
                .joinToString("\n#EXT-X-DISCONTINUITY\n") + "\n#EXT-X-ENDLIST\n"
        assertTrue(HlsMidroll.candidates(base, playlist).isEmpty())
    }

    private fun parts(stem: String, count: Int): String =
        (0 until count).joinToString("\n") { "#EXTINF:4,\n$stem$it.ts" }

    private fun vod(vararg groups: String): String =
        "#EXTM3U\n" + groups.joinToString("\n#EXT-X-DISCONTINUITY\n") + "\n#EXT-X-ENDLIST\n"
}
