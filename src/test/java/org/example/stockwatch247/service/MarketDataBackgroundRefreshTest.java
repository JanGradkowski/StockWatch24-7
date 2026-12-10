package org.example.stockwatch247.service;

import org.example.stockwatch247.model.Candle;
import org.example.stockwatch247.repository.CandleRepository;
import org.example.stockwatch247.repository.StockAssetRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.Pageable;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@code refresh=background} (docs/charting-multichart-replay-sharing-plan.md §4.2, R17): the extra charts of a
 * multi-chart layout show stored candles at once while the provider refresh runs on the interactive executor.
 */
class MarketDataBackgroundRefreshTest {
    private CandleRepository candles;
    private MarketDataService service;

    @BeforeEach
    void setUp() {
        candles = mock(CandleRepository.class);
        service = spy(new MarketDataService(candles, mock(StockAssetRepository.class), mock(TwelveDataService.class),
                mock(YahooFinanceService.class), mock(MarketDataSyncCoordinator.class),
                mock(MarketDataHistoryStateStore.class), 0, 0, 0, 30));
    }

    @Test
    void storedCandlesComeBackAtOnceAndTheRefreshIsQueued() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        doAnswer(call -> {
            started.countDown();
            release.await(10, TimeUnit.SECONDS);
            return new MarketDataService.CandleSyncResult(MarketDataService.CandleSource.TWELVE_DATA, 1, null);
        }).when(service).syncCandles("MSFT", "1d", null);
        when(candles.findBySymbolAndTimeIntervalOrderByTimestampDesc(eq("MSFT"), eq("1d"), any(Pageable.class)))
                .thenReturn(List.of(candle(900L), candle(800L)));

        long start = System.nanoTime();
        MarketDataService.CandlePage page = service.loadCandlePage("MSFT", "1d", null, 1_000, true);
        Duration took = Duration.ofNanos(System.nanoTime() - start);

        try {
            // The foreground page waits up to 8 seconds for a provider; this one doesn't wait at all.
            assertThat(took).isLessThan(Duration.ofSeconds(2));
            assertThat(page.source()).isEqualTo(MarketDataService.CandleSource.CACHE_REFRESH_IN_PROGRESS);
            assertThat(page.candles()).extracting(Candle::getTimestamp).containsExactly(800L, 900L);
            assertThat(page.failureMessage()).isNull();
            assertThat(started.await(5, TimeUnit.SECONDS)).as("the refresh runs in the background").isTrue();
        } finally {
            release.countDown();
        }
    }

    @Test
    void anEmptyCacheStillWaitsForTheProviderBecauseItHasNothingToShow() {
        when(candles.findBySymbolAndTimeIntervalOrderByTimestampDesc(eq("MSFT"), eq("1d"), any(Pageable.class)))
                .thenReturn(List.of(), List.of(candle(900L)));
        doAnswer(call -> new MarketDataService.CandleSyncResult(MarketDataService.CandleSource.TWELVE_DATA, 1, null))
                .when(service).syncCandles("MSFT", "1d", null);

        MarketDataService.CandlePage page = service.loadCandlePage("MSFT", "1d", null, 1_000, true);

        verify(service).syncCandles("MSFT", "1d", null);
        assertThat(page.source()).isEqualTo(MarketDataService.CandleSource.TWELVE_DATA);
        assertThat(page.candles()).extracting(Candle::getTimestamp).containsExactly(900L);
    }

    private static Candle candle(long timestamp) {
        return new Candle("MSFT", "1d", timestamp, 100, 103, 99, 102.0, 1_000L);
    }
}
