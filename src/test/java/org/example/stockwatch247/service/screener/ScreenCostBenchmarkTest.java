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
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assumptions.assumeThat;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * What one screen costs (docs/market-screener-plan.md §3.6), on the 271 stocks frozen in the local database's
 * {@code market_snapshot} schema by {@code ScheduledCheckBenchmarkTest} (daily candles up to 2 November 2026): the 45
 * with a candle on that day, copied into this test's schema as Twelve Data rows. Providers are mocked; any provider call or detector run fails it.
 * <p>
 * The shared store is first filled as the background job fills it (factory settings, latest candles). Each rule then
 * (the measured rules and every screenable example of the shared catalog) runs once to warm up and three times measured; the report gives milliseconds per stock (p50, p95, max), rows read,
 * the run's total and that total scaled to the 518 stocks of the three indexes. Pattern rules must read every family
 * of every evaluated stock from the store (hits = evaluated x families, no misses). Finally 20 stocks are compared
 * with the alert preview's answer on their latest candle.
 * <p>
 * Run alone, on mains power: {@code -DscreenBenchmark=true}, optionally {@code -DbenchmarkLabel=<name>},
 * {@code -DscreenStocks=<n>} and {@code -DscreenWarmLanes=4}. It commits to the test schema; reports go to
 * target/screen-cost-benchmark/.
 */
@SpringBootTest(properties = {
        "alerts.schedule.enabled=false", "alerts.email.enabled=false", "email-outbox.worker-enabled=false",
        "custom-alerts.background-enabled=false", "insider-activity.schedule-enabled=false",
        "twelve-data.api-key=", "twelve-data.base-url=http://127.0.0.1:9", "yahoo-finance.enabled=false",
        "insider-activity.api-ninjas.base-url=http://127.0.0.1:9",
        "congressional-activity.congress-invests.base-url=http://127.0.0.1:9"})
class ScreenCostBenchmarkTest {
    private static final String SNAPSHOT = "market_snapshot";
    private static final LocalDate DAY = LocalDate.of(2026, 11, 2);
    private static final long CUTOFF = LocalDate.of(2026, 11, 3).atStartOfDay(java.time.ZoneOffset.UTC).toEpochSecond();
    private static final int INDEX_STOCKS = 518;
    private static final Path OUTPUT = Path.of("target", "screen-cost-benchmark");

    @Autowired private ScreenEvaluator screens;
    @Autowired private CustomAlertFactsLoader facts;
    @Autowired private ChartIndicatorCatalog catalog;
    @Autowired private org.example.stockwatch247.service.customalert.CustomAlertExamples examples;
    @Autowired private StockAssetRepository assets;
    @Autowired private JdbcTemplate jdbc;

    @MockitoBean private TwelveDataService twelveData;
    @MockitoBean private YahooFinanceService yahoo;
    @MockitoBean private JavaMailSender mailSender;
    @MockitoSpyBean private HistoricalCandlestickService candlesticks;
    @MockitoSpyBean private ElliottWaveDetectionService elliott;
    @MockitoSpyBean private HarmonicPatternDetectionService harmonics;

    private final StringBuilder report = new StringBuilder();

    private void line(String format, Object... values) {
        String text = values.length == 0 ? format : String.format(java.util.Locale.ROOT, format, values);
        report.append(text).append('\n');
        System.out.println(text);
    }

    private static String condition(String body) {
        return "{\"id\":\"c1\"," + body + "}";
    }

    /** The measured rules, by name. */
    private Map<String, ScreenRules.ScreenRule> rules() {
        Map<String, String> json = new LinkedHashMap<>();
        json.put("RSI(14) < 30", ScreenRulesTest.RSI_BELOW_30);
        json.put("Golden cross", condition("""
                "kind":"VALUE","subject":{"kind":"INDICATOR","type":"SMA","parameters":{"period":50},"output":"value"},
                "operator":"CROSSES_ABOVE","compare":{"kind":"INDICATOR","type":"SMA","parameters":{"period":200},"output":"value"},
                "window":{"mode":"ANY","candles":5}"""));
        json.put("Bullish RSI divergence", condition("\"kind\":\"DIVERGENCE\",\"direction\":\"BULLISH\""));
        json.put("Candlestick (store)", condition("""
                "kind":"PATTERN","family":"CANDLESTICK","direction":"BULLISH","patterns":[],"window":{"mode":"ANY","candles":3}"""));
        json.put("Harmonic (store)", condition("""
                "kind":"PATTERN","family":"HARMONIC_FORMATION","direction":"ANY","patterns":[],"window":{"mode":"ANY","candles":3}"""));
        json.put("Elliott (store)", condition("""
                "kind":"PATTERN","family":"ELLIOTT_WAVE","direction":"ANY","patterns":[],"window":{"mode":"ANY","candles":3}"""));
        Map<String, ScreenRules.ScreenRule> rules = new LinkedHashMap<>();
        json.forEach((name, body) -> rules.put(name, ScreenRules.parse(ScreenRulesTest.rule(body), catalog)));
        // The screener's presets: every screenable example of the shared catalog.
        examples.screenable().forEach(example -> rules.put("Example " + example.id(), ScreenRules.parse(example.definition(), catalog)));
        return rules;
    }

