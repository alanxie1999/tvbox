package com.tvbox.app.domain

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.URI
import java.security.MessageDigest
import kotlin.math.abs
import kotlin.math.roundToLong

internal data class MidrollSegment(
    val uri: URI,
    val durationUs: Long,
    val encrypted: Boolean,
    val keyMethod: String? = null,
    /** EXT-X-MAP init segment (query stripped) for fMP4; null for TS. */
    val initMap: String? = null,
) {
    /** Encryption category for mismatch checks; KEY URI rotation keeps it. */
    val encryptionCategory: String get() = if (encrypted) keyMethod ?: "ENCRYPTED" else "NONE"
}

internal data class MidrollCandidate(
    val startUs: Long,
    val endUs: Long,
    val before: MidrollSegment?,
    val segments: List<MidrollSegment>,
    val after: MidrollSegment?,
    val confirmedByPlaylist: Boolean,
) {
    val startMs get() = (startUs + 999) / 1_000
    val endMs get() = (endUs + 999) / 1_000

    fun confirmsWith(header: (MidrollSegment) -> HlsVideoHeader?): Boolean {
        // Head candidates have no preceding programme segment and are only
        // ever playlist-confirmed, so the probe never applies to them.
        val beforeSegment = before ?: return false
        val afterSegment = after ?: return false
        val beforeHeader = header(beforeSegment) ?: return false
        val afterHeader = header(afterSegment) ?: return false
        if (!beforeHeader.sameEncoding(afterHeader)) return false
        if (!beforeHeader.follows(afterHeader, beforeSegment.durationUs)) return false
        val first = header(segments.first()) ?: return false
        val firstPts = first.pts90k
        // The programme resumes seamlessly after the group, so the group is foreign
        // content if either its encoding differs or its PTS restarts near zero.
        val differentEncoding = !first.sameEncoding(beforeHeader)
        val ptsReset = firstPts <= 900_000 && beforeHeader.pts90k - firstPts >= 900_000
        // PMT track table + AAC config three-way comparison: the candidate
        // differs from the programme on BOTH signals while the programme
        // before/after agrees on both. Either signal alone never confirms
        // (a legitimate recap/encoder restart often changes only one).
        val trackTableMismatch = beforeHeader.trackTable.isNotEmpty() &&
            beforeHeader.trackTable == afterHeader.trackTable &&
            first.trackTable.isNotEmpty() && first.trackTable != beforeHeader.trackTable
        val audioMismatch = beforeHeader.audioConfig != null &&
            beforeHeader.audioConfig == afterHeader.audioConfig &&
            first.audioConfig != null && first.audioConfig != beforeHeader.audioConfig
        val pmtAudioMismatch = trackTableMismatch && audioMismatch
        if (!differentEncoding && !ptsReset && !pmtAudioMismatch) return false
        var previous = first
        for ((index, segment) in segments.withIndex()) {
            if (index == 0) continue
            val current = header(segment) ?: return false
            if (!current.sameEncoding(first) || !previous.follows(current, segments[index - 1].durationUs)) {
                return false
            }
            // A group confirmed only by PMT+AAC must be internally uniform;
            // a mixed group is programme material, not one inserted clip.
            if (pmtAudioMismatch && !differentEncoding && !ptsReset &&
                (current.trackTable != first.trackTable || current.audioConfig != first.audioConfig)
            ) return false
            previous = current
        }
        return true
    }
}

