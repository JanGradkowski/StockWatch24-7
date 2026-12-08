package org.example.stockwatch247.service.chartindicator;

import org.example.stockwatch247.model.Candle;
import org.example.stockwatch247.repository.CandleRepository;
import org.example.stockwatch247.service.ChartTechnicalIndicatorService;
import org.example.stockwatch247.service.ChartTechnicalIndicatorService.IndicatorBatchRequest;
import org.example.stockwatch247.service.ChartTechnicalIndicatorService.IndicatorConfiguration;
import org.example.stockwatch247.service.ChartTechnicalIndicatorService.IndicatorConfigurationView;
import org.example.stockwatch247.service.ChartTechnicalIndicatorService.MarkerView;
import org.example.stockwatch247.service.ChartTechnicalIndicatorService.PointView;
import org.example.stockwatch247.service.ChartTechnicalIndicatorService.SeriesView;
import org.example.stockwatch247.service.chartindicator.IndicatorDefinition.InputSpec;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SplittableRandom;
import java.util.TreeMap;
import java.util.TreeSet;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The proof behind {@link ChartIndicatorCausality#PREFIX_STABLE} (plan §11, R1). For every indicator type, with its
 * defaults and three seeded random input sets (plus weekly and monthly versions where it has a timeframe), on a
 * trending and a ranging 1,500-bar daily series cut at five days: the as-of result standing on the cut day must equal
 * the full-history result at the cut and before, in series points (within 1e-9), tones, markers (key, time, price,
 * text) and shapes. The as-of request also starts its range at another bar, so a value that depends on where the
 * requested range begins fails too.
 *
 * <p>Allowlisted types must pass every set. Every other type is run and reported, so the allowlist grows only on
 * purpose. Williams Fractals and Pivots HL must fail: they confirm a turn only after later bars.</p>
 */
class ChartIndicatorCausalityTest {
    private static final ChartIndicatorCatalog CATALOG = new ChartIndicatorCatalog();
    private static final int BARS = 1_500;
    private static final int RANDOM_SETS = 3;
    private static final String SYMBOL = "AAPL";
    private static final String OTHER = StatisticsIndicators.DEFAULT_COMPARISON;
    private static final List<String> FORMULAS = List.of(
            "sma(close, 10) - ema(close, 20) + close[1] * 0 + wma(close, 5) - hma(close, 9)",
            "rsi(close, 14) > 50 ? high : low[2]",
            "crossover(ema(close, 5), sma(close, 20)) + crossunder(close, rma(close, 8)) + nz(change(close, 3), 0)",
            "highest(high, 20) - lowest(low, 20) + stdev(close, 20) + median(close, 5) + linreg(close, 10) + roc(close, 4)",
            "cum(volume) / 1000000 + sum(volume, 5) / 1000 + vwma(close, 10) + cci(close, 20) + cmo(close, 9)",
            "dema(close, 10) + tema(close, 10) + alma(close, 9) + lsma(close, 12) + zlema(close, 12) + kama(close, 10)",
            "abs(close - open) + sqrt(high) + log(close) + max(open, close) + min(open, close) + avg(high, low) + pow(close, 1)");

    private static final Map<String, Map<String, List<Candle>>> SHAPES = new LinkedHashMap<>();
    private static final Map<String, ChartTechnicalIndicatorService> SERVICES = new HashMap<>();
    private static List<Integer> cuts;

    @BeforeAll
    static void markets() {
        SHAPES.put("trending", market(true));
        SHAPES.put("ranging", market(false));
        SHAPES.forEach((shape, market) -> SERVICES.put(shape, new ChartTechnicalIndicatorService(repository(market))));
        cuts = cutIndexes(SHAPES.get("trending").get(SYMBOL + "|1d"));
    }

    @Test
    void prefixStableTypesMatchEveryPrefixAndFractalsAndPivotsDoNot() {
        Map<String, List<String>> failures = new TreeMap<>();
        Map<String, Integer> setsRun = new TreeMap<>();
        Set<String> skipped = new TreeSet<>();
        for (IndicatorDefinition definition : CATALOG.all()) {
            int set = 0;
            for (Map<String, Object> inputs : inputSets(definition)) {
                String label = definition.type() + " set " + set++ + " " + inputs;
                for (var shape : SHAPES.entrySet()) {
                    List<String> problems = prefixProblems(definition, inputs, shape.getValue(), SERVICES.get(shape.getKey()));
                    if (problems == null) {
                        skipped.add(label + " (" + shape.getKey() + ")");
                        continue;
                    }
                    setsRun.merge(definition.type(), 1, Integer::sum);
                    problems.forEach(problem -> failures.computeIfAbsent(definition.type(), ignored -> new ArrayList<>())
                            .add(label + " (" + shape.getKey() + "): " + problem));
                }
            }
        }

        Set<String> passing = new TreeSet<>(setsRun.keySet());
        passing.removeAll(failures.keySet());
        Set<String> unlisted = new TreeSet<>(passing);
        unlisted.removeAll(ChartIndicatorCausality.PREFIX_STABLE);
        System.out.println("Prefix test: passing types not on PREFIX_STABLE (add on purpose): " + unlisted);
        System.out.println("Prefix test: failing types: " + failures.keySet());
        System.out.println("Prefix test: input sets skipped (rejected or classed non-causal by rule): " + skipped.size());
        failures.forEach((type, problems) -> System.out.println("  " + type + ": " + problems.getFirst()));

        for (String type : ChartIndicatorCausality.PREFIX_STABLE) {
            IndicatorDefinition definition = CATALOG.find(type).orElseThrow(() -> new AssertionError("unknown type " + type));
            assertThat(definition.shapes() || definition.visibleRangeDependent()).as(type + " draws shapes or reads the visible range").isFalse();
            assertThat(setsRun.getOrDefault(type, 0)).as(type + " input sets that ran").isGreaterThanOrEqualTo(2);
            assertThat(failures.getOrDefault(type, List.of())).as(type + " must equal its prefixes").isEmpty();
        }
        // Keeps the test honest: both confirm a turn only after later bars.
        assertThat(failures).containsKeys("WILLIAMS_FRACTALS", "PIVOT_POINTS_HL");
        assertThat(ChartIndicatorCausality.PREFIX_STABLE).doesNotContain("WILLIAMS_FRACTALS", "PIVOT_POINTS_HL", "ZIG_ZAG");
    }

    @Test
    void viewsMarkCausalOnlyAllowlistedUnshiftedConfigurationsOfCausalSources() {
        ChartTechnicalIndicatorService service = SERVICES.get("trending");
        var views = service.calculate(SYMBOL, "1d", new IndicatorBatchRequest(null, null, List.of(
                new IndicatorConfiguration("rsi", "RSI", Map.of()),
                new IndicatorConfiguration("smoothedRsi", "SMA", Map.of("period", 5, "source", "ind:rsi:value")),
                new IndicatorConfiguration("dpo", "DPO", Map.of("centered", true)),
                new IndicatorConfiguration("smoothedDpo", "SMA", Map.of("period", 5, "source", "ind:dpo:value")),
                new IndicatorConfiguration("forward", "SMA", Map.of("offset", 3)),
                new IndicatorConfiguration("backward", "SMA", Map.of("offset", -3)),
                new IndicatorConfiguration("weekly", "SMA", Map.of("timeframe", "1wk")),
                new IndicatorConfiguration("fractals", "WILLIAMS_FRACTALS", Map.of()),
                new IndicatorConfiguration("pivots", "PIVOT_POINTS_HL", Map.of()),
                new IndicatorConfiguration("zigzag", "ZIG_ZAG", Map.of()),
                new IndicatorConfiguration("broken", "SMA", Map.of("period", 9_999))))).indicators();
        Map<String, Boolean> causal = new HashMap<>();
        views.forEach(view -> causal.put(view.id(), view.causal()));
        assertThat(causal).containsEntry("rsi", true).containsEntry("smoothedRsi", true).containsEntry("weekly", true)
                .containsEntry("dpo", false).containsEntry("smoothedDpo", false)
                .containsEntry("forward", false).containsEntry("backward", false)
                .containsEntry("fractals", false).containsEntry("pivots", false).containsEntry("zigzag", false)
                .containsEntry("broken", false);
    }

    /**
     * The differences between the full-history result and each as-of result, or {@code null} when the inputs are
     * rejected or the rules alone class the configuration non-causal (it is then never revealed early).
     */
    private static List<String> prefixProblems(IndicatorDefinition definition, Map<String, Object> inputs,
                                               Map<String, List<Candle>> market, ChartTechnicalIndicatorService service) {
        List<Candle> daily = market.get(SYMBOL + "|1d");
        List<IndicatorConfiguration> configuration = List.of(new IndicatorConfiguration("x", definition.type(), inputs));
        IndicatorConfigurationView full = service.calculate(SYMBOL, "1d", new IndicatorBatchRequest(null, null, configuration))
                .indicators().getFirst();
        if (full.error() != null) return null;
        if (ChartIndicatorCausality.PREFIX_STABLE.contains(definition.type()) && !full.causal()) return null;
        List<String> problems = new ArrayList<>();
        for (int cut : cuts) {
            long cutTime = daily.get(cut).getTimestamp();
            long from = daily.get(cut - 300).getTimestamp();
            IndicatorConfigurationView prefix = service.calculateAsOf(SYMBOL, "1d",
                    new IndicatorBatchRequest(from, null, configuration), MarketCalendar.date(cutTime)).indicators().getFirst();
            String problem = compare(full, prefix, from, cutTime);
            if (problem != null) problems.add("cut " + MarketCalendar.date(cutTime) + ": " + problem);
        }
        return problems;
    }

    private static String compare(IndicatorConfigurationView full, IndicatorConfigurationView prefix, long from, long cut) {
        if (prefix.error() != null) return "as-of error " + prefix.error();
        Map<String, SeriesView> fullSeries = new LinkedHashMap<>();
        full.series().forEach(series -> fullSeries.put(series.key(), series));
        Map<String, SeriesView> prefixSeries = new LinkedHashMap<>();
        prefix.series().forEach(series -> prefixSeries.put(series.key(), series));
        if (!fullSeries.keySet().equals(prefixSeries.keySet())) return "series " + fullSeries.keySet() + " vs " + prefixSeries.keySet();
        for (String key : fullSeries.keySet()) {
            List<PointView> expected = fullSeries.get(key).points().stream()
                    .filter(point -> point.timestamp() >= from && point.timestamp() <= cut).toList();
            List<PointView> actual = prefixSeries.get(key).points().stream()
                    .filter(point -> point.timestamp() >= from && point.timestamp() <= cut).toList();
            if (expected.size() != actual.size()) {
                return key + ": " + expected.size() + " points in the full history, " + actual.size() + " as of the cut";
            }
            for (int index = 0; index < expected.size(); index++) {
                PointView left = expected.get(index);
                PointView right = actual.get(index);
                if (left.timestamp() != right.timestamp()) return key + ": point times " + left.timestamp() + " vs " + right.timestamp();
                if (!close(left.value(), right.value())) {
                    return key + " at " + MarketCalendar.date(left.timestamp()) + ": " + left.value() + " vs " + right.value();
                }
                if (!java.util.Objects.equals(left.tone(), right.tone())) return key + ": tone at " + MarketCalendar.date(left.timestamp());
            }
        }
        List<MarkerView> expectedMarkers = full.markers().stream()
                .filter(marker -> marker.timestamp() >= from && marker.timestamp() <= cut).toList();
        List<MarkerView> actualMarkers = prefix.markers().stream()
                .filter(marker -> marker.timestamp() >= from && marker.timestamp() <= cut).toList();
        if (expectedMarkers.size() != actualMarkers.size()) {
            return "markers: " + expectedMarkers.size() + " in the full history, " + actualMarkers.size() + " as of the cut";
        }
        for (int index = 0; index < expectedMarkers.size(); index++) {
            MarkerView left = expectedMarkers.get(index);
            MarkerView right = actualMarkers.get(index);
            if (!left.key().equals(right.key()) || left.timestamp() != right.timestamp() || !close(left.price(), right.price())
                    || !java.util.Objects.equals(left.text(), right.text())) {
                return "marker " + left + " vs " + right;
            }
        }
        if (!full.shapes().equals(prefix.shapes())) return "shapes differ";
        return null;
    }

    private static boolean close(double left, double right) {
        return Math.abs(left - right) <= 1e-9 * Math.max(1, Math.abs(left));
    }

    /** Defaults, seeded random sets (offsets kept at zero, since any shift is non-causal by rule), and W/M versions. */
    private static List<Map<String, Object>> inputSets(IndicatorDefinition definition) {
        List<Map<String, Object>> sets = new ArrayList<>();
        sets.add(Map.of());
        SplittableRandom random = new SplittableRandom(definition.type().hashCode());
        for (int set = 0; set < RANDOM_SETS; set++) {
            Map<String, Object> inputs = new HashMap<>();
            for (InputSpec spec : definition.inputs()) {
                Object value = randomValue(spec, random, set);
                if (value != null) inputs.put(spec.key(), value);
            }
            sets.add(inputs);
        }
        // Every branch a setting selects: each choice option and each flipped switch, the rest at defaults.
        for (InputSpec spec : definition.inputs()) {
            if (spec.kind() == IndicatorDefinition.InputKind.TIMEFRAME) {
                sets.add(Map.of(spec.key(), "1wk"));
                sets.add(Map.of(spec.key(), "1mo"));
            } else if (spec.kind() == IndicatorDefinition.InputKind.CHOICE) {
                spec.options().stream().filter(option -> !option.equals(spec.defaultValue()))
                        .forEach(option -> sets.add(Map.of(spec.key(), option)));
            } else if (spec.kind() == IndicatorDefinition.InputKind.BOOLEAN) {
                sets.add(Map.of(spec.key(), !Boolean.TRUE.equals(spec.defaultValue())));
            }
        }
        return sets;
    }

    private static Object randomValue(InputSpec spec, SplittableRandom random, int set) {
        boolean offset = spec.key().equals("offset") || spec.key().endsWith("Offset");
        return switch (spec.kind()) {
            case INTEGER -> offset ? 0 : (int) Math.round(spec.min() + random.nextDouble() * (Math.min(spec.max(), 120) - spec.min()));
            case DECIMAL -> {
                double step = spec.step() == null || spec.step() <= 0 ? 0.1 : spec.step();
                double value = spec.min() + random.nextDouble() * (Math.min(spec.max(), spec.min() + 50) - spec.min());
                yield Math.min(spec.max(), Math.max(spec.min(), Math.round(value / step) * step));
            }
            case BOOLEAN -> random.nextBoolean();
            case CHOICE -> spec.options().get(random.nextInt(spec.options().size()));
            case SOURCE -> PriceSource.KEYS.get(random.nextInt(PriceSource.KEYS.size()));
            case TIMEFRAME -> spec.options().get(random.nextInt(spec.options().size()));
            case SYMBOL -> OTHER;
            case TIMESTAMP -> MarketCalendar.timestamp(LocalDate.of(2019, 6, 3).plusWeeks(random.nextInt(80)));
            case TEXT -> spec.key().equals("expression") ? FORMULAS.get((set * 3 + random.nextInt(3)) % FORMULAS.size()) : null;
        };
    }

    /** Five cut days: mid-month Wednesday, a Friday, a month's last trading day, a Monday and the day before a holiday. */
    private static List<Integer> cutIndexes(List<Candle> daily) {
        List<Integer> result = new ArrayList<>();
        result.add(find(daily, 650, date -> date.getDayOfWeek() == DayOfWeek.WEDNESDAY && date.getDayOfMonth() > 10 && date.getDayOfMonth() < 20));
        result.add(find(daily, 820, date -> date.getDayOfWeek() == DayOfWeek.FRIDAY));
        result.add(find(daily, 990, date -> date.getMonth() != date.plusDays(1).getMonth()
                || date.getMonth() != MarketCalendar.date(nextTrading(date)).getMonth()));
        result.add(find(daily, 1160, date -> date.getDayOfWeek() == DayOfWeek.MONDAY));
        result.add(find(daily, 1330, date -> HOLIDAYS.contains(nextWeekday(date))));
        return result;
    }

    private static int find(List<Candle> daily, int start, java.util.function.Predicate<LocalDate> test) {
        for (int index = start; index < daily.size() - 20; index++) {
            if (test.test(MarketCalendar.date(daily.get(index).getTimestamp()))) return index;
        }
        throw new IllegalStateException("no cut day after " + start);
    }

    private static long nextTrading(LocalDate date) {
        LocalDate next = nextWeekday(date);
        while (HOLIDAYS.contains(next)) next = nextWeekday(next);
        return MarketCalendar.timestamp(next);
    }

    private static LocalDate nextWeekday(LocalDate date) {
        LocalDate next = date.plusDays(1);
        while (next.getDayOfWeek().getValue() > 5) next = next.plusDays(1);
        return next;
    }

    private static final Set<LocalDate> HOLIDAYS = holidays();

    private static Set<LocalDate> holidays() {
        Set<LocalDate> days = new java.util.HashSet<>();
        for (int year = 2018; year <= 2026; year++) {
            days.add(LocalDate.of(year, 1, 1));
            days.add(LocalDate.of(year, 7, 4));
            days.add(LocalDate.of(year, 12, 25));
            days.add(LocalDate.of(year, 11, 1).with(TemporalAdjusters.dayOfWeekInMonth(4, DayOfWeek.THURSDAY)));
        }
        return days;
    }

    /** AAPL and the comparison symbol, daily (weekdays without holidays) with weekly and monthly candles built from them. */
    private static Map<String, List<Candle>> market(boolean trending) {
        Map<String, List<Candle>> market = new HashMap<>();
        for (String symbol : List.of(SYMBOL, OTHER)) {
            List<Candle> daily = daily(symbol, trending, symbol.equals(SYMBOL) ? 11 : 23);
            market.put(symbol + "|1d", daily);
            market.put(symbol + "|1wk", aggregate(daily, "1wk"));
            market.put(symbol + "|1mo", aggregate(daily, "1mo"));
        }
        return market;
    }

    private static List<Candle> daily(String symbol, boolean trending, long seed) {
        SplittableRandom random = new SplittableRandom(seed + (trending ? 0 : 1_000));
        List<Candle> result = new ArrayList<>();
        LocalDate date = LocalDate.of(2018, 1, 2);
        double close = 100;
        int bar = 0;
        while (result.size() < BARS) {
            if (date.getDayOfWeek().getValue() <= 5 && !HOLIDAYS.contains(date)) {
                double noise = random.nextGaussian();
                double next = trending
                        ? close * (1 + 0.0006 + 0.013 * noise)
                        : 100 + 9 * StrictMath.sin(bar / 11.0) + 4 * StrictMath.sin(bar / 37.0) + 1.5 * noise;
                double open = close * (1 + 0.004 * random.nextGaussian());
                double high = Math.max(open, next) * (1 + 0.006 * Math.abs(random.nextGaussian()));
                double low = Math.min(open, next) * (1 - 0.006 * Math.abs(random.nextGaussian()));
                long volume = 1_000_000L + Math.round(Math.abs(random.nextGaussian()) * 400_000) + (bar % 13) * 25_000L;
                result.add(new Candle(symbol, "1d", MarketCalendar.timestamp(date), open, high, low, next, volume));
                close = next;
                bar++;
            }
            date = date.plusDays(1);
        }
        return result;
    }

    private static List<Candle> aggregate(List<Candle> daily, String interval) {
        Map<LocalDate, List<Candle>> periods = new TreeMap<>();
        for (Candle candle : daily) {
            LocalDate date = MarketCalendar.date(candle.getTimestamp());
            LocalDate start = interval.equals("1wk") ? date.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY)) : date.withDayOfMonth(1);
            periods.computeIfAbsent(start, ignored -> new ArrayList<>()).add(candle);
        }
        List<Candle> result = new ArrayList<>();
        periods.forEach((start, candles) -> result.add(new Candle(candles.getFirst().getSymbol(), interval, MarketCalendar.timestamp(start),
                candles.getFirst().getOpenPrice(),
                candles.stream().mapToDouble(Candle::getHighPrice).max().orElseThrow(),
                candles.stream().mapToDouble(Candle::getLowPrice).min().orElseThrow(),
                candles.getLast().getClosePrice(),
                candles.stream().mapToLong(Candle::getVolume).sum())));
        return result;
    }

    private static CandleRepository repository(Map<String, List<Candle>> market) {
        CandleRepository repository = mock(CandleRepository.class);
        when(repository.findBySymbolAndTimeIntervalOrderByTimestampAsc(anyString(), anyString())).thenReturn(List.of());
        when(repository.findBySymbolAndTimeIntervalAndTimestampLessThanEqualOrderByTimestampAsc(anyString(), anyString(), anyLong()))
                .thenReturn(List.of());
        market.forEach((key, candles) -> {
            String symbol = key.substring(0, key.indexOf('|'));
            String interval = key.substring(key.indexOf('|') + 1);
            when(repository.findBySymbolAndTimeIntervalOrderByTimestampAsc(symbol, interval)).thenReturn(candles);
            when(repository.findBySymbolAndTimeIntervalAndTimestampLessThanEqualOrderByTimestampAsc(eq(symbol), eq(interval), anyLong()))
                    .thenAnswer(invocation -> {
                        long to = invocation.getArgument(2);
                        return candles.stream().filter(candle -> candle.getTimestamp() <= to).toList();
                    });
        });
        return repository;
    }
}
