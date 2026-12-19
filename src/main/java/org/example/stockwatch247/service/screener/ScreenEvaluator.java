package org.example.stockwatch247.service.screener;

import org.example.stockwatch247.model.Candle;
import org.example.stockwatch247.model.StockAsset;
import org.example.stockwatch247.model.enums.MarketDataProvider;
import org.example.stockwatch247.model.enums.TimeInterval;
import org.example.stockwatch247.repository.CandleRepository;
import org.example.stockwatch247.service.CandleCompletionService;
import org.example.stockwatch247.service.ChartTechnicalIndicatorService;
import org.example.stockwatch247.service.ElliottAlertInputs;
import org.example.stockwatch247.service.HomeStocksService;
import org.example.stockwatch247.service.customalert.CustomAlertEvaluator;
import org.example.stockwatch247.service.customalert.CustomAlertFactsLoader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

/**
 * Evaluates one screen rule on a group of stocks as of one trading day, from stored data only
 * (docs/market-screener-plan.md §1.3–1.7, §2.5–2.6). It never calls a market data provider and never runs a pattern
 * detector: scans come from the shared analysis store, and a stock whose scan is not stored is reported as not
 * prepared. A stock that cannot be evaluated is reported with the reason, never as "no match".
 */
@Component
public class ScreenEvaluator {
    private static final Logger log = LoggerFactory.getLogger(ScreenEvaluator.class);
    /** Failing dates named for a stock whose rows fail the source rule. */
    private static final int NAMED_DATES = 5;

    private final CustomAlertFactsLoader facts;
    private final ScreenCandleLoader loader;
    private final CandleRepository candles;
    private final CandleCompletionService completion;
    private final JdbcTemplate jdbc;

    public ScreenEvaluator(CustomAlertFactsLoader facts, ScreenCandleLoader loader, CandleRepository candles,
                           CandleCompletionService completion, JdbcTemplate jdbc) {
        this.facts = facts;
        this.loader = loader;
        this.candles = candles;
        this.completion = completion;
        this.jdbc = jdbc;
    }

    /**
     * Which stored rows a screen may read (plan §2.5): Twelve Data rows always; rows stored before sources were
     * recorded (null) only on a person's own watchlist; Yahoo Finance rows never, since its terms forbid building a
     * database from its data.
     */
    public enum Universe {
        INDEX, WATCHLIST;

        public boolean accepts(MarketDataProvider source) {
            return source == MarketDataProvider.TWELVE_DATA || source == null && this == WATCHLIST;
        }
    }

    /** How a stock came out. Only CHECKED stocks were evaluated; the others say why not. */
    public enum MemberStatus {
        CHECKED,
        /** No daily candles are stored. */
        MISSING,
        /** Its newest candle before the cut is older than the screen's day. */
        STALE,
        /** Some rows the rule reads come from a source screens cannot use. */
        SOURCE,
        /** Fewer candles than the rule's indicators need. */
        NEEDS_HISTORY,
        /** A pattern scan or the outlook of the screen's day is not stored for it. */
        NOT_PREPARED,
        /** It already has a newer candle, so the screen's day has no pattern scan any more. */
        NEWER_DATA,
        /** A condition or an indicator could not be worked out. */
        UNAVAILABLE,
        /**
         * A weekly indicator reads stored weekly candles that end before the screen day's week (plan §1.4): its value
         * would be a week old.
         */
        WEEKLY_OUTDATED,
        /** As {@link #WEEKLY_OUTDATED}, for monthly candles and the screen day's month. */
        MONTHLY_OUTDATED
    }

