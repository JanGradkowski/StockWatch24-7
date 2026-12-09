package org.example.stockwatch247.controller;

import org.example.stockwatch247.config.ChartFeatures;
import org.example.stockwatch247.repository.CandleRepository;
import org.example.stockwatch247.repository.StockAssetRepository;
import org.example.stockwatch247.service.ChartTechnicalIndicatorService;
import org.example.stockwatch247.service.ChartTechnicalIndicatorService.IndicatorBatchRequest;
import org.example.stockwatch247.service.ChartTechnicalIndicatorService.IndicatorBatchView;
import org.example.stockwatch247.service.ChartTechnicalIndicatorService.IndicatorConfiguration;
import org.example.stockwatch247.service.CorporateActionService;
import org.example.stockwatch247.service.ElliottWaveDetectionService;
import org.example.stockwatch247.service.LivePricingService;
import org.example.stockwatch247.service.MarketDataService;
import org.example.stockwatch247.service.ReplayDates;
import org.example.stockwatch247.service.ReplayService;
import org.example.stockwatch247.service.TechnicalIndicatorEnrichmentService;
import org.example.stockwatch247.service.TwelveDataService;
import org.example.stockwatch247.service.YahooFinanceService;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** Candle replay inputs (plan §4.1, R19) and the {@code charts.replay.enabled} switch, which hides every replay input. */
class ReplayControllerTest {
    private static final ChartFeatures ON = new ChartFeatures(true, false, false);
    private static final ChartFeatures OFF = new ChartFeatures(false, false, false);
    private static final List<IndicatorConfiguration> RSI = List.of(new IndicatorConfiguration("rsi", "RSI", Map.of()));

    private final ReplayService service = mock(ReplayService.class);
    private final ReplayDates dates = mock(ReplayDates.class);

    private ReplayController replay(ChartFeatures features) {
        when(dates.requireReplayable(any(), anyString(), anyString())).thenAnswer(call -> call.getArgument(0));
        return new ReplayController(features, service, dates);
    }

    private static ReplayController.RevealSlotRequest slot(String symbol, String interval) {
        return new ReplayController.RevealSlotRequest(symbol, interval, RSI);
    }

    @Test
    void replayEndpointsAreNotFoundWhileReplayIsOff() {
        ReplayController controller = replay(OFF);
        assertNotFound(() -> controller.reveal(new ReplayController.RevealRequest("2024-03-13", "2024-03-20",
                List.of(slot("AAPL", "1d")))));
        assertNotFound(() -> controller.indicators(new ReplayController.IndicatorsRequest("2024-03-13", List.of())));
        // Even an invalid request learns nothing more than 404.
        assertNotFound(() -> controller.reveal(null));
        verifyNoInteractions(service);
    }

    @Test
    void revealChecksEveryInputBeforeReadingAnything() {
        ReplayController controller = replay(ON);
        assertRejected(() -> controller.reveal(null), "A reveal request is required.");
        assertRejected(() -> controller.reveal(new ReplayController.RevealRequest("2024-02-30", "2024-03-20",
                List.of(slot("AAPL", "1d")))), "Invalid replay date.");
        assertRejected(() -> controller.reveal(new ReplayController.RevealRequest("2024-03-13", "1710892800",
                List.of(slot("AAPL", "1d")))), "Invalid replay date.");
        assertRejected(() -> controller.reveal(new ReplayController.RevealRequest("2024-03-13", "2024-03-13",
                List.of(slot("AAPL", "1d")))), "The reveal must end after the replay day.");
        assertRejected(() -> controller.reveal(new ReplayController.RevealRequest("2024-03-13", "2024-03-20",
                List.of())), "A replay request covers one to three charts.");
        assertRejected(() -> controller.reveal(new ReplayController.RevealRequest("2024-03-13", "2024-03-20",
                List.of(slot("AAPL", "1d"), slot("MSFT", "1d"), slot("SPY", "1wk"), slot("QQQ", "1mo")))),
                "A replay request covers one to three charts.");
        List<ReplayController.RevealSlotRequest> withNull = new ArrayList<>();
        withNull.add(null);
        assertRejected(() -> controller.reveal(new ReplayController.RevealRequest("2024-03-13", "2024-03-20", withNull)),
                "A replay request covers one to three charts.");
        assertRejected(() -> controller.reveal(new ReplayController.RevealRequest("2024-03-13", "2024-03-20",
                List.of(slot("AAPL", "15min")))), "Daily, weekly or monthly candles only.");
        assertThatThrownBy(() -> controller.reveal(new ReplayController.RevealRequest("2024-03-13", "2024-03-20",
                List.of(slot("<script>", "1d"))))).isInstanceOf(IllegalArgumentException.class);
        verifyNoInteractions(service);
    }

