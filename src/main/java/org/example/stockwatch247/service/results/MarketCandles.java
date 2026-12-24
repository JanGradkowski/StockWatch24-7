package org.example.stockwatch247.service.results;

import java.time.LocalDate;
import java.util.NavigableMap;

/**
 * The index a result is compared with: its daily open and close. Daily candles serve weekly and monthly signals too,
 * because only those are refreshed every night; a stored week or month can be half-formed.
 */
record MarketCandles(NavigableMap<LocalDate, Bar> days) {
    record Bar(double open, double close) {
    }

    /**
     * The index over a trade's days, in the trade's direction: from its open on the first trading day of the entry
     * candle to its close on the last trading day of the exit candle. On a day the index was closed (a holiday
     * abroad) the next open and the previous close stand in. Null when the stored index does not reach that far.
     */
    Double change(String interval, boolean buy, long start, long end) {
        if (days.isEmpty()) return null;
        LocalDate from = SignalResult.date(start), to = SignalResult.lastDay(interval, end);
        // A week or month may end with a weekend and a holiday; anything shorter means the index was not updated.
        LocalDate needed = to.equals(SignalResult.date(end)) ? to : to.minusDays(4);
        if (from.isBefore(days.firstKey()) || days.lastKey().isBefore(needed)) return null;
        var first = days.ceilingEntry(from);
        var last = days.floorEntry(to);
        if (first == null || last == null || first.getKey().isAfter(last.getKey()) || !(first.getValue().open() > 0)) return null;
        return SignalResultsPolicy.change(buy, first.getValue().open(), last.getValue().close());
    }
}