internal object HlsMidroll {
    private const val MIN_AD_US = 8_000_000L
    private const val MAX_AD_US = 35_000_000L
    // Strong playlist signals (explicit/injected marker, repeated group,
    // separate directory, verified fingerprint) may confirm a wider range;
    // a lone TS-probe signal stays within MIN_AD_US..MAX_AD_US, 2..12 segments.
    private const val MIN_STRONG_AD_US = 4_000_000L
    private const val MAX_STRONG_AD_US = 60_000_000L
    private const val MAX_STRONG_SEGMENTS = 30
    // Explicit CUE/SCTE-35 markers are authoritative, so they may span longer.
    private const val MAX_EXPLICIT_AD_US = 120_000_000L
    // Dense-discontinuity playlists (a discontinuity every ~20s, all in one
    // directory) yield ~100 weak probe candidates; probing each costs several
    // range requests per group. Cap weak candidates per playlist and sample
    // them evenly; playlist-confirmed candidates are never capped.
    private const val MAX_WEAK_PROBE_CANDIDATES = 16
    private val injectMarker = Regex("""#\s*ppvod-ad-injected\s+v1""", RegexOption.IGNORE_CASE)
    private val methodPattern = Regex("""(?:^|,)METHOD=([^,]+)""")
    // Ordered segment URLs and durations of ad-only clips confirmed from decoded frames.
    private val verifiedClips = setOf(
        "d1b443c9eb1ae9a9f88f10b5664c5bd2155c80ecaeb2a63d48cf8a6deafbe094", // Modu
        "9ad8713c71fb4b65efdbb2db1631aa06c1fe371feb286f71a77f813dd15f9391", // Aiqiyi source
    )

    private data class Group(
        val startUs: Long,
        val endUs: Long,
        val explicitlyMarked: Boolean,
        val contMarked: Boolean,
        val segments: List<MidrollSegment>,
    )

    /** A segment range declared by CUE-OUT/CUE-IN or SCTE35-OUT/IN markers. */
    private data class ExplicitRange(
        val startIndex: Int,
        val endIndex: Int, // exclusive; -1 until closed
        val plannedDurationUs: Long?,
    )

