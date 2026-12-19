package org.example.stockwatch247.service;

import org.example.stockwatch247.model.Candle;
import org.example.stockwatch247.model.StockAsset;
import org.example.stockwatch247.model.enums.MarketDataProvider;
import org.example.stockwatch247.repository.CandleRepository;
import org.example.stockwatch247.repository.StockAssetRepository;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Each candle row records the provider of its last write, and a Yahoo fallback never downgrades Twelve Data rows. */
class CandleSourceRecordingTest {

    @Test
    void twelveDataSyncRecordsItsSource() {
        Context context = context(List.of());
        when(context.twelveData().getTimeSeries("MSFT", "1day", 1000)).thenReturn(List.of(bar(1, 100), bar(2, 101)));

        MarketDataService.CandleSyncResult result = context.service().syncCandles("MSFT", "1d", null, true);

        assertThat(result.candlesSynced()).isEqualTo(2);
        assertThat(context.saved()).extracting(Candle::getSource).containsOnly(MarketDataProvider.TWELVE_DATA);
    }

    @Test
    void yahooFallbackRecordsItsSource() {
        Context context = context(List.of());
        failTwelveData(context);
        when(context.yahoo().getTimeSeries("MSFT", "1d", 1000)).thenReturn(List.of(bar(1, 100), bar(2, 101)));

        MarketDataService.CandleSyncResult result = context.service().syncCandles("MSFT", "1d", null, true);

        assertThat(result.source()).isEqualTo(MarketDataService.CandleSource.YAHOO_FINANCE);
        assertThat(context.saved()).extracting(Candle::getSource).containsOnly(MarketDataProvider.YAHOO_FINANCE);
    }

    @Test
    void yahooFallbackKeepsCompletedTwelveDataRowsButFillsGapsAndTheFormingCandle() {
        // Days 1 and 2 are completed Twelve Data rows; day 3 is missing; day 4, the newest bar, is still forming.
        Context context = context(List.of(
                stored(1, 100, MarketDataProvider.TWELVE_DATA),
                stored(2, 101, MarketDataProvider.TWELVE_DATA),
                stored(4, 103, MarketDataProvider.TWELVE_DATA)));
        failTwelveData(context);
        // Yahoo's prices differ slightly from Twelve Data's, as they almost always do.
        when(context.yahoo().getTimeSeries("MSFT", "1d", 1000)).thenReturn(List.of(
                bar(1, 100.01), bar(2, 101.02), bar(3, 102.03), bar(4, 103.04)));

        MarketDataService.CandleSyncResult result = context.service().syncCandles("MSFT", "1d", null, true);

        Map<Long, Candle> saved = byDay(context.saved());
        assertThat(saved).containsOnlyKeys(3L, 4L);
        assertThat(saved.get(3L).getSource()).isEqualTo(MarketDataProvider.YAHOO_FINANCE);
        assertThat(saved.get(4L).getClosePrice()).isEqualTo(103.04);
        assertThat(saved.get(4L).getSource()).isEqualTo(MarketDataProvider.YAHOO_FINANCE);
        assertThat(result.candlesSynced()).isEqualTo(2);
    }

    @Test
    void yahooStillReplacesYahooAndUnknownRows() {
        Context context = context(List.of(
                stored(1, 100, MarketDataProvider.YAHOO_FINANCE),
                stored(2, 101, null)));
        failTwelveData(context);
        when(context.yahoo().getTimeSeries("MSFT", "1d", 1000)).thenReturn(List.of(bar(1, 100.5), bar(2, 101.5), bar(3, 102)));

        context.service().syncCandles("MSFT", "1d", null, true);

        assertThat(byDay(context.saved())).containsOnlyKeys(1L, 2L, 3L);
        assertThat(context.saved()).extracting(Candle::getSource).containsOnly(MarketDataProvider.YAHOO_FINANCE);
    }

    @Test
    void twelveDataRelabelsRowsWithTheSamePricesWithoutReportingAPriceChange() {
        ApplicationEventPublisher events = mock(ApplicationEventPublisher.class);
        Context context = context(List.of(
                stored(1, 100, MarketDataProvider.YAHOO_FINANCE),
                stored(2, 101, null),
                stored(3, 102, MarketDataProvider.TWELVE_DATA)), events);
        when(context.twelveData().getTimeSeries("MSFT", "1day", 1000)).thenReturn(List.of(bar(1, 100), bar(2, 101), bar(3, 102)));

        MarketDataService.CandleSyncResult result = context.service().syncCandles("MSFT", "1d", null, true);

        Map<Long, Candle> saved = byDay(context.saved());
        assertThat(saved).containsOnlyKeys(1L, 2L);
        assertThat(saved.values()).extracting(Candle::getSource).containsOnly(MarketDataProvider.TWELVE_DATA);
        assertThat(result.candlesSynced()).isZero();
        verify(events, never()).publishEvent(any());
    }