    @Test
    void revealServesUpToThreeChartsWithTheirDatesChecked() {
        ReplayController controller = replay(ON);
        when(service.reveal(any(), any(), any())).thenAnswer(call -> {
            ReplayService.RevealSlot slot = call.getArgument(2);
            return new ReplayService.RevealedSlot(slot.symbol(), slot.interval(), "2024-03-20", false, List.of(), List.of(), List.of());
        });
        var response = controller.reveal(new ReplayController.RevealRequest(" 2024-03-13 ", "2024-03-20",
                List.of(slot("aapl", "1d"), slot("MSFT", "1wk"), slot("spy", "1mo"))));

        assertThat(response.asOf()).isEqualTo("2024-03-13");
        assertThat(response.until()).isEqualTo("2024-03-20");
        assertThat(response.slots()).extracting(ReplayService.RevealedSlot::symbol).containsExactly("AAPL", "MSFT", "SPY");
        LocalDate asOf = LocalDate.of(2024, 3, 13);
        LocalDate until = LocalDate.of(2024, 3, 20);
        verify(dates).requireReplayable(asOf, "AAPL", "1d");
        verify(dates).requireReplayable(until, "AAPL", "1d");
        verify(dates).requireReplayable(until, "SPY", "1mo");
        verify(service).reveal(asOf, until, new ReplayService.RevealSlot("AAPL", "1d", RSI));
        verify(service).reveal(asOf, until, new ReplayService.RevealSlot("MSFT", "1wk", RSI));
        verify(service).reveal(asOf, until, new ReplayService.RevealSlot("SPY", "1mo", RSI));
    }

    @Test
    void batchedRecalculationChecksEveryChart() {
        ReplayController controller = replay(ON);
        when(service.indicatorsAsOf(any(), any())).thenReturn(new IndicatorBatchView("1d", List.of()));
        assertRejected(() -> controller.indicators(null), "An indicator request is required.");
        assertRejected(() -> controller.indicators(new ReplayController.IndicatorsRequest("2024-03-13", null)),
                "A replay request covers one to three charts.");
        assertRejected(() -> controller.indicators(new ReplayController.IndicatorsRequest("2024-03-13", List.of(
                new ReplayController.IndicatorSlotRequest("AAPL", "60min", null, null, null, null, RSI)))),
                "Daily, weekly or monthly candles only.");

        var response = controller.indicators(new ReplayController.IndicatorsRequest("2024-03-13", List.of(
                new ReplayController.IndicatorSlotRequest("aapl", "1d", 100L, 200L, 150L, 190L, RSI),
                new ReplayController.IndicatorSlotRequest("MSFT", "1wk", null, null, null, null, null))));

        assertThat(response.slots()).hasSize(2);
        LocalDate asOf = LocalDate.of(2024, 3, 13);
        verify(service).indicatorsAsOf(asOf, new ReplayService.IndicatorSlot("AAPL", "1d", 100L, 200L, 150L, 190L, RSI));
        verify(service).indicatorsAsOf(asOf, new ReplayService.IndicatorSlot("MSFT", "1wk", null, null, null, null, null));
        verify(dates, times(1)).requireReplayable(asOf, "MSFT", "1wk");
    }

    @Test
    void asOfOnTheStockEndpointsIsNotFoundWhileReplayIsOff() {
        MarketDataService marketData = mock(MarketDataService.class);
        ChartTechnicalIndicatorService indicators = mock(ChartTechnicalIndicatorService.class);
        CorporateActionService corporateActions = mock(CorporateActionService.class);
        for (ChartFeatures features : new ChartFeatures[]{null, OFF}) {
            ChartController controller = chartController(marketData, indicators, corporateActions, features);
            assertNotFound(() -> controller.getHistoricalCandles("AAPL", "1d", null, 100, "2024-03-13", null));
            // The switch is checked first: an invalid interval or date with asOf is 404 too.
            assertNotFound(() -> controller.getHistoricalCandles("AAPL", "15min", null, 100, "not-a-date", null));
            assertNotFound(() -> controller.getSplits("AAPL", "1d", "2024-03-13"));
            assertNotFound(() -> controller.getChartIndicators("AAPL", "1d",
                    new IndicatorBatchRequest(null, null, null, null, RSI, "2024-03-13")));
        }
        verifyNoInteractions(marketData, indicators, corporateActions);
    }

    @Test
    void asOfOnTheStockEndpointsTakesDailyWeeklyAndMonthlyCandlesOnly() {
        MarketDataService marketData = mock(MarketDataService.class);
        ChartTechnicalIndicatorService indicators = mock(ChartTechnicalIndicatorService.class);
        CorporateActionService corporateActions = mock(CorporateActionService.class);
        ChartController controller = chartController(marketData, indicators, corporateActions, ON);
        assertRejected(() -> controller.getHistoricalCandles("AAPL", "15min", null, 100, "2024-03-13", null),
                "Daily, weekly or monthly candles only.");
        assertRejected(() -> controller.getSplits("AAPL", "60min", "2024-03-13"), "Daily, weekly or monthly candles only.");
        assertRejected(() -> controller.getChartIndicators("AAPL", "1min",
                new IndicatorBatchRequest(null, null, null, null, RSI, "2024-03-13")), "Daily, weekly or monthly candles only.");
        assertRejected(() -> controller.getHistoricalCandles("AAPL", "1d", null, 100, "2024-3-13", null), "Invalid replay date.");
        verifyNoInteractions(marketData, indicators, corporateActions);

        when(marketData.loadCandlePageAsOf(eq("AAPL"), eq("1wk"), eq(null), eq(100), any(Long.class)))
                .thenReturn(new MarketDataService.CandlePage(List.of(), null, false, MarketDataService.CandleSource.CACHE, null));
        controller.getHistoricalCandles("aapl", "1wk", null, 100, "2024-03-13", null);
        // Weekly bars as of Wednesday 2024-03-13 stop before that week's Monday.
        verify(marketData).loadCandlePageAsOf("AAPL", "1wk", null, 100, LocalDate.of(2024, 3, 11)
                .atStartOfDay(java.time.ZoneOffset.UTC).toEpochSecond());
        verify(marketData, times(0)).loadCandlePage(anyString(), anyString(), any(), org.mockito.ArgumentMatchers.anyInt());
    }