    @Test
    @EnabledIfSystemProperty(named = "screenBenchmark", matches = "true")
    void screenCost() throws Exception {
        assumeThat(jdbc.queryForObject("select to_regclass('" + SNAPSHOT + ".candles') is not null", Boolean.class))
                .as("needs the frozen market snapshot of ScheduledCheckBenchmarkTest").isTrue();
        Files.createDirectories(OUTPUT);
        String label = System.getProperty("benchmarkLabel", "run");
        line("Screen cost benchmark '%s' on %s, day %s; %d processors", label, SNAPSHOT, DAY, Runtime.getRuntime().availableProcessors());

        List<StockAsset> members = copyInputs();
        warmStore(members);
        clearInvocations(candlesticks, elliott, harmonics);

        for (Map.Entry<String, ScreenRules.ScreenRule> entry : rules().entrySet()) {
            ScreenRules.ScreenRule rule = entry.getValue();
            screens.run(rule, ScreenEvaluator.Universe.INDEX, DAY, members, null);
            List<Long> micros = new ArrayList<>();
            long totalMillis = 0;
            ScreenEvaluator.RunResult last = null;
            for (int run = 0; run < 3; run++) {
                last = screens.run(rule, ScreenEvaluator.Universe.INDEX, DAY, members, null);
                totalMillis += last.stats().millis();
                last.members().forEach(member -> micros.add(member.micros()));
            }
            micros.sort(Long::compare);
            ScreenEvaluator.Stats stats = last.stats();
            double perRun = totalMillis / 3.0;
            line("%-36s p50 %6.1f ms  p95 %6.1f ms  max %7.1f ms | run %7.0f ms, %d rows | x%d stocks: %6.1f s | checked %d/%d, matched %d, store %d hits %d misses",
                    entry.getKey(), percentile(micros, 50) / 1000.0, percentile(micros, 95) / 1000.0, micros.getLast() / 1000.0,
                    perRun, stats.rowsRead(), INDEX_STOCKS, perRun / stats.members() * INDEX_STOCKS / 1000.0,
                    stats.checked(), stats.members(), stats.matched(), stats.storeHits(), stats.storeMisses());
            Map<ScreenEvaluator.MemberStatus, Long> statuses = new java.util.EnumMap<>(ScreenEvaluator.MemberStatus.class);
            last.members().forEach(member -> statuses.merge(member.status(), 1L, Long::sum));
            line("%-36s %s; examples: %s", "", statuses, last.members().stream().filter(member -> !member.checked()).limit(3)
                    .map(member -> member.symbol() + " " + member.status() + " " + member.lastData() + " " + member.details()).toList());
            if (rule.usesPatterns()) {
                assertThat(stats.storeMisses()).as(entry.getKey() + " store misses").isZero();
                assertThat(stats.storeHits()).as(entry.getKey() + " store hits").isEqualTo(stats.evaluated() * rule.families().size());
            }
        }
        verifyNoInteractions(candlesticks, elliott, harmonics, twelveData, yahoo);
        parity(members.subList(0, Math.min(20, members.size())));
        Files.writeString(OUTPUT.resolve(label + ".txt"), report.toString());
    }

    /** For value rules, the screen's answer equals the preview's on the latest candle (stocks checked by both). */
    private void parity(List<StockAsset> stocks) {
        int compared = 0;
        List<String> differences = new ArrayList<>();
        for (Map.Entry<String, ScreenRules.ScreenRule> entry : rules().entrySet()) {
            ScreenRules.ScreenRule rule = entry.getValue();
            if (rule.usesPatterns()) continue;
            for (ScreenEvaluator.MemberResult screened : screens.run(rule, ScreenEvaluator.Universe.INDEX, DAY, stocks, null).members()) {
                if (!screened.checked()) continue;
                StockAsset stock = assets.findByTickerSymbolIgnoreCase(screened.symbol()).orElseThrow();
                CustomAlertFactsLoader.StockData data = facts.load(stock, TimeInterval.DAILY, null);
                data.prepare(rule.definition().operands(), rule.definition().lookbackCandles() + 1);
                CustomAlertEvaluator.Result preview = CustomAlertEvaluator.evaluate(rule.definition(), data.forOwner(null),
                        data.candles().size() - 1);
                if (!preview.applicable()) continue;
                compared++;
                if (preview.matched() != screened.matched()) {
                    differences.add(entry.getKey() + " " + screened.symbol() + ": screen " + screened.matched() + " (value "
                            + screened.result().conditions().getFirst().facts().get("value") + "), preview " + preview.matched()
                            + " (value " + preview.conditions().getFirst().facts().get("value") + ")");
                }
            }
        }
        line("Parity with the preview: %d comparisons, %d different", compared, differences.size());
        differences.forEach(difference -> line("  %s", difference));
        assertThat(differences).isEmpty();
    }