    @Test
    void sameProviderAndSamePricesWriteNothing() {
        Context context = context(List.of(stored(1, 100, MarketDataProvider.TWELVE_DATA)));
        when(context.twelveData().getTimeSeries("MSFT", "1day", 1000)).thenReturn(List.of(bar(1, 100)));

        context.service().syncCandles("MSFT", "1d", null, true);

        assertThat(context.saved()).isEmpty();
    }

    @Test
    void olderHistoryFromYahooRecordsItsSourceAndKeepsTwelveDataRows() {
        Context context = context(List.of(stored(5, 104, MarketDataProvider.TWELVE_DATA)));
        when(context.twelveData().getTimeSeriesBefore(anyString(), anyString(), anyInt(), anyLong()))
                .thenReturn(List.of());
        when(context.yahoo().getTimeSeriesBefore(anyString(), anyString(), anyInt(), anyLong()))
                .thenReturn(List.of(bar(4, 103), bar(5, 104.5)));

        // Scrolling back past the stored rows loads older history; Twelve Data has none here, so Yahoo's is used.
        context.service().loadCandlePage("MSFT", "1d", 7 * 86_400L, 2);

        Map<Long, Candle> saved = byDay(context.saved());
        assertThat(saved).containsOnlyKeys(4L);
        assertThat(saved.get(4L).getSource()).isEqualTo(MarketDataProvider.YAHOO_FINANCE);
    }

    private static void failTwelveData(Context context) {
        when(context.twelveData().getTimeSeries(anyString(), anyString(), anyInt()))
                .thenThrow(new IllegalStateException("Twelve Data is down"));
    }

    private static Map<Long, Candle> byDay(List<Candle> candles) {
        return candles.stream().collect(Collectors.toMap(candle -> candle.getTimestamp() / 86_400L,
                Function.identity(), (first, second) -> second));
    }

    private static MarketDataBar bar(int day, double close) {
        return new MarketDataBar("MSFT", day * 86_400L, close - 1, close + 1, close - 2, close, 1_000);
    }

    private static Candle stored(int day, double close, MarketDataProvider source) {
        Candle candle = new Candle("MSFT", "1d", day * 86_400L, close - 1, close + 1, close - 2, close, 1_000L);
        candle.setSource(source);
        return candle;
    }

    private static Context context(List<Candle> existing) {
        return context(existing, null);
    }

    private static Context context(List<Candle> existing, ApplicationEventPublisher events) {
        CandleRepository candles = mock(CandleRepository.class);
        StockAssetRepository assets = mock(StockAssetRepository.class);
        TwelveDataService twelveData = mock(TwelveDataService.class);
        YahooFinanceService yahoo = mock(YahooFinanceService.class);
        List<Candle> saved = new ArrayList<>();

        StockAsset asset = new StockAsset();
        asset.setTickerSymbol("MSFT");
        when(assets.findByTickerSymbolIgnoreCase("MSFT")).thenReturn(Optional.of(asset));
        when(twelveData.normalizeSymbol(anyString())).thenAnswer(invocation -> invocation.<String>getArgument(0));
        List<Candle> sortedExisting = existing.stream().sorted(Comparator.comparing(Candle::getTimestamp)).toList();
        when(candles.findTop1BySymbolAndTimeIntervalOrderByTimestampDesc(anyString(), anyString()))
                .thenReturn(sortedExisting.isEmpty() ? List.of() : List.of(sortedExisting.getLast()));
        when(candles.findBySymbolAndTimeIntervalAndTimestampIn(anyString(), anyString(), anyCollection()))
                .thenAnswer(invocation -> {
                    java.util.Collection<Long> timestamps = invocation.getArgument(2);
                    return existing.stream().filter(candle -> timestamps.contains(candle.getTimestamp())).toList();
                });
        when(candles.saveAll(any())).thenAnswer(invocation -> {
            Iterable<Candle> written = invocation.getArgument(0);
            written.forEach(saved::add);
            return saved;
        });

        MarketDataService service = new MarketDataService(candles, assets, twelveData, yahoo,
                new InMemoryMarketDataSyncCoordinator(() -> 1_800_000_000L), mock(MarketDataHistoryStateStore.class),
                null, events, null, 60, 600, 3_600, 180);
        return new Context(service, twelveData, yahoo, saved);
    }

    private record Context(MarketDataService service, TwelveDataService twelveData, YahooFinanceService yahoo,
                           List<Candle> saved) {
    }
}
