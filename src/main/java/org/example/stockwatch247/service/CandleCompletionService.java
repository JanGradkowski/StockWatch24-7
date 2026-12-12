package org.example.stockwatch247.service;

import org.example.stockwatch247.model.enums.TimeInterval;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.TemporalAdjusters;

/**
 * Defines the first candle timestamp that still belongs to an active,
 * incomplete calendar period.
 *
 * <p>Daily, weekly, and monthly candle timestamps are stored as canonical UTC
 * midnight period-start dates. Completion is evaluated in the configured alert
 * schedule zone, then converted back to the same canonical UTC representation
 * for repository comparisons. A weekly candle becomes eligible on Saturday,
 * after the trading week has ended, rather than waiting until Monday.</p>
 */
@Service
public class CandleCompletionService {
    private final ZoneId completionZone;
    private final Clock clock;

    @Autowired
    public CandleCompletionService(
            @Value("${alerts.schedule.zone:Europe/Brussels}") String completionZone) {
        this(completionZone, Clock.systemUTC());
    }

    CandleCompletionService(String completionZone, Clock clock) {
        this.completionZone = ZoneId.of(completionZone);
        this.clock = clock;
    }

    /**
     * Returns an exclusive upper timestamp for completed candles. A candle
     * whose timestamp is equal to or after this boundary is still active and
     * must not be used for signal detection.
     */
    public long firstIncompleteCandleTimestamp(TimeInterval interval) {
        return firstIncompleteCandleTimestamp(interval, clock.instant());
    }

    /** As {@link #firstIncompleteCandleTimestamp(TimeInterval)}, at {@code at} instead of now. */
    public long firstIncompleteCandleTimestamp(TimeInterval interval, java.time.Instant at) {
        return firstIncompleteCandleTimestamp(interval, LocalDate.ofInstant(at, completionZone));
    }

    /** Today's date where candles complete (the alert schedule zone). */
    public LocalDate today() {
        return LocalDate.ofInstant(clock.instant(), completionZone);
    }

    /**
     * The cut for "the end of trading day {@code asOf}" (a shared chart's last day): the first candle timestamp that was still
     * forming at the start of the next day, so every candle before it was complete by then. It depends only on the
     * date, not on the zone: {@code firstIncompleteCandleTimestamp(interval, start of asOf + 1 day)}.
     */
    public static long asOfCutoff(TimeInterval interval, LocalDate asOf) {
        return firstIncompleteCandleTimestamp(interval, asOf.plusDays(1));
    }

    /** As {@link #asOfCutoff(TimeInterval, LocalDate)} for a chart interval ({@code 1d}, {@code 1wk} or {@code 1mo}). */
    public static long asOfCutoff(String interval, LocalDate asOf) {
        return asOfCutoff(chartInterval(interval), asOf);
    }

    /** The chart's daily, weekly or monthly interval as a {@link TimeInterval}. */
    public static TimeInterval chartInterval(String interval) {
        return switch (interval == null ? "" : interval) {
            case "1d" -> TimeInterval.DAILY;
            case "1wk" -> TimeInterval.WEEKLY;
            case "1mo" -> TimeInterval.MONTHLY;
            default -> throw new IllegalArgumentException(
                    "Candle completion is only defined for daily, weekly, and monthly intervals.");
        };
    }

    private static long firstIncompleteCandleTimestamp(TimeInterval interval, LocalDate today) {
        LocalDate activePeriodStart = switch (interval) {
            case DAILY -> today;
            case WEEKLY -> firstIncompleteWeeklyPeriodStart(today);
            case MONTHLY -> today.withDayOfMonth(1);
            default -> throw new IllegalArgumentException(
                    "Candle completion is only defined for daily, weekly, and monthly intervals.");
        };
        return activePeriodStart.atStartOfDay(ZoneOffset.UTC).toEpochSecond();
    }

    private static LocalDate firstIncompleteWeeklyPeriodStart(LocalDate today) {
        LocalDate currentWeekStart =
                today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
        return today.getDayOfWeek() == DayOfWeek.SATURDAY
                || today.getDayOfWeek() == DayOfWeek.SUNDAY
                ? currentWeekStart.plusWeeks(1)
                : currentWeekStart;
    }

    public boolean isComplete(long candleTimestamp, TimeInterval interval) {
        return candleTimestamp < firstIncompleteCandleTimestamp(interval);
    }
}