    private static long percentile(List<Long> sorted, int percent) {
        if (sorted.isEmpty()) return 0;
        return sorted.get(Math.min(sorted.size() - 1, (int) Math.ceil(percent / 100.0 * sorted.size()) - 1));
    }

    /**
     * The snapshot's stocks with a candle on the screen's day (45 of 271: the others are listings whose stored
     * history ended earlier, which a screen reports as stale without evaluating), with their daily and hourly
     * candles marked as Twelve Data rows.
     */
    private List<StockAsset> copyInputs() {
        long started = System.nanoTime();
        List<String> symbols = jdbc.queryForList("""
                select c.symbol from market_snapshot.candles c join market_snapshot.stock_assets a on a.ticker_symbol = c.symbol
                where c.time_interval = '1d' and c.symbol not like 'ZZ%' and c.timestamp < ?
                group by c.symbol having count(*) >= 300 and max(c.timestamp) >= ? order by c.symbol
                limit ?
                """, String.class, CUTOFF, DAY.atStartOfDay(java.time.ZoneOffset.UTC).toEpochSecond(),
                Integer.getInteger("screenStocks", 100_000));
        String[] tickers = symbols.toArray(String[]::new);
        String schema = jdbc.queryForObject("select current_schema()", String.class);
        List<String> columns = jdbc.queryForList("""
                select t.column_name from information_schema.columns t
                join information_schema.columns s on s.table_schema = 'market_snapshot' and s.table_name = 'stock_assets'
                     and s.column_name = t.column_name
                where t.table_schema = ? and t.table_name = 'stock_assets' and t.column_name <> 'id' and t.is_generated = 'NEVER'
                order by t.ordinal_position
                """, String.class, schema);
        String names = String.join(", ", columns.stream().map(column -> '"' + column + '"').toList());
        jdbc.update("insert into stock_assets (" + names + ") select " + names + " from market_snapshot.stock_assets p"
                + " where p.ticker_symbol = any(?) and not exists (select 1 from stock_assets x where x.ticker_symbol = p.ticker_symbol)",
                (Object) tickers);
        int candles = jdbc.update("""
                insert into candles (symbol, time_interval, timestamp, open_price, high_price, low_price, close_price, volume, source, updated_at)
                select symbol, time_interval, timestamp, open_price, high_price, low_price, close_price, volume, 'TWELVE_DATA', updated_at
                from market_snapshot.candles where symbol = any(?) and time_interval in ('1d', '60min') and timestamp < ?
                """, tickers, CUTOFF);
        jdbc.execute("analyze candles, stock_assets");
        line("Copied %d candles of %d stocks in %.1f s", candles, symbols.size(), (System.nanoTime() - started) / 1e9);
        return symbols.stream().map(symbol -> assets.findByTickerSymbolIgnoreCase(symbol).orElseThrow()).toList();
    }

    /**
     * Each stock's factory-settings snapshot, as the shared store's background job makes it. The detector spies
     * record every call with its candles, so their records are cleared after each batch (between batches no lane
     * is calling them); kept for 271 stocks they filled an 8 GB heap.
     */
    private void warmStore(List<StockAsset> members) throws Exception {
        long started = System.nanoTime();
        int lanes = Integer.getInteger("screenWarmLanes", 4);
        ExecutorService pool = Executors.newFixedThreadPool(lanes);
        try {
            for (int from = 0; from < members.size(); from += lanes) {
                List<Future<?>> work = new ArrayList<>();
                for (StockAsset stock : members.subList(from, Math.min(members.size(), from + lanes))) {
                    work.add(pool.submit(() -> {
                        CustomAlertFactsLoader.StockData data = facts.load(stock, TimeInterval.DAILY, null);
                        data.evaluatesLatestOnly(true);
                        data.warmSharedStore();
                    }));
                }
                for (Future<?> future : work) future.get();
                clearInvocations(candlesticks, elliott, harmonics);
            }
        } finally {
            pool.shutdownNow();
        }
        line("Filled the shared store for %d stocks on %d lanes in %.1f s", members.size(), lanes, (System.nanoTime() - started) / 1e9);
    }
}
