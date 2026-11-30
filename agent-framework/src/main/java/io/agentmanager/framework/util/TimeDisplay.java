package io.agentmanager.framework.util;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.time.temporal.ChronoField;

public final class TimeDisplay {

    private static final String DEFAULT_ZONE_ID = "Asia/Shanghai";
    private static final DateTimeFormatter SQL_UTC_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS");
    private static final DateTimeFormatter FLEX_LOCAL_DT = new DateTimeFormatterBuilder()
        .appendPattern("yyyy-MM-dd")
        .optionalStart().appendLiteral('T').optionalEnd()
        .optionalStart().appendLiteral(' ').optionalEnd()
        .appendPattern("HH:mm:ss")
        .optionalStart().appendFraction(ChronoField.NANO_OF_SECOND, 1, 9, true).optionalEnd()
        .toFormatter();
    private static final ZoneId DISPLAY_ZONE = resolveDisplayZone();

    private TimeDisplay() {}

    public static ZoneId displayZone() {
        return DISPLAY_ZONE;
    }

    static ZoneId resolveDisplayZone() {
        String configured = System.getProperty("agent.display.timezone");
        if (configured == null || configured.isBlank()) {
            configured = System.getenv("AGENT_DISPLAY_TIMEZONE");
        }
        if (configured != null && !configured.isBlank()) {
            try {
                return ZoneId.of(configured.trim());
            } catch (Exception ignored) {
            }
        }
        return ZoneId.of(DEFAULT_ZONE_ID);
    }

    public static String format(Timestamp ts) {
        return ts == null ? "" : format(ts.toInstant(), DISPLAY_ZONE);
    }

    public static String formatOrNull(Timestamp ts) {
        return ts == null ? null : format(ts.toInstant(), DISPLAY_ZONE);
    }

    public static String format(Instant instant) {
        return instant == null ? "" : format(instant, DISPLAY_ZONE);
    }

    public static String format(Instant instant, ZoneId zone) {
        if (instant == null) {
            return "";
        }
        return instant.atZone(zone).toOffsetDateTime().format(DateTimeFormatter.ISO_OFFSET_DATE_TIME);
    }

    public static String formatUtcLocalDateTime(LocalDateTime utcDt) {
        return formatUtcLocalDateTime(utcDt, DISPLAY_ZONE);
    }

    public static String formatUtcLocalDateTime(LocalDateTime utcDt, ZoneId zone) {
        if (utcDt == null) {
            return "";
        }
        return utcDt.atOffset(ZoneOffset.UTC).atZoneSameInstant(zone)
            .toOffsetDateTime().format(DateTimeFormatter.ISO_OFFSET_DATE_TIME);
    }

    public static String startOfDisplayTodayUtcSql() {
        return startOfDisplayTodayUtcSql(Clock.systemUTC(), DISPLAY_ZONE);
    }

    public static String startOfDisplayTodayUtcSql(Clock clock, ZoneId displayZone) {
        Instant start = LocalDate.now(clock.withZone(displayZone)).atStartOfDay(displayZone).toInstant();
        return SQL_UTC_FMT.format(LocalDateTime.ofInstant(start, ZoneOffset.UTC));
    }

    public static String parseQueryBoundToUtcSql(String raw, boolean endOfDay) {
        return parseQueryBoundToUtcSql(raw, endOfDay, DISPLAY_ZONE);
    }

    public static String parseQueryBoundToUtcSql(String raw, boolean endOfDay, ZoneId displayZone) {
        if (raw == null || raw.isBlank()) {
            return raw;
        }
        String trimmed = raw.trim();
        try {
            if (trimmed.contains("T") && (trimmed.endsWith("Z") || trimmed.matches(".*[+-]\\d{2}:?\\d{2}$"))) {
                Instant instant = OffsetDateTime.parse(trimmed).toInstant();
                return SQL_UTC_FMT.format(LocalDateTime.ofInstant(instant, ZoneOffset.UTC));
            }
            if (trimmed.matches("\\d{4}-\\d{2}-\\d{2}")) {
                LocalDate date = LocalDate.parse(trimmed);
                Instant instant = endOfDay
                    ? date.atTime(23, 59, 59, 999_000_000).atZone(displayZone).toInstant()
                    : date.atStartOfDay(displayZone).toInstant();
                return SQL_UTC_FMT.format(LocalDateTime.ofInstant(instant, ZoneOffset.UTC));
            }
            LocalDateTime ldt = LocalDateTime.parse(trimmed, FLEX_LOCAL_DT);
            Instant instant = ldt.atZone(displayZone).toInstant();
            return SQL_UTC_FMT.format(LocalDateTime.ofInstant(instant, ZoneOffset.UTC));
        } catch (Exception ignored) {
            return trimmed;
        }
    }
}