    /**
     * One stock's outcome. {@code details} names what the status is about: failing dates, missing families,
     * unavailable conditions or the candles needed. {@code result}, {@code close} and {@code changePercent} (the
     * screen day's close and its change from the close before) are set for CHECKED stocks; {@code micros} is the time
     * its evaluation took, its rows already loaded.
     */
    public record MemberResult(String symbol, MemberStatus status, boolean matched, LocalDate lastData, List<String> details,
                               CustomAlertEvaluator.Result result, Double close, Double changePercent, Integer signalAge,
                               List<Double> recentCloses, long micros) {
        public MemberResult {
            details = List.copyOf(details);
            recentCloses = recentCloses == null ? List.of() : List.copyOf(recentCloses);
        }

        public boolean checked() {
            return status == MemberStatus.CHECKED;
        }

        MemberResult timed(long micros) {
            return new MemberResult(symbol, status, matched, lastData, details, result, close, changePercent, signalAge, recentCloses,
                    micros);
        }
    }

    /**
     * Counts a run reports in its log line and the benchmark reads; {@code evaluated} stocks reached the rule (they
     * were not missing, stale, on a refused source or short of history), so they read every family it uses.
     */
    public record Stats(int members, int checked, int matched, int evaluated, long rowsRead, int storeHits, int storeMisses,
                        long millis) { }

    public record RunResult(LocalDate dataDay, List<MemberResult> members, Stats stats) { }