    fun candidates(base: URI, playlist: String): List<MidrollCandidate> {
        val lines = playlist.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        if (lines.firstOrNull()?.removePrefix("\uFEFF") != "#EXTM3U" || lines.lastOrNull() != "#EXT-X-ENDLIST") {
            return emptyList()
        }
        if (lines.any {
                it.startsWith("#EXT-X-STREAM-INF:") ||
                    it.startsWith("#EXT-X-BYTERANGE:") || it.startsWith("#EXT-X-GAP") ||
                    it.startsWith("#EXT-X-SKIP:") || it.startsWith("#EXT-X-PART:")
            }) return emptyList()
        // fMP4 (EXT-X-MAP) no longer bails the whole playlist: playlist-level
        // signals work as usual and MAP comparison confirms. But with a
        // separate audio rendition, deleting segments from the video list
        // alone would desync audio, so fMP4 skipping stays gated off there.
        // (The player layer already only observes single-rendition streams.)
        val hasMap = lines.any { it.startsWith("#EXT-X-MAP:") }
        if (hasMap && lines.any {
                it.startsWith("#EXT-X-MEDIA:") && it.contains("TYPE=AUDIO")
            }) return emptyList()

        val groups = mutableListOf<Group>()
        val allSegments = mutableListOf<MidrollSegment>()
        val segmentStartUs = mutableListOf<Long>()
        var segments = mutableListOf<MidrollSegment>()
        var startUs = 0L
        var endUs = 0L
        var segmentDurationUs: Long? = null
        var keyMethod: String? = null
        var initMap: String? = null
        var marked = false
        var contMarked = false
        var markerBeforeBoundary = false
        var nextSegmentCont = false

        // Explicit ad-marker state. Markers apply to the next segment added.
        val explicitRanges = mutableListOf<ExplicitRange>()
        var openRange: ExplicitRange? = null
        val seenOutIds = mutableSetOf<String>()
        val seenInIds = mutableSetOf<String>()

        fun finishGroup() {
            if (segments.isEmpty()) return
            groups += Group(startUs, endUs, marked, contMarked, segments)
            startUs = endUs
            marked = false
            contMarked = false
            segments = mutableListOf()
        }

        fun openExplicit(plannedDurationUs: Long?) {
            if (openRange != null) return // nested/duplicate start: keep the first
            openRange = ExplicitRange(allSegments.size, -1, plannedDurationUs)
        }

        fun closeExplicit() {
            val range = openRange ?: return
            openRange = null
            explicitRanges += range.copy(endIndex = allSegments.size)
        }

        for (line in lines.drop(1)) {
            when {
                line == "#EXT-X-DISCONTINUITY" -> {
                    finishGroup()
                    if (markerBeforeBoundary) marked = true
                    markerBeforeBoundary = false
                }
                injectMarker.matches(line) -> {
                    if (segments.isEmpty() && segmentDurationUs == null) marked = true
                    else if (segmentDurationUs == null) markerBeforeBoundary = true
                }
                line.startsWith("#EXT-X-CUE-OUT-CONT") -> nextSegmentCont = true
                line.startsWith("#EXT-X-CUE-OUT") -> {
                    if (!line.isEabn()) openExplicit(line.cueDurationUs())
                }
                line.startsWith("#EXT-X-CUE-IN") -> closeExplicit()
                line.startsWith("#EXT-X-DATERANGE:") -> {
                    // Only SCTE35-OUT/IN ranges are ads; other DATERANGE
                    // metadata (programme boundaries etc.) is ignored, as are
                    // EABN early notifications. IDs dedupe repeated markers.
                    val id = line.attribute("ID")
                    when {
                        line.isEabn() -> Unit
                        line.contains("SCTE35-OUT") -> {
                            if (id == null || seenOutIds.add(id)) {
                                openExplicit(
                                    line.attributeSecondsUs("PLANNED-DURATION")
                                        ?: line.attributeSecondsUs("DURATION"),
                                )
                            }
                        }
                        line.contains("SCTE35-IN") -> {
                            if (id == null || seenInIds.add(id)) closeExplicit()
                        }
                    }
                }
                line.startsWith("#EXT-X-MAP:") -> {
                    val mapUri = line.attribute("URI")
                    initMap = mapUri?.let {
                        runCatching { base.resolve(it).withoutQuery() }.getOrNull()
                    }
                }
                line.startsWith("#EXT-X-KEY:") -> {
                    keyMethod = methodPattern.find(line.substringAfter(':'))?.groupValues?.get(1)
                        ?.trim()?.uppercase()
                }
                line.startsWith("#EXTINF:") -> {
                    val seconds = line.substringAfter(':').substringBefore(',').toDoubleOrNull() ?: return emptyList()
                    if (!seconds.isFinite() || seconds <= 0 || seconds > 86_400) return emptyList()
                    segmentDurationUs = (seconds * 1_000_000).roundToLong()
                }
                !line.startsWith('#') -> {
                    val durationUs = segmentDurationUs ?: return emptyList()
                    val uri = runCatching { base.resolve(line) }.getOrNull() ?: return emptyList()
                    if (uri.scheme?.lowercase() !in setOf("http", "https") || uri.host == null) return emptyList()
                    val segment = MidrollSegment(uri, durationUs, keyMethod != null && keyMethod != "NONE", keyMethod, initMap)
                    segments += segment
                    allSegments += segment
                    segmentStartUs += endUs
                    if (nextSegmentCont) {
                        contMarked = true
                        nextSegmentCont = false
                    }
                    endUs += durationUs
                    segmentDurationUs = null
                    markerBeforeBoundary = false
                }
            }
        }
        finishGroup()
        // An unclosed explicit range ends by its planned duration (capped by
        // the explicit maximum); without one it is not trustworthy.
        openRange?.let { range ->
            val planned = range.plannedDurationUs
            if (planned != null && planned > 0) {
                var accumulated = 0L
                var endIndex = range.startIndex
                while (endIndex < allSegments.size && accumulated < planned) {
                    accumulated += allSegments[endIndex].durationUs
                    endIndex++
                }
                explicitRanges += range.copy(endIndex = endIndex)
            }
        }
        if (segmentDurationUs != null) return emptyList()

        val explicitCandidates = explicitRanges.mapNotNull { range ->
            // Explicitly marked head ranges are skipped; tail ranges are not
            // (nothing to resume into, and end credits must not be eaten).
            if (range.endIndex >= allSegments.size) return@mapNotNull null
            if (range.endIndex <= range.startIndex) return@mapNotNull null
            val rangeSegments = allSegments.subList(range.startIndex, range.endIndex)
            val rangeStartUs = segmentStartUs[range.startIndex]
            val rangeEndUs = segmentStartUs[range.endIndex]
            if (rangeEndUs - rangeStartUs > MAX_EXPLICIT_AD_US) return@mapNotNull null
            MidrollCandidate(
                rangeStartUs, rangeEndUs,
                before = allSegments.getOrNull(range.startIndex - 1),
                segments = rangeSegments.toList(),
                after = allSegments[range.endIndex],
                confirmedByPlaylist = true,
            )
        }

        if (groups.size < 3) return explicitCandidates

        fun exactKey(group: Group) = group.segments.map { it.uri to it.durationUs }
        fun strippedKey(group: Group) = group.segments.map { it.uri.withoutQuery() to it.durationUs }
        val repeatedExact = groups.groupingBy(::exactKey).eachCount()
        val repeatedStripped = groups.groupingBy(::strippedKey).eachCount()
        fun isRepeated(group: Group): Boolean {
            if ((repeatedExact[exactKey(group)] ?: 0) > 1) return true
            if ((repeatedStripped[strippedKey(group)] ?: 0) <= 1) return false
            // Query-stripped repeats recognise signed-token ad clips, but a
            // programme served as same-name segments differing only by query
            // (seg.ts?id=1, seg.ts?id=2, ...) would also "repeat". Guard:
            // stripped URIs inside the group must all be distinct, so such
            // programme groups never confirm this way.
            val stripped = group.segments.map { it.uri.withoutQuery() }
            return stripped.distinct().size == stripped.size
        }

        val groupCandidates = groups.mapIndexedNotNull { index, group ->
            val after = groups.getOrNull(index + 1)?.segments?.first() ?: return@mapIndexedNotNull null
            val before = groups.getOrNull(index - 1)?.segments?.last()
            val isHead = index == 0
            // A whole segment group never repeats verbatim inside one programme, and a
            // short mid-programme group served entirely from a directory (or host) that
            // neither neighbour uses is an inserted clip. Either signal confirms alone.
            val repeatedGroup = isRepeated(group)
            val neighbourDirectories = setOfNotNull(before?.uri?.directory(), after.uri.directory())
            val groupDirectories = group.segments.map { it.uri.directory() }.toSet()
            // Guard against confirming a short programme chunk sandwiched between two
            // inserted clips: its directory is the programme's own (seen at the playlist
            // head/tail), and repeated neighbours are insertions, not programme.
            val programmeDirectories = if (isHead) {
                setOf(groups.last().segments.last().uri.directory())
            } else {
                setOf(
                    groups.first().segments.first().uri.directory(),
                    groups.last().segments.last().uri.directory(),
                )
            }
            val neighboursRepeated = !isHead && listOf(index - 1, index + 1).all { neighbour ->
                isRepeated(groups[neighbour])
            }
            // Head groups need more than a different directory: a programme
            // may legitimately start in one directory and end in another.
            // Require at least two later groups sharing one programme
            // directory that the head group does not use.
            val headSeparateDirectory = isHead && groupDirectories.size == 1 && run {
                val laterDirectories = groups.drop(1).filter { !isRepeated(it) }.map { later ->
                    later.segments.map { it.uri.directory() }.toSet()
                }.filter { it.size == 1 }.map { it.single() }
                val sharedProgrammeDirectory = laterDirectories.groupingBy { it }.eachCount()
                    .entries.firstOrNull { it.value >= 2 }?.key
                sharedProgrammeDirectory != null &&
                    groupDirectories.single() != sharedProgrammeDirectory
            }
            val separateDirectory = if (isHead) headSeparateDirectory else {
                groupDirectories.size == 1 && !neighboursRepeated &&
                    groupDirectories.single() !in neighbourDirectories &&
                    groupDirectories.single() !in programmeDirectories
            }
            // Encryption mismatch: the whole group uses one encryption
            // category (e.g. clear) while the programme on both sides uses
            // another (e.g. AES-128). KEY URI rotation keeps the category,
            // and a programme-side method change makes the neighbours
            // disagree, so neither confirms. For the head group the
            // following programme majority must agree with the next group.
            val groupCategories = group.segments.map { it.encryptionCategory }.toSet()
            // A programme chunk between two inserted clips also mismatches
            // its neighbours; never confirm a group in the programme's own
            // directory or sandwiched between repeated (inserted) groups.
            // Head only: a mid-programme same-directory mismatch is exactly
            // the inserted-clear-clip case and must still confirm.
            val inProgrammeDirectory = isHead && groupDirectories.size == 1 &&
                groupDirectories.single() in programmeDirectories
            val encryptionMismatch = if (groupCategories.size != 1 || inProgrammeDirectory ||
                neighboursRepeated
            ) {
                false
            } else if (before != null) {
                before.encryptionCategory == after.encryptionCategory &&
                    groupCategories.single() != before.encryptionCategory
            } else {
                // Head: at least two later groups must share the following
                // group's category (the programme mainstream).
                val laterGroupsWithAfterCategory = groups.drop(1).count { later ->
                    later.segments.all { it.encryptionCategory == after.encryptionCategory }
                }
                groupCategories.single() != after.encryptionCategory &&
                    laterGroupsWithAfterCategory >= 2
            }
            // fMP4 MAP three-way comparison (query stripped): the group's
            // init segment differs from the programme on both sides while
            // the programme agrees with itself. Guards mirror directory
            // separation: never the programme's own (head/tail) MAP, never
            // a programme chunk sandwiched between repeated insertions.
            // Head groups need at least two later groups sharing the
            // following programme MAP.
            val groupMaps = group.segments.map { it.initMap }.toSet()
            val programmeMaps = setOfNotNull(
                groups.first().segments.first().initMap,
                groups.last().segments.last().initMap,
            )
            val mapMismatch = if (groupMaps.size != 1 || groupMaps.single() == null ||
                neighboursRepeated || groupMaps.single() in programmeMaps
            ) {
                false
            } else if (before != null) {
                before.initMap != null && before.initMap == after.initMap &&
                    groupMaps.single() != before.initMap
            } else {
                val laterWithAfterMap = groups.drop(1).count { later ->
                    after.initMap != null && later.segments.all { it.initMap == after.initMap }
                }
                after.initMap != null && groupMaps.single() != after.initMap &&
                    laterWithAfterMap >= 2
            }
            val confirmedByPlaylist = repeatedGroup || separateDirectory || group.explicitlyMarked ||
                group.contMarked || encryptionMismatch || mapMismatch ||
                (group.segments.none { it.encrypted } && group.segments.clipFingerprint() in verifiedClips)
            val durationUs = group.endUs - group.startUs
            val inRange = if (confirmedByPlaylist) {
                group.segments.size in 1..MAX_STRONG_SEGMENTS &&
                    durationUs in MIN_STRONG_AD_US..MAX_STRONG_AD_US
            } else {
                group.segments.size in 2..12 && durationUs in MIN_AD_US..MAX_AD_US
            }
            if (!inRange) return@mapIndexedNotNull null
            // Head groups skip only on a strong playlist signal; a weak or
            // absent signal never eats the programme opening/title segment.
            if (isHead && !confirmedByPlaylist) return@mapIndexedNotNull null
            if (!confirmedByPlaylist && (before?.encrypted == true || after.encrypted || group.segments.any { it.encrypted })) {
                return@mapIndexedNotNull null
            }
            MidrollCandidate(group.startUs, group.endUs, before, group.segments, after, confirmedByPlaylist)
        }

        // Explicit ranges win over overlapping group candidates so the same
        // ad is never scheduled twice.
        val merged = (explicitCandidates + groupCandidates)
            .sortedWith(compareBy({ it.startUs }, { !it.confirmedByPlaylist }))
        val kept = mutableListOf<MidrollCandidate>()
        for (candidate in merged) {
            if (kept.any { candidate.startUs < it.endUs && it.startUs < candidate.endUs }) continue
            kept += candidate
        }
        val weak = kept.filter { !it.confirmedByPlaylist }
        if (weak.size <= MAX_WEAK_PROBE_CANDIDATES) return kept
        val sampled = (0 until MAX_WEAK_PROBE_CANDIDATES)
            .map { weak[it * (weak.size - 1) / (MAX_WEAK_PROBE_CANDIDATES - 1)] }.toSet()
        return kept.filter { it.confirmedByPlaylist || it in sampled }
    }

