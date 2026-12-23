package org.example.stockwatch247.service.results;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;

/**
 * One past signal and how its trade plan ended, as the results report adds it up. A signal is one candlestick or
 * harmonic alert, or one entered plan of one stage of an Elliott count.
 *
 * @param group      whether the signal is counted, or why it is left out
 * @param pattern    the row it belongs to: a candle pattern, a harmonic formation or an Elliott stage
 * @param qualified  true for a trade within the risk limits, false for one followed as a projection only
 * @param start      the entry candle's timestamp (the signal candle's while there is no entry), epoch seconds
 * @param end        the exit candle's timestamp; null while the signal has not finished
 * @param ending     how it ended; null when it has not finished
 * @param result     the trade's change in percent, before costs, positive when it went the signal's way; null when it
 *                   is not a finished trade under today's rules
 * @param market     the same days and direction in the index, in percent; null when there is nothing to compare with
 * @param foundLate  recorded only after its exit candle, so nobody could have followed it
 */
public record SignalResult(long id, SignalResultGroup group, SignalFamily family, String pattern, boolean buy,
                           long stockId, String symbol, String company, String interval, boolean qualified,
                           long start, Long end, SignalEnding ending, Double result, Double market, boolean foundLate) {

    /** The row's address key, such as {@code candlestick.BULLISH_ENGULFING}. */
    public String key() { return family.key() + "." + pattern; }

    public LocalDate started() { return date(start); }

    public LocalDate ended() { return end == null ? null : date(end); }

    /** Candles are stored under their first day at midnight UTC. */
    static LocalDate date(long timestamp) { return LocalDate.ofInstant(Instant.ofEpochSecond(timestamp), ZoneOffset.UTC); }

    static long timestamp(LocalDate date) { return date.atStartOfDay(ZoneOffset.UTC).toEpochSecond(); }

    /** The last calendar day a candle covers. */
    static LocalDate lastDay(String interval, long candle) {
        LocalDate first = date(candle);
        return switch (interval) {
            case "WEEKLY" -> first.plusDays(6);
            case "MONTHLY" -> first.withDayOfMonth(first.lengthOfMonth());
            default -> first;
        };
    }
}
