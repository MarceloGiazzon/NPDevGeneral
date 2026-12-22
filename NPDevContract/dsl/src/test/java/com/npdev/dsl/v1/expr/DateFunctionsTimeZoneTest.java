package com.npdev.dsl.v1.expr;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * S-3: {@code today()} and {@code isToday()} read the calendar of the app's own zone ({@code admin.timeZone}),
 * UTC when none is set. The fixed instant is 2026-12-22T01:30:00Z: still the 21st in Sao Paulo (22:30), already
 * the 22nd in UTC -- the Brazil/LatAm "tomorrow after 21:00" bug.
 */
class DateFunctionsTimeZoneTest {

    private static final Instant NIGHT_UTC = Instant.parse("2026-12-22T01:30:00Z");
    private static final ZoneId SAO_PAULO = ZoneId.of("America/Sao_Paulo");

    private static Object today(Instant now, ZoneId zone) {
        return DateFunctions.withInstant(now, () -> DateFunctions.withZone(zone, () -> DateFunctions.apply("today", List.of())));
    }

    private static Object isToday(Instant now, ZoneId zone, Object value) {
        return DateFunctions.withInstant(now, () -> DateFunctions.withZone(zone,
                () -> StdlibFunctions.apply("isToday", java.util.Collections.singletonList(value))));
    }

    @Test
    void todayIsTheDateInTheAppZoneNotInUtc() {
        assertEquals("2026-12-21", today(NIGHT_UTC, SAO_PAULO));
        assertEquals("2026-12-22", today(NIGHT_UTC, ZoneOffset.UTC));
        assertEquals("2026-12-22", today(NIGHT_UTC, ZoneId.of("Asia/Tokyo")));
        assertEquals("2026-12-22", today(Instant.parse("2026-12-21T23:30:00Z"), ZoneId.of("Asia/Tokyo")));
    }

    @Test
    void aRegionIdKeepsItsDaylightSavingRules() {
        ZoneId lisbon = ZoneId.of("Europe/Lisbon");
        assertEquals("2026-07-02", today(Instant.parse("2026-07-01T23:30:00Z"), lisbon), "summer: UTC+1");
        assertEquals("2026-01-01", today(Instant.parse("2026-01-01T23:30:00Z"), lisbon), "winter: UTC+0");
    }

    @Test
    void todayAtIsThePureRule() {
        assertEquals(LocalDate.of(2026, 12, 21), DateFunctions.todayAt(NIGHT_UTC, SAO_PAULO));
        assertEquals(LocalDate.of(2026, 12, 22), DateFunctions.todayAt(NIGHT_UTC, null), "no zone is UTC");
    }

    @Test
    void theAppZoneIsUtcUntilARuntimeSetsIt() {
        assertEquals(ZoneOffset.UTC, DateFunctions.appZone());
        try {
            DateFunctions.setAppZone(SAO_PAULO);
            assertEquals(SAO_PAULO, DateFunctions.appZone());
            assertEquals("2026-12-21", DateFunctions.withInstant(NIGHT_UTC, () -> DateFunctions.apply("today", List.of())));
        } finally {
            DateFunctions.setAppZone(null);
        }
        assertEquals(ZoneOffset.UTC, DateFunctions.appZone());
        assertEquals("2026-12-22", DateFunctions.withInstant(NIGHT_UTC, () -> DateFunctions.apply("today", List.of())));
    }

    @Test
    void aScopedZoneBeatsTheProcessZoneAndAlwaysRestores() {
        try {
            DateFunctions.setAppZone(SAO_PAULO);
            assertEquals("2026-12-22", today(NIGHT_UTC, ZoneOffset.UTC));
            assertThrows(IllegalStateException.class, () -> DateFunctions.withZone(ZoneOffset.UTC, () -> {
                throw new IllegalStateException("boom");
            }));
            assertEquals(SAO_PAULO, DateFunctions.appZone(), "the scoped zone must not outlive its body");
        } finally {
            DateFunctions.setAppZone(null);
        }
    }

    @Test
    void aPinnedDateStillWinsOverZoneAndClock() {
        Object pinned = DateFunctions.withToday(LocalDate.of(2000, 1, 1), () -> today(NIGHT_UTC, SAO_PAULO));
        assertEquals("2000-01-01", pinned);
    }

    @Test
    void isTodayReadsBothTheValueAndTodayInTheAppZone() {
        // a bare date is a day in every zone
        assertEquals(true, isToday(NIGHT_UTC, SAO_PAULO, "2026-12-21"));
        assertEquals(false, isToday(NIGHT_UTC, SAO_PAULO, "2026-12-22"));
        assertEquals(true, isToday(NIGHT_UTC, ZoneOffset.UTC, "2026-12-22"));
        // an instant is moved into the app's zone: 2026-12-21T21:00Z is 18:00 on the 21st in Sao Paulo, the 21st in UTC too
        assertEquals(true, isToday(NIGHT_UTC, SAO_PAULO, "2026-12-22T02:00:00+05:00"));
        assertEquals(false, isToday(NIGHT_UTC, ZoneOffset.UTC, "2026-12-22T02:00:00+05:00"));
        assertEquals(true, isToday(NIGHT_UTC, SAO_PAULO, Instant.parse("2026-12-22T01:00:00Z")),
                "an Instant at 22:00 on the 21st local is today in Sao Paulo");
        assertEquals(true, isToday(NIGHT_UTC, SAO_PAULO, java.time.OffsetDateTime.parse("2026-12-21T23:00:00-03:00")));
        // a local date-time carries no instant: its own date decides
        assertEquals(false, isToday(NIGHT_UTC, SAO_PAULO, "2026-12-22T00:30:00"));
        assertEquals(true, isToday(NIGHT_UTC, SAO_PAULO, "2026-12-21T23:59:59"));
        assertEquals(false, isToday(NIGHT_UTC, SAO_PAULO, null));
        assertEquals(false, isToday(NIGHT_UTC, SAO_PAULO, "not a date"));
    }

    @Test
    void regionZoneAcceptsRegionIdsAndUtcOnly() {
        assertEquals(SAO_PAULO, DateFunctions.regionZone("America/Sao_Paulo"));
        assertEquals(SAO_PAULO, DateFunctions.regionZone("  America/Sao_Paulo "));
        assertNotNull(DateFunctions.regionZone("UTC"));
        assertNotNull(DateFunctions.regionZone("Europe/Lisbon"));
        for (String refused : new String[] {"-03:00", "+03:00", "UTC+3", "GMT-3", "Z", "america/sao_paulo", "Mars/Base",
                "Sao Paulo", "", "   "}) {
            assertNull(DateFunctions.regionZone(refused), "'" + refused + "' must not be accepted");
        }
        assertNull(DateFunctions.regionZone(null));
    }

    @Test
    void zoneOrUtcFallsBackToUtcInsteadOfThrowing() {
        assertEquals(SAO_PAULO, DateFunctions.zoneOrUtc("America/Sao_Paulo"));
        assertEquals(ZoneOffset.UTC, DateFunctions.zoneOrUtc(null));
        assertEquals(ZoneOffset.UTC, DateFunctions.zoneOrUtc("-03:00"));
        assertEquals(ZoneOffset.UTC, DateFunctions.zoneOrUtc("nope"));
    }
}
