package com.mcpocket.poc;

import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;

/** Agents read and write ISO-8601 in the phone's time zone; Android stores epoch milliseconds. */
final class TimeText {
    private TimeText() {
    }

    /** 2026-11-22T15:00+08:00 in the phone's current zone. */
    static String iso(long epochMs) {
        return OffsetDateTime.ofInstant(Instant.ofEpochMilli(epochMs), ZoneId.systemDefault())
                .truncatedTo(ChronoUnit.SECONDS).toString();
    }

    /** All-day calendar times are UTC midnights; show them as plain dates. */
    static String eventTime(long epochMs, boolean allDay) {
        return allDay ? Instant.ofEpochMilli(epochMs).atZone(ZoneOffset.UTC).toLocalDate().toString() : iso(epochMs);
    }

    /**
     * Accepts 2026-11-22T15:00+08:00, 2026-11-22T15:00 (phone zone) or 2026-11-22
     * (start of that day; UTC midnight for all-day events, as Android expects).
     */
    static long parse(String text, boolean allDay, String field) {
        String value = text == null ? "" : text.trim();
        try {
            return OffsetDateTime.parse(value).toInstant().toEpochMilli();
        } catch (DateTimeException ignored) {
        }
        try {
            return LocalDateTime.parse(value).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli();
        } catch (DateTimeException ignored) {
        }
        try {
            LocalDate date = LocalDate.parse(value);
            return (allDay ? date.atStartOfDay(ZoneOffset.UTC) : date.atStartOfDay(ZoneId.systemDefault()))
                    .toInstant().toEpochMilli();
        } catch (DateTimeException ignored) {
        }
        throw new CommandRuntime.CommandInputException(field
                + " must be ISO-8601, for example 2026-11-22T15:00, 2026-11-22T15:00+08:00 or 2026-11-22");
    }
}
