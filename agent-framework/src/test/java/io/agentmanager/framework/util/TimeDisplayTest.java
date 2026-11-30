package io.agentmanager.framework.util;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;

import org.junit.jupiter.api.Test;

class TimeDisplayTest {

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");

    @Test
    void formatsInstantAndTimestampInPlus8() {
        Instant instant = Instant.parse("2026-11-30T02:53:25Z");
        assertEquals("2026-11-30T10:53:25+08:00", TimeDisplay.format(instant, SHANGHAI));
        assertEquals("2026-11-30T10:53:25+08:00", TimeDisplay.format(Timestamp.from(instant)));
        assertEquals("", TimeDisplay.format((Timestamp) null));
        assertNull(TimeDisplay.formatOrNull(null));
    }

    @Test
    void formatsUtcLocalDateTimeInPlus8() {
        LocalDateTime utc = LocalDateTime.of(2026, 11, 25, 9, 0);
        assertEquals("2026-11-25T17:00:00+08:00", TimeDisplay.formatUtcLocalDateTime(utc, SHANGHAI));
        assertEquals("", TimeDisplay.formatUtcLocalDateTime(null, SHANGHAI));
    }

    @Test
    void parsesQueryBoundsToUtcSql() {
        assertEquals("2026-11-29 16:00:00.000",
            TimeDisplay.parseQueryBoundToUtcSql("2026-11-30", false, SHANGHAI));
        assertEquals("2026-11-30 15:59:59.999",
            TimeDisplay.parseQueryBoundToUtcSql("2026-11-30", true, SHANGHAI));
        assertEquals("2026-11-30 02:00:00.000",
            TimeDisplay.parseQueryBoundToUtcSql("2026-11-30 10:00:00", false, SHANGHAI));
        assertEquals("2026-11-30 02:00:00.000",
            TimeDisplay.parseQueryBoundToUtcSql("2026-11-30T10:00:00+08:00", false, SHANGHAI));
        assertEquals("2026-11-30 02:00:00.000",
            TimeDisplay.parseQueryBoundToUtcSql("2026-11-30T02:00:00Z", false, SHANGHAI));
    }

    @Test
    void parsesQueryBoundsToInstants() {
        assertEquals(Instant.parse("2026-11-29T16:00:00Z"),
            TimeDisplay.parseQueryBoundToInstant("2026-11-30", false, SHANGHAI));
        assertEquals(Instant.parse("2026-11-30T15:59:59.999Z"),
            TimeDisplay.parseQueryBoundToInstant("2026-11-30", true, SHANGHAI));
        assertEquals(Instant.parse("2026-11-30T02:00:00Z"),
            TimeDisplay.parseQueryBoundToInstant("2026-11-30 10:00:00", false, SHANGHAI));
        assertEquals(Instant.parse("2026-11-30T02:00:00Z"),
            TimeDisplay.parseQueryBoundToInstant("2026-11-30T10:00:00+08:00", false, SHANGHAI));
        assertEquals(Instant.parse("2026-11-30T02:00:00Z"),
            TimeDisplay.parseQueryBoundToInstant("2026-11-30T02:00:00Z", false, SHANGHAI));
        assertNull(TimeDisplay.parseQueryBoundToInstant("not-a-time", false, SHANGHAI));
        assertNull(TimeDisplay.parseQueryBoundToInstant("  ", true, SHANGHAI));
    }
}
