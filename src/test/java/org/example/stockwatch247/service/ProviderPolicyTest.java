package org.example.stockwatch247.service;

import org.example.stockwatch247.model.Candle;
import org.example.stockwatch247.repository.CandleRepository;
import org.example.stockwatch247.service.ChartTechnicalIndicatorService.IndicatorBatchRequest;
import org.example.stockwatch247.service.ChartTechnicalIndicatorService.IndicatorConfiguration;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Plan R13: an indicator that reads another symbol refreshes that symbol from a provider on the live chart, but never
 * as of a past day, as a shared chart is ({@link ProviderPolicy#STORED_ONLY}), where only stored candles may be used.
 */
class ProviderPolicyTest {
    private final Map<String, List<Candle>> stored = Map.of(
            "AAPL", candles("AAPL", 100), "SPY", candles("SPY", 400));
    private CandleRepository repository;
    private MarketDataService marketData;
    private ChartTechnicalIndicatorService service;

    @BeforeEach
    void setUp() {
        repository = mock(CandleRepository.class);
        when(repository.findBySymbolAndTimeIntervalOrderByTimestampAsc(anyString(), eq("1d")))
                .thenAnswer(call -> stored.getOrDefault(call.<String>getArgument(0), List.of()));
        when(repository.findBySymbolAndTimeIntervalAndTimestampLessThanEqualOrderByTimestampAsc(anyString(), eq("1d"), anyLong()))
                .thenAnswer(call -> stored.getOrDefault(call.<String>getArgument(0), List.of()).stream()
                        .filter(candle -> candle.getTimestamp() <= call.<Long>getArgument(2)).toList());
        marketData = mock(MarketDataService.class);
        service = new ChartTechnicalIndicatorService(repository);
        service.setMarketData(marketData);
    }

    private static List<IndicatorConfiguration> comparisons() {
        return List.of(new IndicatorConfiguration("ratio", "RATIO", Map.of("symbol", "SPY")),
                new IndicatorConfiguration("spread", "SPREAD", Map.of("symbol", "SPY")),
                new IndicatorConfiguration("correlation", "CORRELATION_COEFFICIENT", Map.of("symbol", "SPY")));
    }

    @Test
    void theLiveChartRefreshesAComparedSymbol() {
        var view = service.calculate("AAPL", "1d", new IndicatorBatchRequest(null, null, comparisons()));

        assertThat(view.indicators()).allSatisfy(indicator -> assertThat(indicator.error()).isNull());
        verify(marketData, org.mockito.Mockito.atLeastOnce()).loadCandlePage(eq("SPY"), eq("1d"), isNull(), anyInt());
    }

    @Test
    void aReplayDayReadsTheComparedSymbolFromStorageOnly() {
        LocalDate asOf = LocalDate.of(2024, 3, 13);
        var view = service.calculateAsOf("AAPL", "1d", new IndicatorBatchRequest(null, null, comparisons()), asOf);

        assertThat(view.indicators()).allSatisfy(indicator -> {
            assertThat(indicator.error()).isNull();
            assertThat(indicator.series()).isNotEmpty();
            long cut = CandleCompletionService.asOfCutoff("1d", asOf);
            assertThat(indicator.series()).allSatisfy(series -> assertThat(series.points())
                    .allSatisfy(point -> assertThat(point.timestamp()).isLessThan(cut)));
        });
        verify(marketData, never()).loadCandlePage(anyString(), anyString(), any(), anyInt());
        org.mockito.Mockito.verifyNoInteractions(marketData);
    }

    /** Weekday closes ending 2024-03-28: a steady walk so every comparison has values. */
    private static List<Candle> candles(String symbol, double base) {
        List<Candle> result = new ArrayList<>();
        LocalDate date = LocalDate.of(2023, 1, 2);
        double close = base;
        int index = 0;
        while (!date.isAfter(LocalDate.of(2024, 3, 28))) {
            if (date.getDayOfWeek().getValue() <= 5) {
                close += Math.sin(index++ / 7.0) + 0.1;
                long timestamp = date.atStartOfDay(ZoneOffset.UTC).toEpochSecond();
                result.add(new Candle(symbol, "1d", timestamp, close - 0.5, close + 1, close - 1, close, 1_000_000L));
            }
            date = date.plusDays(1);
        }
        return List.copyOf(result);
    }
}
