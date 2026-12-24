package org.example.stockwatch247.service.screener;

import org.example.stockwatch247.model.StockAsset;
import org.example.stockwatch247.model.enums.TimeInterval;
import org.example.stockwatch247.repository.StockAssetRepository;
import org.example.stockwatch247.service.ElliottWaveDetectionService;
import org.example.stockwatch247.service.HarmonicPatternDetectionService;
import org.example.stockwatch247.service.HistoricalCandlestickService;
import org.example.stockwatch247.service.TwelveDataService;
import org.example.stockwatch247.service.YahooFinanceService;
import org.example.stockwatch247.service.chartindicator.ChartIndicatorCatalog;
import org.example.stockwatch247.service.customalert.CustomAlertEvaluator;
import org.example.stockwatch247.service.customalert.CustomAlertFactsLoader;
import org.example.stockwatch247.service.screener.ScreenEvaluator.MemberResult;
import org.example.stockwatch247.service.screener.ScreenEvaluator.MemberStatus;
import org.example.stockwatch247.service.screener.ScreenEvaluator.Universe;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.convention.TestBean;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.annotation.Transactional;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.function.Function;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockingDetails;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * Screens on synthetic stocks in this test's schema: why a stock is not checked, pattern scans read from the shared
 * store without running a detector or calling a provider, and the same answers as the alert preview's latest candle.
 */
@SpringBootTest(properties = {"alerts.schedule.enabled=false", "alerts.email.enabled=false", "custom-alerts.background-enabled=false",
        "insider-activity.schedule-enabled=false", "screener.test-context=evaluator"})
@Transactional
class ScreenEvaluatorIntegrationTest {
    /** A Friday; every synthetic history ends here unless a test says otherwise. */
    static final LocalDate DAY = LocalDate.of(2026, 11, 13);
    private static final String VALUE_RULE = ScreenRulesTest.RSI_BELOW_30.replace("BELOW", "ABOVE").replace("30}", "0}");
    private static final String PATTERN_RULE_FAMILIES = """
            {"id":"c1","kind":"PATTERN","negate":true,"family":"CANDLESTICK","direction":"ANY","patterns":[],
             "window":{"mode":"ANY","candles":3}},
            {"id":"c2","kind":"PATTERN","negate":true,"family":"HARMONIC_FORMATION","direction":"ANY","patterns":[],
             "window":{"mode":"ANY","candles":3}},
            {"id":"c3","kind":"PATTERN","negate":true,"family":"ELLIOTT_WAVE","direction":"ANY","patterns":[],
             "window":{"mode":"ANY","candles":3}},
            {"id":"c4","kind":"PATTERN","negate":true,"family":"ELLIOTT_WAVE","status":"UNDER_WAY","direction":"ANY","patterns":[],
             "window":{"mode":"ANY","candles":26}}""";

    @Autowired private ScreenEvaluator screens;
    @Autowired private CustomAlertFactsLoader facts;
    @Autowired private ChartIndicatorCatalog catalog;
    @Autowired private StockAssetRepository assets;
    @Autowired private JdbcTemplate jdbc;
    @jakarta.persistence.PersistenceContext private jakarta.persistence.EntityManager entityManager;

    /** How many stocks this test has made; JUnit starts every test with a new instance. */
    private int stocks;

    @MockitoBean private TwelveDataService twelveData;
    @MockitoBean private YahooFinanceService yahoo;
    @MockitoSpyBean private HistoricalCandlestickService candlesticks;
    @TestBean private ElliottWaveDetectionService elliott;
    @TestBean private HarmonicPatternDetectionService harmonics;

    static ElliottWaveDetectionService elliott() {
        return recordingCallsTo(ElliottWaveDetectionService.class, new ElliottWaveDetectionService());
    }

    static HarmonicPatternDetectionService harmonics() {
        return recordingCallsTo(HarmonicPatternDetectionService.class, new HarmonicPatternDetectionService());
    }

    /**
     * A detector that records what the app asks of it. A spy would also record, and keep, every call the detector makes
     * to its own helpers: 1.5 million for one candlestick scan of a stock, which filled the heap.
     */
    private static <T> T recordingCallsTo(Class<T> type, T detector) {
        return mock(type, delegatesTo(detector));
    }

    private ScreenRules.ScreenRule rule(String conditions) {
        return ScreenRules.parse(ScreenRulesTest.rule(conditions), catalog);
    }

    /** The next stock of a test, whose {@code count} weekday candles end on {@code last}: the same ones on every run. */
    private StockAsset stock(int count, LocalDate last, String source) {
        return stock("ZSC%05d".formatted(++stocks), count, last, source);
    }

