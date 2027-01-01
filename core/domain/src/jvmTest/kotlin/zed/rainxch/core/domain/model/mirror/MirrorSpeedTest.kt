package zed.rainxch.core.domain.model.mirror

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MirrorSpeedTest {
    private fun mirror(id: String) =
        MirrorConfig(
            id = id,
            name = id,
            urlTemplate = "https://$id.example/{url}",
            type = MirrorType.COMMUNITY,
            status = MirrorStatus.OK,
            latencyMs = null,
            lastCheckedAt = null,
        )

    @Test
    fun ranking_uses_fresh_speed_for_current_network_only() {
        val mirrors = listOf(mirror("direct"), mirror("a"), mirror("b"), mirror("c"))
        val now = 1_000_000_000L
        val records =
            listOf(
                MirrorSpeedRecord("a", NetworkKind.WIFI, 1_000_000, now),
                MirrorSpeedRecord("b", NetworkKind.WIFI, 5_000_000, now),
                MirrorSpeedRecord("c", NetworkKind.MOBILE, 9_000_000, now),
            )
        val ranked = rankMirrorsBySpeed(mirrors, records, NetworkKind.WIFI, now)
        assertEquals(listOf("b", "a", "c"), ranked.map { it.id })
    }

    @Test
    fun stale_records_rank_below_fresh() {
        val mirrors = listOf(mirror("a"), mirror("b"))
        val now = 1_000_000_000L
        val records =
            listOf(
                MirrorSpeedRecord("a", NetworkKind.WIFI, 9_000_000, now - MIRROR_SPEED_TTL_MS - 1),
                MirrorSpeedRecord("b", NetworkKind.WIFI, 1_000_000, now),
            )
        assertEquals(
            listOf("b", "a"),
            rankMirrorsBySpeed(mirrors, records, NetworkKind.WIFI, now).map { it.id },
        )
    }

    @Test
    fun line_health_fires_on_no_progress_and_no_first_byte() {
        // Resume: first progress is retained bytes. Cold connections get
        // the first-byte window before no-progress judging, so a healthy
        // direct line is not switched to a mirror seconds after resume.
        val detector = LineHealthDetector(startedAtMs = 0, canSwitch = true)
        assertFalse(detector.onProgress(100_000, 1_000))
        assertFalse(detector.onProgress(100_000, 5_000))
        assertFalse(detector.onProgress(100_000, 7_500))
        assertTrue(detector.onProgress(100_000, 10_500))

        // A line that moved bytes gets the full ramp-up dwell first.
        val moved = LineHealthDetector(startedAtMs = 0, canSwitch = true)
        assertFalse(moved.onProgress(100_000, 1_000))
        assertFalse(moved.onProgress(200_000, 2_000))
        assertFalse(moved.onProgress(200_000, 10_000))
        assertFalse(moved.onProgress(200_000, 24_000))
        assertTrue(moved.onProgress(200_000, 26_000))

        val noByte = LineHealthDetector(startedAtMs = 0, canSwitch = true)
        assertFalse(noByte.onProgress(0, 9_000))
        assertTrue(noByte.onProgress(0, 10_500))
    }

    @Test
    fun line_health_fires_on_sustained_slow_speed() {
        val detector =
            LineHealthDetector(startedAtMs = 0, canSwitch = true, totalBytes = 80_000_000)
        var bytes = 0L
        var firedAt = -1L
        for (second in 1..40) {
            bytes += 10_000L
            if (detector.onProgress(bytes, second * 1_000L)) {
                firedAt = second * 1_000L
                break
            }
        }
        assertTrue(firedAt in 25_000..32_000, "slow line switches after dwell, firedAt=$firedAt")
    }

    @Test
    fun line_health_never_fires_without_alternative_or_when_fast() {
        val last = LineHealthDetector(startedAtMs = 0, canSwitch = false)
        assertFalse(last.onProgress(0, 60_000))

        val fast =
            LineHealthDetector(startedAtMs = 0, canSwitch = true, totalBytes = 80_000_000)
        var bytes = 0L
        repeat(20) { second ->
            bytes += 2_000_000L
            assertFalse(fast.onProgress(bytes, (second + 1) * 1_000L))
        }
    }

    @Test
    fun eta_is_capped_and_formatted_in_hours() {
        val tracker = DownloadSpeedTracker()
        tracker.onProgress(0, 80_000_000, 0)
        val (_, eta) = tracker.onProgress(425, 80_000_000, 1_000)
        assertEquals(null, eta)
        assertEquals("2h 5m", formatEtaSeconds(7_500))
        assertEquals("8m 23s", formatEtaSeconds(503))
        assertEquals("45s", formatEtaSeconds(45))
    }

    @Test
    fun speed_tracker_reports_speed_and_eta() {
        val tracker = DownloadSpeedTracker()
        tracker.onProgress(0, 10_000_000, 0)
        val (speed, eta) = tracker.onProgress(1_000_000, 10_000_000, 1_000)
        assertEquals(1_000_000L, speed)
        assertEquals(9L, eta)
    }

    @Test
    fun segments_cover_whole_file_without_gaps() {
        val segments = planSegments(40L * 1024 * 1024, parts = 4)
        assertEquals(4, segments.size)
        assertEquals(0L, segments.first().start)
        assertEquals(40L * 1024 * 1024 - 1, segments.last().endInclusive)
        segments.zipWithNext().forEach { (a, b) -> assertEquals(a.endInclusive + 1, b.start) }
        assertTrue(planSegments(1024, parts = 4).isEmpty())
    }

    @Test
    fun later_round_grace_keeps_slow_but_moving_line() {
        // 30KB/s trips the round-one 50KB/s floor but must survive the
        // later-round 20KB/s floor with its longer grace period.
        val detector =
            LineHealthDetector(
                startedAtMs = 0,
                canSwitch = true,
                totalBytes = 80_000_000,
                slowGraceMs = 20_000L,
                slowFloorBytesPerSecond = 20L * 1024,
            )
        var bytes = 3_000_000L
        repeat(30) { second ->
            bytes += 30L * 1024
            assertFalse(detector.onProgress(bytes, (second + 1) * 1_000L))
        }
    }

    @Test
    fun segment_urls_spread_across_mirrors() {
        val urls = listOf("a", "b", "c")
        assertEquals(listOf("a", "b"), assignSegmentUrls(2, urls))
        assertEquals(listOf("a", "b", "c", "a"), assignSegmentUrls(4, urls))
        assertEquals(emptyList(), assignSegmentUrls(2, emptyList()))
        assertEquals(emptyList(), assignSegmentUrls(0, urls))
    }

    @Test
    fun failed_segment_rotates_to_next_mirror() {
        val urls = listOf("a", "b", "c")
        assertEquals(listOf("a", "b", "c"), segmentUrlRotation(0, urls))
        assertEquals(listOf("b", "c", "a"), segmentUrlRotation(1, urls))
        assertEquals(listOf("c", "a", "b"), segmentUrlRotation(5, urls))
        assertEquals(emptyList(), segmentUrlRotation(0, emptyList()))
    }

    @Test
    fun auto_order_vpn_puts_direct_first_direct_network_puts_mirrors_first() {
        val now = 1_000_000_000L
        val mirrors = listOf("a", "b")
        assertEquals(
            listOf("direct", "a", "b"),
            orderAutoLineIds(mirrors, emptyList(), NetworkKind.WIFI_VPN, now),
        )
        assertEquals(
            listOf("a", "b", "direct"),
            orderAutoLineIds(mirrors, emptyList(), NetworkKind.WIFI, now),
        )
    }

    @Test
    fun auto_order_vpn_direct_proven_slow_falls_back_to_mirrors() {
        val now = 1_000_000_000L
        val records =
            listOf(
                MirrorSpeedRecord("direct", NetworkKind.WIFI_VPN, 20_000, now),
                MirrorSpeedRecord("a", NetworkKind.WIFI_VPN, 500_000, now),
                // Direct-network records must not pollute VPN ordering.
                MirrorSpeedRecord("direct", NetworkKind.WIFI, 9_000_000, now),
            )
        assertEquals(
            listOf("a", "b", "direct"),
            orderAutoLineIds(listOf("a", "b"), records, NetworkKind.WIFI_VPN, now),
        )
        // Fast fresh direct on VPN stays first even if a mirror measured faster.
        val fastDirect =
            listOf(
                MirrorSpeedRecord("direct", NetworkKind.WIFI_VPN, 2_000_000, now),
                MirrorSpeedRecord("a", NetworkKind.WIFI_VPN, 5_000_000, now),
            )
        assertEquals(
            listOf("direct", "a", "b"),
            orderAutoLineIds(listOf("a", "b"), fastDirect, NetworkKind.WIFI_VPN, now),
        )
    }

    @Test
    fun pre_measure_only_when_no_fresh_record_and_not_on_vpn() {
        val big = 50L * 1024 * 1024
        assertTrue(shouldPreMeasure(big, raceMode = true, hasFreshUsable = false, NetworkKind.WIFI))
        assertFalse(shouldPreMeasure(big, raceMode = true, hasFreshUsable = true, NetworkKind.WIFI))
        assertFalse(shouldPreMeasure(big, raceMode = true, hasFreshUsable = false, NetworkKind.WIFI_VPN))
        assertFalse(shouldPreMeasure(big, raceMode = false, hasFreshUsable = false, NetworkKind.WIFI))
        assertFalse(shouldPreMeasure(1024, raceMode = true, hasFreshUsable = false, NetworkKind.WIFI))
    }

    @Test
    fun resumed_tail_does_not_overwrite_line_speed_record() {
        // Fresh download records normally, dead line records too.
        assertTrue(shouldRecordActualSpeed(0, 5_000_000, 10_000))
        assertTrue(shouldRecordActualSpeed(40_000_000, 40_000_000, 10_000))
        // Resumed tail moving little over cold-start seconds is skipped.
        assertFalse(shouldRecordActualSpeed(40_000_000, 40_500_000, 10_000))
        // Resumed download moving plenty still records.
        assertTrue(shouldRecordActualSpeed(40_000_000, 45_000_000, 10_000))
        // Too short to judge either way.
        assertFalse(shouldRecordActualSpeed(0, 5_000_000, 1_000))
    }
}