    private fun String.isEabn(): Boolean =
        contains("X-TYPE=\"EABN\"") || contains("X-TYPE=EABN")

    /** CUE-OUT duration in both `:30` and `:DURATION=30` spellings. */
    private fun String.cueDurationUs(): Long? {
        val tail = substringAfter("#EXT-X-CUE-OUT").trimStart(':')
        val seconds = tail.substringBefore(',').toDoubleOrNull()
            ?: attributeSeconds("DURATION")
        return seconds?.takeIf { it.isFinite() && it > 0 }
            ?.let { (it * 1_000_000).roundToLong() }
    }

    private fun String.attribute(name: String): String? =
        Regex("""(?:^|[:,])$name="?([^",]+)"?""").find(this)?.groupValues?.get(1)

    private fun String.attributeSeconds(name: String): Double? =
        attribute(name)?.toDoubleOrNull()

    private fun String.attributeSecondsUs(name: String): Long? =
        attributeSeconds(name)?.takeIf { it.isFinite() && it > 0 }
            ?.let { (it * 1_000_000).roundToLong() }

    private fun URI.withoutQuery(): String =
        URI(scheme, userInfo, host, port, path, null, null).normalize().toString()

    private fun URI.directory(): String = resolve(".").normalize().toString()

    private fun List<MidrollSegment>.clipFingerprint(): String {
        val bytes = joinToString(separator = "") { "${it.uri.normalize().toASCIIString()}|${it.durationUs}\n" }
            .toByteArray(Charsets.UTF_8)
        return MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    }
}

