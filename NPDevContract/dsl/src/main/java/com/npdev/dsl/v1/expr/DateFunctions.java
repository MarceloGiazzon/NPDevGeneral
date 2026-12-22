package com.npdev.dsl.v1.expr;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * REG-313 (b): the date functions of the expression language -- {@code today()},
 * {@code addDays(date, n)} and {@code daysBetween(from, to)} -- as ONE pure implementation that every
 * evaluator (field defaults/derived values, invariants, procedures, query parameter defaults) calls, so
 * they cannot drift apart. The DSL owns it, like {@link ValueBehaviorFunctions}, because model
 * validation and every runtime registry need the same names.
 *
 * <p>Semantics, all deliberate:
 * <ul>
 *   <li><b>UTC calendar dates, except {@code today()} and {@code isToday}.</b> A date is a day, a date-time is
 *       compared by the UTC calendar date it falls on -- the same reading {@code ComputedExpression}'s temporal
 *       comparison already gives ("a date at 00:00 UTC"). That is what {@code addDays} and {@code daysBetween}
 *       always do. S-3: {@code today()} and {@code isToday} read the calendar of the app's own time zone
 *       ({@code admin.timeZone}, see {@link #appZone()}), which is UTC when the model declares none -- so a
 *       model that sets nothing behaves exactly as before. In Sao Paulo at 22:00 the UTC date is already
 *       tomorrow; {@code today()} stays today.</li>
 *   <li><b>Total.</b> An operand that is not a date, a {@code days} that is not a whole number, a wrong
 *       argument count, or a result outside the representable range yields {@code null}, never an
 *       exception -- the rule {@code concat}/{@code coalesce} already follow.</li>
 *   <li><b>Shape-preserving.</b> {@code addDays} of a date is a date ({@code "2026-12-24"}); of a
 *       date-time it keeps the time of day and the offset. Results are ISO-8601 strings, which is what
 *       a date field carries through the expression language and JSON.</li>
 *   <li><b>{@code today()} can be pinned</b> for the current thread ({@link #withToday}); the backfill
 *       shadow proof uses it to stay deterministic exactly as it does for {@code now()}.</li>
 * </ul>
 */
public final class DateFunctions {

    public static final Set<String> NAMES = Set.of("today", "addDays", "daysBetween");

    private static final Pattern DATE_ONLY = Pattern.compile("^\\d{4}-\\d{2}-\\d{2}$");

    private static final ThreadLocal<LocalDate> PINNED_TODAY = new ThreadLocal<>();

    /** S-3: the app's zone, set once when the runtime loads a model ({@link #setAppZone}); UTC until then. */
    private static volatile ZoneId appZone = ZoneOffset.UTC;
    private static final ThreadLocal<ZoneId> SCOPED_ZONE = new ThreadLocal<>();
    private static final ThreadLocal<Instant> PINNED_INSTANT = new ThreadLocal<>();

    private DateFunctions() {
    }

    /**
     * The date {@code today()} answers: the date pinned by an enclosing {@link #withToday}, else the current
     * calendar date in {@link #appZone()} (UTC when the model declares no {@code admin.timeZone}).
     */
    public static LocalDate today() {
        LocalDate pinned = PINNED_TODAY.get();
        return pinned != null ? pinned : todayAt(currentInstant(), appZone());
    }

    /** The calendar date {@code instant} falls on in {@code zone} -- the pure rule behind {@link #today()}. */
    public static LocalDate todayAt(Instant instant, ZoneId zone) {
        return instant.atZone(zone == null ? ZoneOffset.UTC : zone).toLocalDate();
    }

    private static Instant currentInstant() {
        Instant pinned = PINNED_INSTANT.get();
        return pinned != null ? pinned : Clock.systemUTC().instant();
    }

    /**
     * S-3: the app's time zone -- the one every runtime clock site reads ({@code today()}, {@code isToday}, a flow
     * schedule's cron, the aggregate engine's instant-to-day bucketing). The enclosing {@link #withZone} on this
     * thread wins, else the zone {@link #setAppZone} set at boot, else UTC.
     */
    public static ZoneId appZone() {
        ZoneId scoped = SCOPED_ZONE.get();
        return scoped != null ? scoped : appZone;
    }

    /** Sets the app's zone once, when a runtime loads (or reloads) its model; {@code null} means UTC. */
    public static void setAppZone(ZoneId zone) {
        appZone = zone == null ? ZoneOffset.UTC : zone;
    }

    /**
     * The zone for a declared {@code admin.timeZone} id: the IANA region id ({@code America/Sao_Paulo}, or
     * {@code UTC}), or {@code null} when the text is blank, is a bare offset ({@code -03:00}, {@code UTC+3}, which
     * would lose the daylight-saving rules) or names no zone Java knows (also wrong case, which Java and the browser
     * both refuse). What {@code SettingsValidation} checks an authored id with.
     */
    public static ZoneId regionZone(String id) {
        if (id == null) {
            return null;
        }
        String trimmed = id.trim();
        if (trimmed.isEmpty() || !ZoneId.getAvailableZoneIds().contains(trimmed)) {
            return null;
        }
        try {
            return ZoneId.of(trimmed);
        } catch (DateTimeException unknown) {
            return null;
        }
    }

    /** {@link #regionZone} for a declared id, or UTC when none is declared or the id is not a region id. */
    public static ZoneId zoneOrUtc(String id) {
        ZoneId zone = regionZone(id);
        return zone == null ? ZoneOffset.UTC : zone;
    }

    /** Runs {@code body} with {@link #appZone()} fixed to {@code zone} on this thread; nests, always restores. */
    public static <T> T withZone(ZoneId zone, Supplier<T> body) {
        ZoneId previous = SCOPED_ZONE.get();
        SCOPED_ZONE.set(zone);
        try {
            return body.get();
        } finally {
            if (previous == null) {
                SCOPED_ZONE.remove();
            } else {
                SCOPED_ZONE.set(previous);
            }
        }
    }

    /**
     * Runs {@code body} with the wall clock {@code today()} and {@code isToday} read fixed at {@code instant} on this
     * thread (the zone still applies, so the same instant is a different date in different zones); nests, always
     * restores. {@link #withToday} pins the DATE and wins over this.
     */
    public static <T> T withInstant(Instant instant, Supplier<T> body) {
        Instant previous = PINNED_INSTANT.get();
        PINNED_INSTANT.set(instant);
        try {
            return body.get();
        } finally {
            if (previous == null) {
                PINNED_INSTANT.remove();
            } else {
                PINNED_INSTANT.set(previous);
            }
        }
    }

    /** Runs {@code body} with {@code today()} fixed to {@code date} on this thread; nests, always restores. */
    public static <T> T withToday(LocalDate date, Supplier<T> body) {
        LocalDate previous = PINNED_TODAY.get();
        PINNED_TODAY.set(date);
        try {
            return body.get();
        } finally {
            if (previous == null) {
                PINNED_TODAY.remove();
            } else {
                PINNED_TODAY.set(previous);
            }
        }
    }

    /** Evaluates one of {@link #NAMES} (case-insensitive, like {@code ValueExpressionFunctions.apply}); null for anything else. */
    public static Object apply(String functionName, List<Object> args) {
        String normalized = functionName == null ? "" : functionName.trim().toLowerCase(Locale.ROOT);
        try {
            return switch (normalized) {
                case "today" -> args.isEmpty() ? today().toString() : null;
                case "adddays" -> args.size() == 2 ? addDays(args.get(0), args.get(1)) : null;
                case "daysbetween" -> args.size() == 2 ? daysBetween(args.get(0), args.get(1)) : null;
                default -> null;
            };
        } catch (DateTimeException | ArithmeticException | NumberFormatException unrepresentable) {
            return null;
        }
    }

    static Object addDays(Object date, Object days) {
        Long n = wholeNumber(days);
        if (n == null || date == null) {
            return null;
        }
        if (date instanceof java.sql.Date sqlDate) {
            return sqlDate.toLocalDate().plusDays(n).toString();
        }
        if (date instanceof LocalDate localDate) {
            return localDate.plusDays(n).toString();
        }
        if (date instanceof LocalDateTime localDateTime) {
            return DateTimeFormatter.ISO_LOCAL_DATE_TIME.format(localDateTime.plusDays(n));
        }
        if (date instanceof OffsetDateTime offset) {
            return DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(offset.plusDays(n));
        }
        if (date instanceof ZonedDateTime zoned) {
            return DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(zoned.toOffsetDateTime().plusDays(n));
        }
        if (date instanceof Instant instant) {
            return DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(instant.atOffset(ZoneOffset.UTC).plusDays(n));
        }
        if (date instanceof java.util.Date legacy) {
            return DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(legacy.toInstant().atOffset(ZoneOffset.UTC).plusDays(n));
        }
        if (date instanceof String text) {
            return addDaysToText(text.trim(), n);
        }
        return null;
    }

    private static String addDaysToText(String text, long days) {
        if (DATE_ONLY.matcher(text).matches()) {
            return LocalDate.parse(text).plusDays(days).toString();
        }
        try {
            return DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(OffsetDateTime.parse(text).plusDays(days));
        } catch (DateTimeException notOffset) {
            // fall through: a local date-time has no offset
        }
        try {
            return DateTimeFormatter.ISO_LOCAL_DATE_TIME.format(LocalDateTime.parse(text).plusDays(days));
        } catch (DateTimeException notADate) {
            return null;
        }
    }

    /** True when {@code value} is a date or date-time these functions can read (what model validation checks a literal against). */
    public static boolean isDate(Object value) {
        return toUtcDate(value) != null;
    }

    static Long daysBetween(Object from, Object to) {
        LocalDate start = toUtcDate(from);
        LocalDate end = toUtcDate(to);
        return start == null || end == null ? null : ChronoUnit.DAYS.between(start, end);
    }

    /** The UTC calendar date a date or date-time value falls on, or null when it is neither. */
    static LocalDate toUtcDate(Object value) {
        return toDateIn(value, ZoneOffset.UTC);
    }

    /**
     * The calendar date a date or date-time value falls on in {@code zone}, or null when it is neither. A plain date
     * and a local date-time (no offset) carry no instant, so their own date is the answer in every zone; a value that
     * IS an instant (an offset date-time, a {@code Z} text, a JDBC timestamp) is moved into {@code zone} first.
     */
    static LocalDate toDateIn(Object value, ZoneId zone) {
        if (value == null) {
            return null;
        }
        if (value instanceof java.sql.Date sqlDate) {
            return sqlDate.toLocalDate();
        }
        if (value instanceof LocalDate localDate) {
            return localDate;
        }
        if (value instanceof LocalDateTime localDateTime) {
            return localDateTime.toLocalDate();
        }
        if (value instanceof OffsetDateTime offset) {
            return offset.atZoneSameInstant(zone).toLocalDate();
        }
        if (value instanceof ZonedDateTime zoned) {
            return zoned.withZoneSameInstant(zone).toLocalDate();
        }
        if (value instanceof Instant instant) {
            return instant.atZone(zone).toLocalDate();
        }
        if (value instanceof java.util.Date legacy) {
            return legacy.toInstant().atZone(zone).toLocalDate();
        }
        if (value instanceof String text) {
            return textToDateIn(text.trim(), zone);
        }
        return null;
    }

    private static LocalDate textToDateIn(String text, ZoneId zone) {
        if (DATE_ONLY.matcher(text).matches()) {
            return parseOrNull(() -> LocalDate.parse(text));
        }
        LocalDate offset = parseOrNull(() ->
                OffsetDateTime.parse(text).atZoneSameInstant(zone).toLocalDate());
        return offset != null ? offset : parseOrNull(() -> LocalDateTime.parse(text).toLocalDate());
    }

    private static LocalDate parseOrNull(Supplier<LocalDate> parse) {
        try {
            return parse.get();
        } catch (DateTimeException notADate) {
            return null;
        }
    }

    /** {@code value} as a long when it is a {@link Number} with no fractional part, else null. */
    private static Long wholeNumber(Object value) {
        if (!(value instanceof Number number)) {
            return null;
        }
        try {
            BigDecimal decimal = number instanceof BigDecimal big ? big : new BigDecimal(number.toString());
            return decimal.longValueExact();
        } catch (ArithmeticException | NumberFormatException notWhole) {
            return null;
        }
    }
}