    /** A stock whose {@code count} weekday candles end on {@code last}, on a random walk seeded with its symbol. */
    private StockAsset stock(String symbol, int count, LocalDate last, String source) {
        jdbc.update("insert into stock_assets (ticker_symbol, company_name, exchange, currency, instrument_type) values (?, ?, 'NASDAQ', 'USD', 'EQUITY')",
                symbol, symbol + " Inc.");
        List<LocalDate> days = new java.util.ArrayList<>();
        for (LocalDate day = last; days.size() < count; day = day.minusDays(1)) {
            if (day.getDayOfWeek() != DayOfWeek.SATURDAY && day.getDayOfWeek() != DayOfWeek.SUNDAY) days.addFirst(day);
        }
        Random random = new Random(symbol.hashCode());
        double close = 100;
        List<Object[]> rows = new java.util.ArrayList<>();
        for (LocalDate day : days) {
            double open = close;
            close = Math.max(5, open * (1 + random.nextGaussian() * 0.02));
            double high = Math.max(open, close) * (1 + Math.abs(random.nextGaussian()) * 0.006);
            double low = Math.min(open, close) * (1 - Math.abs(random.nextGaussian()) * 0.006);
            rows.add(new Object[]{symbol, day.atStartOfDay(ZoneOffset.UTC).toEpochSecond(), open, high, low, close,
                    1_000_000L + random.nextInt(500_000), source});
        }
        jdbc.batchUpdate("""
                insert into candles (symbol, time_interval, timestamp, open_price, high_price, low_price, close_price, volume, source, updated_at)
                values (?, '1d', ?, ?, ?, ?, ?, ?, ?, current_timestamp)
                """, rows);
        return assets.findByTickerSymbolIgnoreCase(symbol).orElseThrow();
    }

    private void setSource(StockAsset asset, LocalDate day, String source) {
        jdbc.update("update candles set source = ? where symbol = ? and time_interval = '1d' and timestamp = ?",
                source, asset.getTickerSymbol(), day.atStartOfDay(ZoneOffset.UTC).toEpochSecond());
    }

