package org.example.stockwatch247.service;

import org.example.stockwatch247.model.Candle;
import org.example.stockwatch247.repository.CandleRepository;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Decision of 2026-12-20: Yahoo Finance quotes when Twelve Data has none, before the stored close. */
class LivePricingServiceTest {

    private final TwelveDataService twelveData = mock(TwelveDataService.class);
    private final YahooFinanceService yahoo = mock(YahooFinanceService.class);
    private final CandleRepository candles = mock(CandleRepository.class);
    private final SharedQuoteCache cache = mock(SharedQuoteCache.class);
    private final MarketDataSyncCoordinator sync = mock(MarketDataSyncCoordinator.class);
    private final LivePricingService pricing = new LivePricingService(twelveData, candles, cache, sync, 60);

    LivePricingServiceTest() {
        when(twelveData.normalizeSymbol("AAPL")).thenReturn("AAPL");
        when(cache.getFresh(anyString(), anyLong())).thenReturn(Optional.empty());
        when(sync.tryClaim(eq("AAPL"), eq("quote"), anyLong(), anyLong())).thenReturn(
                new MarketDataSyncCoordinator.Claim("AAPL", "quote", "test", MarketDataSyncCoordinator.ClaimStatus.ACQUIRED));
        when(twelveData.getQuote("AAPL")).thenThrow(new IllegalStateException("Twelve Data API key is not configured."));
        pricing.useYahooFinance(yahoo);
    }

    @Test
    void yahooFinanceQuotesWhenTwelveDataCannot() {
        when(yahoo.getQuote("AAPL")).thenReturn(Optional.of(new YahooFinanceService.YahooQuote("AAPL", 201.5, 1.25, 1_800_000_000L, true)));

        Map<String, Object> quote = pricing.getLatestPrice("AAPL");

        assertThat(quote).containsEntry("source", "Yahoo Finance").containsEntry("price", 201.5).containsEntry("changePercent", 1.25)
                .containsEntry("timestamp", 1_800_000_000L).containsEntry("quotedAt", 1_800_000_000L).containsEntry("marketOpen", true);
        verify(cache).put("AAPL", quote);
    }

    @Test
    void theStoredCloseAnswersWhenNeitherProviderHasAQuote() {
        when(yahoo.getQuote("AAPL")).thenThrow(new IllegalStateException("Yahoo Finance returned HTTP 404."));
        Candle latest = new Candle();
        latest.setClosePrice(110.0);
        latest.setOpenPrice(100.0);
        latest.setTimestamp(1_700_000_000L);
        when(candles.findTop2BySymbolAndTimeIntervalOrderByTimestampDesc("AAPL", "1d")).thenReturn(List.of(latest));

        assertThat(pricing.getLatestPrice("AAPL")).containsEntry("source", "Stored candle").containsEntry("price", 110.0);
    }
}
