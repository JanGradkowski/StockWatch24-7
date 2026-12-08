package org.example.stockwatch247.service;

import org.example.stockwatch247.model.Candle;
import org.example.stockwatch247.repository.CandleRepository;
import org.example.stockwatch247.service.chartindicator.MarketCalendar;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.util.List;

/**
 * The days a candle replay can stand on: from the first stored candle of the series to yesterday (today's candle is
 * still forming). See docs/charting-multichart-replay-sharing-plan.md §4.1.
 */
@Service
public class ReplayDates {
    private final CandleRepository candles;
    private final CandleCompletionService completion;

    public ReplayDates(CandleRepository candles, CandleCompletionService completion) {
        this.candles = candles;
        this.completion = completion;
    }

    /** {@code asOf}, once it is checked against the stored history of the series; otherwise a message with the range. */
    public LocalDate requireReplayable(LocalDate asOf, String symbol, String interval) {
        LocalDate latest = completion.today().minusDays(1);
        List<Candle> first = candles.findTop1BySymbolAndTimeIntervalOrderByTimestampAsc(symbol, interval);
        LocalDate earliest = first.isEmpty() || first.getFirst().getTimestamp() == null
                ? null : MarketCalendar.date(first.getFirst().getTimestamp());
        if (asOf.isAfter(latest) || earliest != null && asOf.isBefore(earliest)) {
            LocalDate from = earliest == null || earliest.isAfter(latest) ? latest : earliest;
            throw new UserInputException("Choose a replay date between " + from + " and " + latest + ".");
        }
        return asOf;
    }
}