internal data class HlsVideoHeader(
    val pts90k: Long,
    val sps: String,
    val pps: String,
    /** PMT track table "streamType:pid,..." sorted; empty when unread. */
    val trackTable: String = "",
    /** AAC ADTS config "profile/sampleRateIndex/channels"; null when unread. */
    val audioConfig: String? = null,
) {
    fun sameEncoding(other: HlsVideoHeader): Boolean = sps == other.sps && pps == other.pps

    fun follows(next: HlsVideoHeader, durationUs: Long): Boolean =
        abs(next.pts90k - pts90k - durationUs * 90 / 1_000) <= 9_000
}

internal object TsVideoHeader {
    const val MAX_PREFIX_BYTES = 256 * 1_024
    private const val PACKET_SIZE = 188

    fun readFrom(stream: InputStream): HlsVideoHeader? {
        val buffer = ByteArray(8_192)
        val prefix = ByteArrayOutputStream()
        for (limit in intArrayOf(48 * 1_024, 128 * 1_024, MAX_PREFIX_BYTES)) {
            while (prefix.size() < limit) {
                val count = stream.read(buffer, 0, minOf(buffer.size, limit - prefix.size()))
                if (count <= 0) return read(prefix.toByteArray())
                prefix.write(buffer, 0, count)
            }
            val header = read(prefix.toByteArray()) ?: continue
            // SPS/PPS alone is not enough to stop: PAT/PMT repeat roughly
            // every 100 ms of stream time and audio PES packets interleave
            // with video by timestamp, so on a high-bitrate segment the
            // first audio PES (or even the tables) can sit past 48 KB,
            // behind a large keyframe PES. Returning early there silently
            // starves the PMT+AAC confirmation signal of its audio half.
            // Keep reading within the same prefix budget until the
            // evidence is complete; a PMT without an ADTS AAC track
            // (stream type 15) can never complete it, so stop at once.
            if (header.evidenceComplete() || limit == MAX_PREFIX_BYTES) return header
        }
        return null
    }

