package org.example.stockwatch247.service;

import org.example.stockwatch247.model.Candle;
import org.example.stockwatch247.repository.CandleRepository;
import org.example.stockwatch247.service.ChartTechnicalIndicatorService.IndicatorBatchRequest;
import org.example.stockwatch247.service.ChartTechnicalIndicatorService.IndicatorBatchView;
import org.example.stockwatch247.service.ChartTechnicalIndicatorService.IndicatorConfiguration;
import org.example.stockwatch247.service.ChartTechnicalIndicatorService.IndicatorConfigurationView;
import org.example.stockwatch247.service.ChartTechnicalIndicatorService.MarkerView;
import org.example.stockwatch247.service.ChartTechnicalIndicatorService.SeriesView;
import org.example.stockwatch247.service.chartindicator.MarketCalendar;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * The server side of candle replay (plan §2.4, §4.1): the bars after the replay day with the values of the causal
 * indicators on them, so the chart can step forward without a request per bar, and a batched as-of recalculation of
 * the other indicators. Callers validate symbols, intervals and dates; this service applies the caps.
 */
@Service
public class ReplayService {
    /** Charts in one replay request. */
    public static final int MAX_SLOTS = 3;
    /** Bars revealed per chart in one request; the client keeps a bounded buffer and asks again. */
    public static final int MAX_REVEAL_BARS = 60;

    private final CandleRepository candles;
    private final ChartTechnicalIndicatorService indicators;

    public ReplayService(CandleRepository candles, ChartTechnicalIndicatorService indicators) {
        this.candles = candles;
        this.indicators = indicators;
    }

    public record RevealSlot(String symbol, String interval, List<IndicatorConfiguration> indicators) { }

    /**
     * One chart's revealed bars: those with {@code cutoff(asOf) <= timestamp < cutoff(until)}, at most
     * {@link #MAX_REVEAL_BARS}. {@code through} is the day the reveal reaches (the next request starts there);
     * {@code truncated} says more bars were left for the next request. {@code indicators} carries the causal
     * configurations' values on these bars; {@code nonCausal} lists every other configuration, which the client
     * recalculates through {@code /api/replay/indicators}.
     */
    public record RevealedSlot(String symbol, String interval, String through, boolean truncated,
                               List<org.example.stockwatch247.controller.CandleResponse> bars,
                               List<RevealedIndicator> indicators, List<String> nonCausal) { }

    public record RevealedIndicator(String id, List<SeriesView> series, List<MarkerView> markers) { }

    public RevealedSlot reveal(LocalDate asOf, LocalDate until, RevealSlot slot) {
        String interval = slot.interval();
        long start = CandleCompletionService.asOfCutoff(interval, asOf);
        long end = CandleCompletionService.asOfCutoff(interval, until);
        List<Candle> found = start >= end ? List.of() : candles
                .findBySymbolAndTimeIntervalAndTimestampGreaterThanAndTimestampLessThanOrderByTimestampAsc(
                        slot.symbol(), interval, start - 1, end, PageRequest.of(0, MAX_REVEAL_BARS + 1))
                .stream().filter(candle -> candle != null && candle.getTimestamp() != null).toList();
        boolean truncated = found.size() > MAX_REVEAL_BARS;
        List<Candle> bars = truncated ? found.subList(0, MAX_REVEAL_BARS) : found;
        // The values are computed only from the bars revealed here: as of the day the last of them completed.
        LocalDate through = bars.isEmpty() ? until : min(until, periodEnd(bars.getLast().getTimestamp(), interval));
        List<IndicatorConfiguration> configurations = slot.indicators() == null ? List.of() : slot.indicators();
        List<RevealedIndicator> revealed = new ArrayList<>();
        List<String> nonCausal = new ArrayList<>();
        if (!configurations.isEmpty()) {
            if (bars.isEmpty()) {
                configurations.forEach(configuration -> nonCausal.add(configuration.id()));
            } else {
                Set<Long> times = new HashSet<>();
                bars.forEach(bar -> times.add(bar.getTimestamp()));
                IndicatorBatchView view = indicators.calculateAsOf(slot.symbol(), interval,
                        new IndicatorBatchRequest(bars.getFirst().getTimestamp(), null, configurations), through);
                for (IndicatorConfigurationView indicator : view.indicators()) {
                    if (!indicator.causal() || indicator.error() != null) {
                        nonCausal.add(indicator.id());
                        continue;
                    }
                    revealed.add(new RevealedIndicator(indicator.id(),
                            indicator.series().stream().map(series -> new SeriesView(series.key(), series.label(), series.style(),
                                    series.points().stream().filter(point -> times.contains(point.timestamp())).toList())).toList(),
                            indicator.markers().stream().filter(marker -> times.contains(marker.timestamp())).toList()));
                }
            }
        }
        return new RevealedSlot(slot.symbol(), interval, through.toString(), truncated,
                bars.stream().map(org.example.stockwatch247.controller.CandleResponse::from).toList(),
                List.copyOf(revealed), List.copyOf(nonCausal));
    }

    /** One chart of a batched as-of recalculation; the range fields mean what they mean on the live chart. */
    public record IndicatorSlot(String symbol, String interval, Long from, Long to, Long visibleFrom, Long visibleTo,
                                List<IndicatorConfiguration> indicators) { }

    public IndicatorBatchView indicatorsAsOf(LocalDate asOf, IndicatorSlot slot) {
        return indicators.calculateAsOf(slot.symbol(), slot.interval(), new IndicatorBatchRequest(slot.from(), slot.to(),
                slot.visibleFrom(), slot.visibleTo(), slot.indicators() == null ? List.of() : slot.indicators()), asOf);
    }

    /** The last day of the period a candle opens: the bar is complete at the end of that day. */
    static LocalDate periodEnd(long timestamp, String interval) {
        LocalDate start = MarketCalendar.date(timestamp);
        return switch (interval) {
            case "1wk" -> start.plusDays(6);
            case "1mo" -> start.plusMonths(1).withDayOfMonth(1).minusDays(1);
            default -> start;
        };
    }

    private static LocalDate min(LocalDate left, LocalDate right) {
        return left.isBefore(right) ? left : right;
    }
}