    /**
     * {@code count} weekly ("1wk", by their Monday) or monthly ("1mo", by their first day) candles of {@code asset},
     * the newest {@code back} periods before {@link #DAY}'s; each closes at 50 plus how many periods it is before DAY's.
     */
    private void periods(StockAsset asset, String interval, int count, int back) {
        LocalDate start = "1wk".equals(interval) ? DAY.with(java.time.temporal.TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
                : DAY.withDayOfMonth(1);
        List<Object[]> rows = new java.util.ArrayList<>();
        for (int periodsBack = back; periodsBack < back + count; periodsBack++) {
            LocalDate period = "1wk".equals(interval) ? start.minusWeeks(periodsBack) : start.minusMonths(periodsBack);
            double close = 50 + periodsBack;
            rows.add(new Object[]{asset.getTickerSymbol(), interval, period.atStartOfDay(ZoneOffset.UTC).toEpochSecond(), close, close + 1,
                    close - 1, close});
        }
        jdbc.batchUpdate("""
                insert into candles (symbol, time_interval, timestamp, open_price, high_price, low_price, close_price, volume, source, updated_at)
                values (?, ?, ?, ?, ?, ?, ?, 1000000, 'TWELVE_DATA', current_timestamp)
                """, rows);
    }

    private Map<String, MemberResult> screen(ScreenRules.ScreenRule rule, Universe universe, StockAsset... members) {
        entityManager.flush();
        entityManager.clear();
        return screens.run(rule, universe, DAY, List.of(members), null).members().stream()
                .collect(Collectors.toMap(MemberResult::symbol, Function.identity()));
    }

    @Test
    void aStockThatCannotBeCheckedSaysWhy() {
        StockAsset checked = stock(1_250, DAY, "TWELVE_DATA");
        StockAsset missing = stock(0, DAY, "TWELVE_DATA");
        StockAsset stale = stock(1_250, DAY.minusDays(1), "TWELVE_DATA");
        StockAsset yahooRow = stock(1_250, DAY, "TWELVE_DATA");
        setSource(yahooRow, DAY.minusDays(7), "YAHOO_FINANCE");
        StockAsset legacyRow = stock(1_250, DAY, "TWELVE_DATA");
        setSource(legacyRow, DAY.minusDays(7), null);
        StockAsset shortHistory = stock(150, DAY, "TWELVE_DATA");
        ScreenRules.ScreenRule ema = rule("""
                {"id":"c1","kind":"VALUE","subject":{"kind":"PRICE","field":"CLOSE"},"operator":"ABOVE",
                 "compare":{"kind":"INDICATOR","type":"EMA","parameters":{"period":200},"output":"value"}}""");

        Map<String, MemberResult> index = screen(ema, Universe.INDEX, checked, missing, stale, yahooRow, legacyRow, shortHistory);
        Map<String, MemberResult> watchlist = screen(ema, Universe.WATCHLIST, yahooRow, legacyRow);

        assertThat(index.get(checked.getTickerSymbol())).satisfies(result -> {
            assertThat(result.status()).isEqualTo(MemberStatus.CHECKED);
            assertThat(result.fallback()).isFalse();
        });
        assertThat(index.get(missing.getTickerSymbol()).status()).isEqualTo(MemberStatus.MISSING);
        assertThat(index.get(stale.getTickerSymbol())).satisfies(result -> {
            assertThat(result.status()).isEqualTo(MemberStatus.STALE);
            assertThat(result.lastData()).isEqualTo(DAY.minusDays(1));
        });
        // A Yahoo row is fallback data (decision of 2026-12-20): checked, and the result says so, on either screen.
        for (Map<String, MemberResult> screen : List.of(index, watchlist)) {
            assertThat(screen.get(yahooRow.getTickerSymbol())).satisfies(result -> {
                assertThat(result.status()).isEqualTo(MemberStatus.CHECKED);
                assertThat(result.fallback()).isTrue();
            });
            // A row stored before sources were recorded is read as it is.
            assertThat(screen.get(legacyRow.getTickerSymbol())).satisfies(result -> {
                assertThat(result.status()).isEqualTo(MemberStatus.CHECKED);
                assertThat(result.fallback()).isFalse();
            });
        }
        // EMA(200) settles over 600 candles; 150 are stored.
        assertThat(index.get(shortHistory.getTickerSymbol())).satisfies(result -> {
            assertThat(result.status()).isEqualTo(MemberStatus.NEEDS_HISTORY);
            assertThat(result.details()).containsExactly("600");
        });
        assertThat(index.values()).filteredOn(result -> !result.checked()).noneMatch(MemberResult::matched);
    }

    @Test
    void weeklyAndMonthlyIndicatorsReadCandlesThatReachTheScreenDaysWeekAndMonth() {
        StockAsset current = stock(1_250, DAY, "TWELVE_DATA");
        periods(current, "1wk", 60, 0);
        periods(current, "1mo", 24, 0);
        StockAsset lastWeek = stock(1_250, DAY, "TWELVE_DATA");
        periods(lastWeek, "1wk", 60, 1);
        periods(lastWeek, "1mo", 24, 1);
        StockAsset none = stock(1_250, DAY, "TWELVE_DATA");
        StockAsset yahooWeek = stock(1_250, DAY, "TWELVE_DATA");
        periods(yahooWeek, "1wk", 60, 0);
        LocalDate threeWeeksBack = LocalDate.of(2026, 10, 19);
        jdbc.update("update candles set source = 'YAHOO_FINANCE' where symbol = ? and time_interval = '1wk' and timestamp = ?",
                yahooWeek.getTickerSymbol(), threeWeeksBack.atStartOfDay(ZoneOffset.UTC).toEpochSecond());
        ScreenRules.ScreenRule weekly = rule("""
                {"id":"c1","kind":"VALUE","subject":{"kind":"PRICE","field":"CLOSE"},"operator":"ABOVE",
                 "compare":{"kind":"INDICATOR","type":"SMA","parameters":{"period":10,"timeframe":"1wk"},"output":"value"}}""");
        ScreenRules.ScreenRule monthly = rule("""
                {"id":"c1","kind":"VALUE","subject":{"kind":"PRICE","field":"CLOSE"},"operator":"ABOVE",
                 "compare":{"kind":"INDICATOR","type":"SMA","parameters":{"period":6,"timeframe":"1mo"},"output":"value"}}""");

        Map<String, MemberResult> byWeek = screen(weekly, Universe.INDEX, current, lastWeek, none, yahooWeek);
        Map<String, MemberResult> byMonth = screen(monthly, Universe.INDEX, current, lastWeek, none);

        // DAY's week is still forming, so its value is the average of the ten weeks before it: 51 to 60.
        assertThat(byWeek.get(current.getTickerSymbol())).satisfies(result -> {
            assertThat(result.status()).isEqualTo(MemberStatus.CHECKED);
            assertThat(((Number) result.result().conditions().getFirst().facts().get("compare")).doubleValue()).isCloseTo(55.5, within(1e-9));
        });
        // Without DAY's week the value would be the week before last's: not checked instead, with the newest week stored.
        assertThat(byWeek.get(lastWeek.getTickerSymbol())).satisfies(result -> {
            assertThat(result.status()).isEqualTo(MemberStatus.WEEKLY_OUTDATED);
            assertThat(result.lastData()).isEqualTo(LocalDate.of(2026, 11, 2));
        });
        assertThat(byWeek.get(none.getTickerSymbol())).satisfies(result -> {
            assertThat(result.status()).isEqualTo(MemberStatus.WEEKLY_OUTDATED);
            assertThat(result.lastData()).isNull();
        });
        // A Yahoo week among those read: checked as fallback data, with the same value.
        assertThat(byWeek.get(yahooWeek.getTickerSymbol())).satisfies(result -> {
            assertThat(result.status()).isEqualTo(MemberStatus.CHECKED);
            assertThat(result.fallback()).isTrue();
            assertThat(((Number) result.result().conditions().getFirst().facts().get("compare")).doubleValue()).isCloseTo(55.5, within(1e-9));
        });
        assertThat(byWeek.get(current.getTickerSymbol()).fallback()).isFalse();
        assertThat(byMonth.get(current.getTickerSymbol())).satisfies(result -> {
            assertThat(result.status()).isEqualTo(MemberStatus.CHECKED);
            assertThat(((Number) result.result().conditions().getFirst().facts().get("compare")).doubleValue()).isCloseTo(53.5, within(1e-9));
        });
        assertThat(byMonth.get(lastWeek.getTickerSymbol())).satisfies(result -> {
            assertThat(result.status()).isEqualTo(MemberStatus.MONTHLY_OUTDATED);
            assertThat(result.lastData()).isEqualTo(LocalDate.of(2026, 10, 1));
        });
        assertThat(byMonth.get(none.getTickerSymbol()).status()).isEqualTo(MemberStatus.MONTHLY_OUTDATED);
        verifyNoInteractions(twelveData, yahoo);
    }

    @Test
    void patternScansComeFromTheSharedStoreWithoutADetectorOrAProvider() {
        // The series CI ran out of memory on (2026-12-24), when a spy recorded every call inside the detector.
        StockAsset first = stock("ZSC0CFCA", 1_250, DAY, "TWELVE_DATA");
        StockAsset second = stock(1_250, DAY, "TWELVE_DATA");
        StockAsset ahead = stock(1_251, DAY.plusDays(3), "TWELVE_DATA");
        ScreenRules.ScreenRule patterns = rule(PATTERN_RULE_FAMILIES);

        // Other tests of this class share the detectors; Spring only resets the mocks it made itself.
        clearInvocations(elliott, harmonics);

        // Nothing stored yet: the families are not prepared, and nothing is computed to fill them.
        ScreenEvaluator.RunResult cold = screens.run(patterns, Universe.INDEX, DAY, List.of(first, second), null);
        assertThat(cold.members()).allSatisfy(result -> {
            assertThat(result.status()).isEqualTo(MemberStatus.NOT_PREPARED);
            assertThat(result.details()).containsExactlyInAnyOrder("CANDLESTICK", "HARMONIC_FORMATION", "ELLIOTT_WAVE");
        });
        verifyNoInteractions(candlesticks, elliott, harmonics);

        // The background job's factory-settings snapshot, as SharedAnalysisStore.snapshot makes it.
        for (StockAsset stock : List.of(first, second)) {
            entityManager.flush();
            entityManager.clear();
            CustomAlertFactsLoader.StockData data = facts.load(stock, TimeInterval.DAILY, null);
            data.evaluatesLatestOnly(true);
            data.warmSharedStore();
        }
        // Counted, not listed: a failure must not print them.
        assertThat(mockingDetails(elliott).getInvocations().size()).as("recorded Elliott detector calls").isBetween(1, 2_000);
        assertThat(mockingDetails(harmonics).getInvocations().size()).as("recorded harmonic detector calls").isBetween(1, 2_000);
        clearInvocations(candlesticks, elliott, harmonics);

        ScreenEvaluator.RunResult warm = screens.run(patterns, Universe.INDEX, DAY, List.of(first, second, ahead), null);

        Map<String, MemberResult> byStock = warm.members().stream().collect(Collectors.toMap(MemberResult::symbol, Function.identity()));
        assertThat(byStock.get(first.getTickerSymbol()).status()).isEqualTo(MemberStatus.CHECKED);
        assertThat(byStock.get(second.getTickerSymbol()).status()).isEqualTo(MemberStatus.CHECKED);
        // Its stored scan is of a newer candle than the screen's day.
        assertThat(byStock.get(ahead.getTickerSymbol()).status()).isEqualTo(MemberStatus.NEWER_DATA);
        assertThat(warm.stats().storeHits()).isEqualTo(2 * 3);
        assertThat(warm.stats().storeMisses()).isZero();
        verifyNoInteractions(candlesticks, elliott, harmonics, twelveData, yahoo);
    }

    @Test
    void aValueRuleStillChecksAStockWithNewerData() {
        StockAsset ahead = stock(1_251, DAY.plusDays(3), "TWELVE_DATA");

        assertThat(screen(rule(VALUE_RULE), Universe.INDEX, ahead).get(ahead.getTickerSymbol()).status())
                .isEqualTo(MemberStatus.CHECKED);
    }

    @Test
    void anOutlookConditionWithoutAPreparedOutlookIsNotPrepared() {
        StockAsset stock = stock(1_250, DAY, "TWELVE_DATA");
        ScreenRules.ScreenRule outlook = rule("""
                {"id":"c1","kind":"OUTLOOK","negate":true,"direction":"BUY","strength":"STRONG"}""");

        MemberResult result = screen(outlook, Universe.INDEX, stock).get(stock.getTickerSymbol());

        assertThat(result.status()).isEqualTo(MemberStatus.NOT_PREPARED);
        assertThat(result.details()).containsExactly("OUTLOOK");
    }

    /** The preview's answer on the latest candle: the alert's own facts loader, which reads the whole stored history. */
    private CustomAlertEvaluator.Result preview(ScreenRules.ScreenRule rule, StockAsset stock) {
        entityManager.flush();
        entityManager.clear();
        CustomAlertFactsLoader.StockData data = facts.load(stock, TimeInterval.DAILY, null);
        data.prepare(rule.definition().operands(), rule.definition().lookbackCandles() + 1);
        return CustomAlertEvaluator.evaluate(rule.definition(), data.forOwner(null), data.candles().size() - 1);
    }

    @Test
    void valueRulesGiveThePreviewsAnswersOnTheLatestCandle() {
        List<StockAsset> stocks = List.of(stock(1_400, DAY, "TWELVE_DATA"), stock(1_300, DAY, "TWELVE_DATA"),
                stock(1_210, DAY, "TWELVE_DATA"), stock(900, DAY, "TWELVE_DATA"));
        List<ScreenRules.ScreenRule> rules = List.of(
                rule(ScreenRulesTest.RSI_BELOW_30.replace("30}", "50}")),
                rule("""
                        {"id":"c1","kind":"VALUE","subject":{"kind":"INDICATOR","type":"SMA","parameters":{"period":50},"output":"value"},
                         "operator":"ABOVE","compare":{"kind":"INDICATOR","type":"SMA","parameters":{"period":200},"output":"value"}}"""),
                rule("""
                        {"id":"c1","kind":"VALUE","subject":{"kind":"INDICATOR","type":"MACD","parameters":{},"output":"macd"},
                         "operator":"ABOVE","compare":{"kind":"VALUE","value":0}}"""),
                rule("""
                        {"id":"c1","kind":"DIVERGENCE","negate":true,"swing":3,"minCandles":4,"maxCandles":30,"confirmWithin":5}"""));

        for (ScreenRules.ScreenRule rule : rules) {
            Map<String, MemberResult> screened = screen(rule, Universe.INDEX, stocks.toArray(StockAsset[]::new));
            for (StockAsset stock : stocks) {
                MemberResult result = screened.get(stock.getTickerSymbol());
                CustomAlertEvaluator.Result expected = preview(rule, stock);
                assertThat(result.status()).as(stock.getTickerSymbol() + " " + rule.canonicalJson()).isEqualTo(MemberStatus.CHECKED);
                assertThat(result.matched()).as(stock.getTickerSymbol() + " " + rule.canonicalJson()).isEqualTo(expected.matched());
                Object screenValue = result.result().conditions().getFirst().facts().get("value");
                Object previewValue = expected.conditions().getFirst().facts().get("value");
                if (screenValue instanceof Number screenNumber && previewValue instanceof Number previewNumber) {
                    // Indicators settle within the 1,199 rows a screen reads; the preview reads every stored row.
                    assertThat(screenNumber.doubleValue()).isCloseTo(previewNumber.doubleValue(), within(0.01));
                }
            }
        }
        verifyNoInteractions(twelveData, yahoo);
    }
}