    private fun HlsVideoHeader.evidenceComplete(): Boolean {
        if (trackTable.isEmpty()) return false
        val hasAdtsAac = trackTable.split(',').any { it.startsWith("15:") }
        return !hasAdtsAac || audioConfig != null
    }

    fun read(bytes: ByteArray): HlsVideoHeader? {
        val start = (0 until minOf(32 * 1_024, bytes.size - PACKET_SIZE * 2)).firstOrNull {
            bytes[it].u() == 0x47 && bytes[it + PACKET_SIZE].u() == 0x47 &&
                bytes[it + PACKET_SIZE * 2].u() == 0x47
        } ?: return null
        val video = ByteArrayOutputStream()
        var videoPid = -1
        var pts = 0L
        var pmtPid = -1
        var trackTable = ""
        var audioConfig: String? = null
        for (packet in start..bytes.size - PACKET_SIZE step PACKET_SIZE) {
            val limit = packet + PACKET_SIZE
            if (bytes[packet].u() != 0x47) return null
            val flags = bytes[packet + 3].u()
            if (flags and 0xc0 != 0) continue
            if (flags and 0x10 == 0) continue
            var payload = packet + 4
            if (flags and 0x20 != 0) payload += 1 + bytes[payload].u()
            if (payload >= limit) continue
            val pid = ((bytes[packet + 1].u() and 31) shl 8) or bytes[packet + 2].u()
            val beginsPes = bytes[packet + 1].u() and 0x40 != 0
            // PAT/PMT/AAC evidence for the PMT+AAC confirmation signal.
            if (beginsPes && pid == 0 && pmtPid == -1) {
                pmtPid = parsePat(bytes, payload, limit)
            } else if (beginsPes && pid == pmtPid && trackTable.isEmpty()) {
                trackTable = parsePmt(bytes, payload, limit)
            } else if (beginsPes && audioConfig == null && payload + 9 <= limit &&
                startsNal(bytes, payload) && bytes[payload + 3].u() in 0xc0..0xdf
            ) {
                val pesPayload = payload + 9 + bytes[payload + 8].u()
                if (pesPayload < limit) audioConfig = parseAdts(bytes, pesPayload, limit)
            }
            if (videoPid == -1) {
                if (!beginsPes || payload + 14 > limit || !startsNal(bytes, payload) ||
                    bytes[payload + 3].u() !in 0xe0..0xef || bytes[payload + 7].u() and 0x80 == 0
                ) continue
                pts = timestamp(bytes, payload + 9)
                videoPid = pid
                payload += 9 + bytes[payload + 8].u()
            } else {
                if (pid != videoPid) continue
                if (beginsPes) {
                    if (payload + 9 > limit || !startsNal(bytes, payload) || bytes[payload + 3].u() !in 0xe0..0xef) {
                        break
                    }
                    payload += 9 + bytes[payload + 8].u()
                }
            }
            if (payload < limit) video.write(bytes, payload, limit - payload)
        }
        val nals = video.toByteArray()
        var previous = -1
        var sps: String? = null
        var pps: String? = null
        for (pos in 0 until nals.size - 3) {
            if (!startsNal(nals, pos)) continue
            if (previous >= 0 && previous < pos) {
                var end = pos
                while (end > previous && nals[end - 1].u() == 0) end--
                when (nals[previous].u() and 31) {
                    7 -> if (end > previous) sps = String(nals, previous, end - previous, Charsets.ISO_8859_1)
                    8 -> if (end > previous) pps = String(nals, previous, end - previous, Charsets.ISO_8859_1)
                }
                if (sps != null && pps != null) return HlsVideoHeader(pts, sps, pps, trackTable, audioConfig)
            }
            previous = pos + 3
        }
        return null
    }