    @Test
    void signalOverlaysAsOfADayAreNotFoundWhileReplayIsOffWhateverTheOtherInputs() {
        var ranges = new org.example.stockwatch247.service.ReplayPatternRanges(OFF, dates, null, null, null);
        ChartController charts = chartController(mock(MarketDataService.class), mock(ChartTechnicalIndicatorService.class),
                mock(CorporateActionService.class), OFF);
        charts.configureReplayOverlays(ranges);
        var candlesticks = new HistoricalCandlestickController(
                mock(org.example.stockwatch247.service.HistoricalCandlestickService.class));
        candlesticks.configureReplayOverlays(ranges);
        var hierarchy = new ElliottWaveHierarchyController(
                mock(org.example.stockwatch247.service.ElliottWaveHierarchyService.class));
        hierarchy.configureReplayOverlays(ranges);
        long to = 128L * 86_400 - 1;
        assertNotFound(() -> charts.getElliottRangeAsOf("AAPL", "1d", 1, to, "2024-03-13", null));
        assertNotFound(() -> charts.getElliottCandidateRangeAsOf("AAPL", "1d", 1, to, "2024-03-13", null));
        assertNotFound(() -> charts.getHarmonicRangeAsOf("AAPL", "1d", 1, to, "2024-03-13", null));
        assertNotFound(() -> candlesticks.historicalCandlestickRangeAsOf("AAPL", "1d", 1, to, "2024-03-13", null));
        assertNotFound(() -> hierarchy.hierarchyAsOf("AAPL", "2024-03-13", null));
        // Invalid input learns nothing either: the switch is checked first.
        assertNotFound(() -> charts.getHarmonicRangeAsOf("not a symbol!", "1h", 5, 1, "yesterday", null));
        assertNotFound(() -> candlesticks.historicalCandlestickRangeAsOf("not a symbol!", "1h", 5, 1, "yesterday", null));
        assertNotFound(() -> hierarchy.hierarchyAsOf("not a symbol!", "yesterday", null));
    }

    @Test
    void signalOverlaysAsOfADayCheckTheirInputsWhileReplayIsOn() {
        var ranges = new org.example.stockwatch247.service.ReplayPatternRanges(ON, dates, null, null, null);
        ChartController charts = chartController(mock(MarketDataService.class), mock(ChartTechnicalIndicatorService.class),
                mock(CorporateActionService.class), ON);
        charts.configureReplayOverlays(ranges);
        long to = 128L * 86_400 - 1;
        assertRejected(() -> charts.getHarmonicRangeAsOf("AAPL", "1h", 1, to, "2024-03-13", null),
                "Daily, weekly or monthly candles only.");
        assertRejected(() -> charts.getHarmonicRangeAsOf("AAPL", "1d", 5, to, "2024-03-13", null),
                "Pattern ranges are requested in aligned chunks.");
        assertThatThrownBy(() -> charts.getHarmonicRangeAsOf("AAPL", "1d", 1, to, "13/03/2024", null))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private ChartController chartController(MarketDataService marketData, ChartTechnicalIndicatorService indicators,
                                            CorporateActionService corporateActions, ChartFeatures features) {
        ChartController controller = new ChartController(mock(CandleRepository.class), mock(LivePricingService.class), marketData,
                mock(StockAssetRepository.class), mock(TwelveDataService.class), mock(YahooFinanceService.class),
                new TechnicalIndicatorEnrichmentService(), new ElliottWaveDetectionService());
        org.springframework.test.util.ReflectionTestUtils.setField(controller, "chartTechnicalIndicatorService", indicators);
        org.springframework.test.util.ReflectionTestUtils.setField(controller, "corporateActionService", corporateActions);
        if (features != null) {
            when(dates.requireReplayable(any(), anyString(), anyString())).thenAnswer(call -> call.getArgument(0));
            controller.configureReplay(features, dates);
        }
        return controller;
    }

    private static void assertNotFound(org.assertj.core.api.ThrowableAssert.ThrowingCallable call) {
        assertThatThrownBy(call).isInstanceOfSatisfying(ResponseStatusException.class,
                exception -> assertThat(exception.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND));
    }

    private static void assertRejected(org.assertj.core.api.ThrowableAssert.ThrowingCallable call, String message) {
        assertThatThrownBy(call).isInstanceOf(IllegalArgumentException.class).hasMessage(message);
    }
}