    /**
     * Evaluates {@code rule} at {@code dataDay} for each member. {@code outlooks} gives each symbol's prepared outlook
     * of that day, or null (outlook conditions are then not prepared).
     */
    public RunResult run(ScreenRules.ScreenRule rule, Universe universe, LocalDate dataDay, Collection<StockAsset> members,
                         Function<String, CustomAlertEvaluator.OutlookFact> outlooks) {
        long started = System.nanoTime();
        long cutoff = ScreenDataDay.cutoff(dataDay);
        long completedBefore = completion.firstIncompleteCandleTimestamp(TimeInterval.DAILY);
        Map<String, StockAsset> bySymbol = new LinkedHashMap<>();
        for (StockAsset asset : members) bySymbol.putIfAbsent(asset.getTickerSymbol().toUpperCase(Locale.ROOT), asset);
        Map<String, ScreenCandleLoader.MemberRows> rows = loader.load(bySymbol.keySet(), cutoff, completedBefore,
                facts.patternInputCandles(TimeInterval.DAILY));
        Run run = new Run(rule, universe, dataDay, cutoff, outlooks == null ? symbol -> null : outlooks);
        List<MemberResult> results = new ArrayList<>(bySymbol.size());
        long rowsRead = 0;
        for (Map.Entry<String, StockAsset> member : bySymbol.entrySet()) {
            ScreenCandleLoader.MemberRows memberRows = rows.get(member.getKey());
            rowsRead += memberRows.rows().size();
            long memberStarted = System.nanoTime();
            MemberResult result = evaluate(run, member.getValue(), member.getKey(), memberRows);
            results.add(result.timed(java.util.concurrent.TimeUnit.NANOSECONDS.toMicros(System.nanoTime() - memberStarted)));
        }
        int checked = (int) results.stream().filter(MemberResult::checked).count();
        int matched = (int) results.stream().filter(MemberResult::matched).count();
        Stats stats = new Stats(results.size(), checked, matched, run.evaluated, rowsRead + run.externalRows, run.storeHits, run.storeMisses,
                java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
        log.info("Screen run rule={} universe={} day={} members={} checked={} matched={} rows={} storeHits={} storeMisses={} ms={}",
                rule.hash().substring(0, 12), universe, dataDay, stats.members(), checked, matched, stats.rowsRead(),
                stats.storeHits(), stats.storeMisses(), stats.millis());
        return new RunResult(dataDay, List.copyOf(results), stats);
    }

    MemberResult evaluate(Run run, StockAsset asset, String symbol, ScreenCandleLoader.MemberRows memberRows) {
        ScreenRules.ScreenRule rule = run.rule();
        List<Candle> rows = memberRows.rows();
        if (rows.isEmpty()) return result(symbol, MemberStatus.MISSING, null, List.of());
        LocalDate lastData = ScreenDataDay.dayOf(rows.getLast().getTimestamp());
        if (!ScreenDataDay.fresh(rows.getLast().getTimestamp(), run.dataDay())) {
            return result(symbol, MemberStatus.STALE, lastData, List.of());
        }
        List<String> failing = failingDates(rows, run.universe(), rows.getFirst().getTimestamp(), Long.MAX_VALUE);
        if (!failing.isEmpty()) return result(symbol, MemberStatus.SOURCE, lastData, failing);
        if (rule.usesPatterns() && ScreenDataDay.newer(memberRows.newestCompleted(), run.dataDay())) {
            return result(symbol, MemberStatus.NEWER_DATA, lastData, List.of());
        }
        CustomAlertEvaluator.OutlookFact outlook = rule.usesOutlook() ? run.outlooks().apply(symbol) : null;
        if (rule.usesOutlook() && outlook == null) return result(symbol, MemberStatus.NOT_PREPARED, lastData, List.of("OUTLOOK"));

        MemberReads reads = new MemberReads(run, outlook);
        CustomAlertFactsLoader.StockData data = facts.forScreen(asset, rows, run.cutoff(), reads);
        List<Candle> series = data.candles();
        if (series.size() < rule.warmUpCandles()) {
            return result(symbol, MemberStatus.NEEDS_HISTORY, lastData, List.of(String.valueOf(rule.warmUpCandles())));
        }
        if (!ScreenDataDay.dayOf(series.getLast().getTimestamp()).equals(run.dataDay())) {
            // The screen day's row has no usable close.
            return result(symbol, MemberStatus.UNAVAILABLE, lastData, List.of("PRICE"));
        }
        if (rule.families().contains("ELLIOTT_WAVE")) {
            // Wave counts also read the hourly candles of the same span (decision 9).
            String child = ElliottAlertInputs.childApiInterval(TimeInterval.DAILY);
            if (child != null) {
                List<String> hourly = failingRows(symbol, child, run.universe(), series.getFirst().getTimestamp(), run.cutoff());
                if (!hourly.isEmpty()) return result(symbol, MemberStatus.SOURCE, lastData, hourly);
            }
        }

        // Every indicator the rule reads, computed in one batch before evaluating (as checks and the preview do).
        run.evaluated++;
        data.prepare(rule.definition().operands(), rule.definition().lookbackCandles() + 1);
        CustomAlertEvaluator.Result evaluated = CustomAlertEvaluator.evaluate(rule.definition(), data.forOwner(null), series.size() - 1);
        int misses = data.notPreparedFamilies().size();
        run.storeMisses += misses;
        run.storeHits += rule.families().size() - misses;
        if (misses > 0) return result(symbol, MemberStatus.NOT_PREPARED, lastData, List.copyOf(data.notPreparedFamilies()));
        List<String> external = reads.failingExternalRows(series.getFirst().getTimestamp());
        if (!external.isEmpty()) return result(symbol, MemberStatus.SOURCE, lastData, external);
        // The not-checked list shows the newest weekly or monthly candle: the daily ones are current.
        MemberReads.Outdated outdated = reads.outdatedPeriods(run.dataDay());
        if (outdated != null) return result(symbol, outdated.status(), outdated.newest(), List.of());
        List<String> unavailable = new ArrayList<>(data.failedIndicators());
        for (CustomAlertEvaluator.ConditionResult condition : evaluated.conditions()) {
            if (Boolean.TRUE.equals(condition.facts().get("unavailable"))) unavailable.add(condition.id());
        }
        if (!unavailable.isEmpty()) return result(symbol, MemberStatus.UNAVAILABLE, lastData, unavailable);
        Double close = series.getLast().getClosePrice();
        Double previous = series.size() < 2 ? null : series.get(series.size() - 2).getClosePrice();
        Double change = close == null || previous == null || previous == 0 ? null : (close / previous - 1) * 100;
        return new MemberResult(symbol, MemberStatus.CHECKED, evaluated.matched(), lastData, List.of(), evaluated, close, change,
                signalAge(series, latestSignal(evaluated)), recentCloses(series), 0);
    }

    /**
     * When the newest signal among the passed conditions happened: a pattern's detection or confirmation, a divergence's
     * confirmation, or the candle a window condition held on. Null when no passed condition says.
     */
    static Long latestSignal(CustomAlertEvaluator.Result result) {
        Long latest = null;
        for (CustomAlertEvaluator.ConditionResult condition : result.conditions()) {
            if (!condition.passed()) continue;
            for (String key : List.of("detectedAt", "confirmedAt", "at")) {
                if (condition.facts().get(key) instanceof Number number) {
                    long at = number.longValue();
                    if (latest == null || at > latest) latest = at;
                }
            }
        }
        return latest;
    }

    /** PR G: the closes a row's sparkline draws, as the watchlist's (the last 30 with a price). */
    static List<Double> recentCloses(List<Candle> series) {
        List<Double> closes = new ArrayList<>();
        for (int index = Math.max(0, series.size() - HomeStocksService.SPARKLINE_CLOSES); index < series.size(); index++) {
            Double close = series.get(index).getClosePrice();
            if (close != null && Double.isFinite(close)) closes.add(close);
        }
        return closes;
    }

    /** Candles that closed after the signal's: 0 when it is the latest close. */
    static Integer signalAge(List<Candle> series, Long signalAt) {
        if (signalAt == null) return null;
        int age = 0;
        for (int index = series.size() - 1; index >= 0 && series.get(index).getTimestamp() > signalAt; index--) age++;
        return age;
    }

    private static MemberResult result(String symbol, MemberStatus status, LocalDate lastData, List<String> details) {
        return new MemberResult(symbol, status, false, lastData, details, null, null, null, null, List.of(), 0);
    }

    /** Days of {@code rows} from {@code from} on and before {@code before} whose source the universe does not accept. */
    static List<String> failingDates(List<Candle> rows, Universe universe, long from, long before) {
        List<String> failing = new ArrayList<>();
        for (Candle row : rows) {
            long timestamp = row.getTimestamp();
            if (timestamp < from || timestamp >= before || universe.accepts(row.getSource())) continue;
            if (failing.size() == NAMED_DATES) break;
            failing.add(ScreenDataDay.dayOf(timestamp).toString());
        }
        return failing;
    }

    private List<String> failingRows(String symbol, String interval, Universe universe, long from, long before) {
        String rejected = universe == Universe.INDEX ? "(source is null or source <> 'TWELVE_DATA')" : "source = 'YAHOO_FINANCE'";
        return jdbc.query("select timestamp from candles where symbol = ? and time_interval = ? and timestamp >= ? and timestamp < ? and "
                        + rejected + " order by timestamp limit " + NAMED_DATES,
                (result, row) -> ScreenDataDay.dayOf(result.getLong(1)).toString(), symbol, interval, from, before);
    }

    /** State shared by one run's members: stored series of comparison symbols and higher timeframes, read once. */
    static final class Run {
        private final ScreenRules.ScreenRule rule;
        private final Universe universe;
        private final LocalDate dataDay;
        private final long cutoff;
        private final Function<String, CustomAlertEvaluator.OutlookFact> outlooks;
        private final Map<String, List<Candle>> stored = new ConcurrentHashMap<>();
        private long externalRows;
        private int evaluated;
        private int storeHits;
        private int storeMisses;

        Run(ScreenRules.ScreenRule rule, Universe universe, LocalDate dataDay, long cutoff,
            Function<String, CustomAlertEvaluator.OutlookFact> outlooks) {
            this.rule = rule;
            this.universe = universe;
            this.dataDay = dataDay;
            this.cutoff = cutoff;
            this.outlooks = outlooks;
        }

        ScreenRules.ScreenRule rule() { return rule; }
        Universe universe() { return universe; }
        LocalDate dataDay() { return dataDay; }
        long cutoff() { return cutoff; }
        Function<String, CustomAlertEvaluator.OutlookFact> outlooks() { return outlooks; }
    }

    /** One member's reads: stored rows of other symbols and timeframes it used, so their sources can be checked. */
    private final class MemberReads implements CustomAlertFactsLoader.ScreenReads {
        private final Run run;
        private final CustomAlertEvaluator.OutlookFact outlook;
        private final Map<String, Long> readUpTo = new HashMap<>();

        MemberReads(Run run, CustomAlertEvaluator.OutlookFact outlook) {
            this.run = run;
            this.outlook = outlook;
        }

        @Override
        public ChartTechnicalIndicatorService.StoredCandles stored() {
            return (symbol, interval, to) -> {
                String key = symbol.toUpperCase(Locale.ROOT) + "|" + interval;
                List<Candle> all = run.stored.computeIfAbsent(key, ignored -> {
                    List<Candle> loaded = candles.findBySymbolAndTimeIntervalAndTimestampLessThanEqualOrderByTimestampAsc(
                            symbol.toUpperCase(Locale.ROOT), interval, run.cutoff() - 1);
                    run.externalRows += loaded.size();
                    return List.copyOf(loaded);
                });
                long limit = to == null ? Long.MAX_VALUE : to;
                readUpTo.merge(key, limit, Math::max);
                int end = 0;
                while (end < all.size() && all.get(end).getTimestamp() <= limit) end++;
                return all.subList(0, end);
            };
        }

        @Override
        public CustomAlertEvaluator.OutlookFact outlook() {
            return outlook;
        }

        /**
         * Whether a weekly or monthly series read ends before the period of {@code day}. A higher timeframe's value on a
         * daily candle is the one of the period before the candle's (the candle's own is still forming), and which period
         * that is comes from where the stored periods begin: without the day's own week, the value would be the week
         * before last. Null when every weekly and monthly series read reaches {@code day}'s period; a weekly series that
         * falls short is named before a monthly one.
         */
        Outdated outdatedPeriods(LocalDate day) {
            Outdated outdated = null;
            for (Map.Entry<String, Long> read : readUpTo.entrySet()) {
                String interval = read.getKey().substring(read.getKey().indexOf('|') + 1);
                LocalDate start = switch (interval) {
                    case "1wk" -> day.with(java.time.temporal.TemporalAdjusters.previousOrSame(java.time.DayOfWeek.MONDAY));
                    case "1mo" -> day.withDayOfMonth(1);
                    default -> null;
                };
                if (start == null) continue;
                Long newest = null;
                for (Candle row : run.stored.getOrDefault(read.getKey(), List.of())) {
                    if (row.getTimestamp() > read.getValue()) break;
                    newest = row.getTimestamp();
                }
                if (newest != null && newest >= start.atStartOfDay(java.time.ZoneOffset.UTC).toEpochSecond()) continue;
                LocalDate newestDay = newest == null ? null : ScreenDataDay.dayOf(newest);
                if ("1wk".equals(interval)) return new Outdated(MemberStatus.WEEKLY_OUTDATED, newestDay);
                outdated = new Outdated(MemberStatus.MONTHLY_OUTDATED, newestDay);
            }
            return outdated;
        }

        /** A weekly or monthly series that ends too early, and the day its newest candle begins (null: none stored). */
        record Outdated(MemberStatus status, LocalDate newest) { }

        /** Failing rows among those read, from the member's first candle on: "SYMBOL interval date". */
        List<String> failingExternalRows(long from) {
            List<String> failing = new ArrayList<>();
            for (Map.Entry<String, Long> read : readUpTo.entrySet()) {
                List<Candle> rows = run.stored.getOrDefault(read.getKey(), List.of());
                String label = read.getKey().replace('|', ' ');
                long before = read.getValue() == Long.MAX_VALUE ? Long.MAX_VALUE : read.getValue() + 1;
                for (String day : failingDates(rows, run.universe(), from, before)) {
                    if (failing.size() == NAMED_DATES) return failing;
                    failing.add(label + " " + day);
                }
            }
            return failing;
        }
    }
}