    /** PAT: first programme's PMT PID, or -1. */
    private fun parsePat(bytes: ByteArray, payload: Int, limit: Int): Int {
        var pos = payload + 1 + bytes[payload].u() // pointer_field
        if (pos + 8 > limit || bytes[pos].u() != 0) return -1
        val sectionLength = ((bytes[pos + 1].u() and 0x0f) shl 8) or bytes[pos + 2].u()
        val end = minOf(limit, pos + 3 + sectionLength - 4)
        pos += 8
        while (pos + 4 <= end) {
            val program = (bytes[pos].u() shl 8) or bytes[pos + 1].u()
            val pid = ((bytes[pos + 2].u() and 0x1f) shl 8) or bytes[pos + 3].u()
            if (program != 0) return pid
            pos += 4
        }
        return -1
    }

    /** PMT: canonical "streamType:pid" list sorted, or "" when unreadable. */
    private fun parsePmt(bytes: ByteArray, payload: Int, limit: Int): String {
        var pos = payload + 1 + bytes[payload].u()
        if (pos + 12 > limit || bytes[pos].u() != 2) return ""
        val sectionLength = ((bytes[pos + 1].u() and 0x0f) shl 8) or bytes[pos + 2].u()
        val end = minOf(limit, pos + 3 + sectionLength - 4)
        val programInfoLength = ((bytes[pos + 10].u() and 0x0f) shl 8) or bytes[pos + 11].u()
        pos += 12 + programInfoLength
        val tracks = mutableListOf<String>()
        while (pos + 5 <= end) {
            val streamType = bytes[pos].u()
            val pid = ((bytes[pos + 1].u() and 0x1f) shl 8) or bytes[pos + 2].u()
            val esInfoLength = ((bytes[pos + 3].u() and 0x0f) shl 8) or bytes[pos + 4].u()
            tracks += "$streamType:$pid"
            pos += 5 + esInfoLength
        }
        return tracks.sorted().joinToString(",")
    }

    /** First ADTS header in an audio PES payload: "profile/sfIndex/channels". */
    private fun parseAdts(bytes: ByteArray, from: Int, limit: Int): String? {
        for (i in from until limit - 6) {
            if (bytes[i].u() != 0xff || bytes[i + 1].u() and 0xf6 != 0xf0) continue
            val profile = bytes[i + 2].u() shr 6
            val sfIndex = (bytes[i + 2].u() shr 2) and 0x0f
            val channels = ((bytes[i + 2].u() and 1) shl 2) or (bytes[i + 3].u() shr 6)
            val frameLength = ((bytes[i + 3].u() and 3) shl 11) or
                (bytes[i + 4].u() shl 3) or (bytes[i + 5].u() shr 5)
            if (sfIndex > 12 || channels == 0 || frameLength < 7) continue
            return "$profile/$sfIndex/$channels"
        }
        return null
    }

    private fun Byte.u(): Int = toInt() and 0xff

    private fun startsNal(bytes: ByteArray, i: Int): Boolean =
        bytes[i].u() == 0 && bytes[i + 1].u() == 0 && bytes[i + 2].u() == 1

    private fun timestamp(bytes: ByteArray, i: Int): Long =
        ((bytes[i].u().toLong() and 0x0e) shl 29) or
            (bytes[i + 1].u().toLong() shl 22) or
            ((bytes[i + 2].u().toLong() and 0xfe) shl 14) or
            (bytes[i + 3].u().toLong() shl 7) or (bytes[i + 4].u().toLong() shr 1)
}
