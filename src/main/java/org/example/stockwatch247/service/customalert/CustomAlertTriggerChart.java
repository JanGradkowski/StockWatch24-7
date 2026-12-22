package org.example.stockwatch247.service.customalert;

import com.fasterxml.jackson.annotation.JsonInclude;
import org.example.stockwatch247.model.StockAsset;
import org.example.stockwatch247.model.User;
import org.example.stockwatch247.model.enums.CandlePattern;
import org.example.stockwatch247.model.enums.TimeInterval;
import org.example.stockwatch247.repository.StockAssetRepository;
import org.example.stockwatch247.service.CandleCompletionService;
import org.example.stockwatch247.service.ChartTechnicalIndicatorService;
import org.example.stockwatch247.service.ChartTechnicalIndicatorService.IndicatorBatchRequest;
import org.example.stockwatch247.service.ChartTechnicalIndicatorService.IndicatorConfiguration;
import org.example.stockwatch247.service.ElliottWaveDetectionService;
import org.example.stockwatch247.service.HarmonicPatternDetectionService;
import org.example.stockwatch247.service.HistoricalCandlestickService;
import org.example.stockwatch247.service.UserInputException;
import org.example.stockwatch247.service.chartindicator.ChartIndicatorCatalog;
import org.example.stockwatch247.service.customalert.CustomAlertDefinition.DivergenceCondition;
import org.example.stockwatch247.service.customalert.CustomAlertDefinition.Operand;
import org.example.stockwatch247.service.customalert.CustomAlertDefinition.ValueCondition;
import org.example.stockwatch247.service.customalert.CustomAlertEvaluator.PatternHit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.MissingNode;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * What a trigger's chart draws: the candles around the trigger, the indicator lines its rule read, and for each
 * condition what decided it (a pattern's candles or turning points, the filings it counted). The rule is read as
 * it stood when the trigger was recorded, from the definition kept with the evidence, and patterns are read as of
 * the trigger candle under the owner's detection settings.
 */
@Service
public class CustomAlertTriggerChart {
    private static final Logger log = LoggerFactory.getLogger(CustomAlertTriggerChart.class);
    /** Candles shown before the trigger, and at most after it. */
    static final int BEFORE = 120;
    static final int AFTER = 40;
    /** A wave count, formation or filing that began earlier widens the chart to it, up to this many candles. */
    static final int MAX_BEFORE = 400;

    private final CustomAlertService alerts;
    private final JdbcTemplate db;
    private final ChartIndicatorCatalog catalog;
    private final StockAssetRepository assets;
    private final CustomAlertFactsLoader facts;
    private final CandleCompletionService completion;
    private ChartTechnicalIndicatorService indicators;

    public CustomAlertTriggerChart(CustomAlertService alerts, JdbcTemplate db, ChartIndicatorCatalog catalog,
                                   StockAssetRepository assets, CustomAlertFactsLoader facts, CandleCompletionService completion) {
        this.alerts = alerts;
        this.db = db;
        this.catalog = catalog;
        this.assets = assets;
        this.facts = facts;
        this.completion = completion;
    }

    @Autowired(required = false)
    void configure(ChartTechnicalIndicatorService indicators) {
        this.indicators = indicators;
    }

    private CustomAlertTradePlans tradePlans;

    @Autowired(required = false)
    void configureTradePlans(CustomAlertTradePlans tradePlans) {
        this.tradePlans = tradePlans;
    }

    /**
     * {@code candles}: [time, open, high, low, close, volume] oldest first, completed candles only. {@code series}:
     * the indicator lines the rule read. {@code conditions}: by condition id, what to draw for it. {@code triggers}:
     * this alert's other triggers on the stock within the chart. {@code trade}: the trigger's paper trade once
     * entered, or null. {@code longer}: the same for each longer candle size some conditions read (WEEKLY, MONTHLY),
     * with those conditions only and {@code trigger} the candle they were decided on; empty for most rules.
     */
    public record ChartView(String interval, long trigger, List<Number[]> candles, List<SeriesView> series,
                            Map<String, ConditionView> conditions, List<OtherTrigger> triggers, TradeView trade,
                            List<ChartView> longer) { }

    /**
     * A trade's levels, given at the close of the trigger candle ({@code start}). Entered: rebuilt at its entry candle
     * ({@code from}), which it held to its exit candle, or the latest one while it runs ({@code to}); {@code givenStop}
     * and {@code givenTarget} are those given at the trigger close. Not entered yet, or not at all ({@code planned}): as
     * given at the trigger close, from the trigger candle to the candle that decided. {@code target} is null for a time
     * exit; {@code exit} is the exit price once it ended; {@code replayed} is true when it was worked out after the fact
     * with the alert's current plan.
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record TradeView(String side, double entry, double stop, Double target, long from, long to, Double exit, String status,
                            Boolean replayed, Boolean planned, long start, Double givenStop, Double givenTarget) { }

    private TradeView trade(long eventId, long triggerCandle) {
        var plan = tradePlans == null ? null : tradePlans.forTrigger(eventId);
        if (plan == null) return null;
        String side = plan.isLong() ? "BUY" : "SELL";
        Boolean replayed = plan.replayed() ? Boolean.TRUE : null;
        if (plan.entered() && plan.fillTimestamp() != null) {
            Long to = plan.exitTimestamp() != null ? plan.exitTimestamp() : plan.markTimestamp();
            return new TradeView(side, plan.entry(), plan.stop(), plan.target(), plan.fillTimestamp(),
                    to == null ? plan.fillTimestamp() : to, plan.exitPrice(), plan.status(), replayed, null, triggerCandle,
                    plan.plannedStop(), plan.plannedTarget());
        }
        if (plan.plannedEntry() == null || plan.plannedStop() == null) return null;
        return new TradeView(side, plan.plannedEntry(), plan.plannedStop(), plan.plannedTarget(), triggerCandle,
                plan.fillTimestamp() != null ? plan.fillTimestamp() : triggerCandle, null, plan.status(), replayed, Boolean.TRUE,
                triggerCandle, null, null);
    }

    /** One indicator line: drawn over the candles (PRICE), in its own pane (PANEL) or over volume (VOLUME). */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record SeriesView(String id, String placement, String style, List<Number[]> points, List<Double> references,
                             String error) { }

    /**
     * Which series a value condition reads ({@code subject}, {@code compare}); how many candles a candlestick
     * pattern spans; a wave count's or formation's turning points; the filings an activity condition counted;
     * the top (bottom) a price was measured from on each candle, [time, value], counting the history before the chart.
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ConditionView(String subject, String compare, Integer formationCandles, List<PointView> points,
                                List<FilingView> filings, List<Number[]> extremes) {
        ConditionView(String subject, String compare, Integer formationCandles, List<PointView> points, List<FilingView> filings) {
            this(subject, compare, formationCandles, points, filings, null);
        }

        ConditionView withExtremes(List<Number[]> extremes) {
            return new ConditionView(subject, compare, formationCandles, points, filings, extremes);
        }
    }

    public record PointView(String label, long time, double price, String pivot) { }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record FilingView(long id, String date, String person, String role, String transaction, String amount) { }

    public record OtherTrigger(long id, long candle) { }

    public ChartView chart(User user, long eventId) {
        CustomAlertService.TriggerView trigger = alerts.trigger(user, eventId);
        StockAsset asset = assets.findByTickerSymbolIgnoreCase(trigger.symbol())
                .orElseThrow(() -> new UserInputException("The custom alert trigger was not found."));
        JsonNode evidence = trigger.evidence() == null ? MissingNode.getInstance() : trigger.evidence();
        CustomAlertDefinition definition = definition(evidence, trigger);
        PatternSource patterns = new PatternSource(asset, trigger, user);
        // The candle each longer size was read on, as the evidence names it.
        Map<TimeInterval, Long> read = new java.util.EnumMap<>(TimeInterval.class);
        for (JsonNode result : evidence.path("conditions")) {
            TimeInterval timeframe = timeframe(result.path("facts"));
            if (timeframe != null) read.putIfAbsent(timeframe, result.path("facts").path("candle").asLong());
        }
        List<ChartView> longer = new ArrayList<>();
        read.forEach((timeframe, candle) -> longer.add(view(trigger, asset, evidence, definition, patterns, timeframe, candle, List.of())));
        return view(trigger, asset, evidence, definition, patterns, null, trigger.candleTimestamp(), longer);
    }

    /** The longer candles a condition was decided on; null when it read the alert's own (or had none to read). */
    private static TimeInterval timeframe(JsonNode found) {
        return found.path("candle").isNumber() ? CustomAlertDefinition.TIMEFRAMES.get(found.path("timeframe").asString("")) : null;
    }

    /** The chart of the conditions that read {@code timeframe} (null: the alert's own candles), around the candle {@code at}. */
    private ChartView view(CustomAlertService.TriggerView trigger, StockAsset asset, JsonNode evidence, CustomAlertDefinition definition,
                           PatternSource patterns, TimeInterval timeframe, long at, List<ChartView> longer) {
        TimeInterval shownInterval = timeframe == null ? trigger.interval() : timeframe;
        String interval = CustomAlertFactsLoader.apiInterval(shownInterval);
        List<Number[]> before = candles("timestamp <= ? order by timestamp desc", trigger.symbol(), interval, at, MAX_BEFORE + 1);
        Collections.reverse(before);
        List<Number[]> after = candles("timestamp > ? and timestamp < " + completion.firstIncompleteCandleTimestamp(shownInterval)
                + " order by timestamp", trigger.symbol(), interval, at, AFTER);

        Map<String, JsonNode> written = new LinkedHashMap<>();
        for (JsonNode group : evidence.path("definition").path("groups")) {
            for (JsonNode condition : group.path("conditions")) written.put(condition.path("id").asString(""), condition);
        }
        Map<String, ConditionView> conditions = new LinkedHashMap<>();
        long earliest = Long.MAX_VALUE;
        for (JsonNode result : evidence.path("conditions")) {
            String id = result.path("id").asString("");
            JsonNode found = result.path("facts");
            // One that names longer candles but had none to read yet belongs to neither chart.
            if (timeframe(found) != timeframe) continue;
            ConditionView view = switch (result.path("kind").asString("")) {
                case "PATTERN" -> pattern(written.getOrDefault(id, MissingNode.getInstance()).path("family").asString(""), found, patterns, timeframe);
                case "INSIDER", "CONGRESS" -> filings(result.path("kind").asString(""), found, asset.getId());
                case "DIVERGENCE" -> divergence(found);
                default -> null;
            };
            // A step of a sequence: its whole stretch is drawn, from its first candle.
            if (found.path("from").isNumber()) earliest = Math.min(earliest, found.path("from").asLong());
            if (view == null) continue;
            conditions.put(id, view);
            if (view.points() != null) for (PointView point : view.points()) earliest = Math.min(earliest, point.time());
            if (view.filings() != null) for (FilingView filing : view.filings()) earliest = Math.min(earliest, epoch(filing.date()));
        }
        // The usual context, widened to the first point of whatever the conditions drew.
        int first = Math.max(0, before.size() - 1 - BEFORE);
        while (first > 0 && before.get(first)[0].longValue() > earliest) first--;
        List<Number[]> shown = new ArrayList<>(before.subList(first, before.size()));
        shown.addAll(after);

        List<SeriesView> series = new ArrayList<>();
        if (definition != null && !shown.isEmpty()) {
            List<CustomAlertDefinition.Condition> drawn = definition.conditions().stream()
                    .filter(condition -> condition.timeframe() == timeframe).toList();
            series = series(drawn, trigger.symbol(), interval, shown, conditions);
            extremes(drawn, trigger.symbol(), shownInterval, shown, conditions);
        }
        if (timeframe != null) return new ChartView(shownInterval.name(), at, shown, series, conditions, List.of(), null, longer);
        // Triggers of the alert's other intervals came from other candles than the ones shown.
        List<OtherTrigger> others = shown.isEmpty() ? List.of() : db.query("""
                select id, candle_timestamp from custom_alert_events where alert_id = ? and stock_asset_id = ? and interval = ?
                  and id <> ? and deleted_at is null and candle_timestamp between ? and ? order by candle_timestamp, id
                """, (row, index) -> new OtherTrigger(row.getLong(1), row.getLong(2)), trigger.alertId(), asset.getId(),
                trigger.interval().name(), trigger.id(), shown.getFirst()[0].longValue(), shown.getLast()[0].longValue());
        return new ChartView(shownInterval.name(), at, shown, series, conditions, others, trade(trigger.id(), at), longer);
    }

    private List<Number[]> candles(String where, String symbol, String interval, long at, int limit) {
        return new ArrayList<>(db.query("""
                select timestamp, open_price, high_price, low_price, close_price, volume from candles
                where symbol = ? and time_interval = ? and open_price is not null and high_price is not null
                  and low_price is not null and close_price is not null and\s""" + where + " limit ?",
                (row, index) -> new Number[]{row.getLong(1), row.getDouble(2), row.getDouble(3), row.getDouble(4), row.getDouble(5),
                        row.getObject(6) == null ? null : row.getLong(6)}, symbol, interval, at, limit));
    }

    /** The rule as recorded with the trigger; null when it no longer reads (an indicator left the catalog). */
    private CustomAlertDefinition definition(JsonNode evidence, CustomAlertService.TriggerView trigger) {
        if (!evidence.path("definition").isObject()) return null;
        try {
            return CustomAlertDefinition.parse(evidence.path("definition"), catalog, trigger.interval());
        } catch (RuntimeException unreadable) {
            log.debug("Trigger {} rule no longer reads: {}", trigger.id(), unreadable.getMessage());
            return null;
        }
    }

    // ------------------------------------------------------------------ indicator lines

    /** Each indicator the value conditions read, once, and which of them each condition reads. */
    private List<SeriesView> series(List<CustomAlertDefinition.Condition> read, String symbol, String interval, List<Number[]> shown,
                                    Map<String, ConditionView> conditions) {
        Map<String, Operand> operands = new LinkedHashMap<>();
        Map<String, IndicatorConfiguration> configurations = new LinkedHashMap<>();
        Map<String, String> configurationOf = new LinkedHashMap<>();
        for (CustomAlertDefinition.Condition condition : read) {
            if (!(condition instanceof ValueCondition value)) continue;
            String subject = register(value.subject(), operands, configurations, configurationOf);
            String compare = value.compare() == null ? null : register(value.compare(), operands, configurations, configurationOf);
            if (subject != null || compare != null) conditions.put(value.id(), new ConditionView(subject, compare, null, null, null));
        }
        // A divergence's RSI is drawn in its own pane, where the page joins the two lows' readings.
        for (CustomAlertDefinition.Condition condition : read) {
            if (!(condition instanceof DivergenceCondition divergence)) continue;
            String subject = register(divergence.indicator(), operands, configurations, configurationOf);
            if (subject == null) continue;
            ConditionView known = conditions.get(divergence.id());
            conditions.put(divergence.id(), known == null ? new ConditionView(subject, null, null, null, null)
                    : new ConditionView(subject, null, null, known.points(), null, null));
        }
        if (operands.isEmpty()) return List.of();
        long from = shown.getFirst()[0].longValue();
        long to = shown.getLast()[0].longValue();
        Map<String, ChartTechnicalIndicatorService.IndicatorConfigurationView> views = new LinkedHashMap<>();
        if (indicators != null) {
            try {
                indicators.calculate(symbol, interval, new IndicatorBatchRequest(from, to, List.copyOf(configurations.values())))
                        .indicators().forEach(view -> views.put(view.id(), view));
            } catch (RuntimeException unavailable) {
                log.warn("Trigger chart indicators unavailable for {} {}", symbol, interval, unavailable);
            }
        }
        List<SeriesView> series = new ArrayList<>();
        operands.forEach((id, operand) -> {
            var view = views.get(configurationOf.get(id));
            if (view == null || view.error() != null) {
                series.add(new SeriesView(id, view == null ? null : view.placement(), null, List.of(), List.of(),
                        view == null ? "unavailable" : view.error()));
                return;
            }
            var line = view.series().stream().filter(item -> item.key().equals(operand.output())).findFirst().orElse(null);
            List<Number[]> points = line == null ? List.of() : line.points().stream()
                    .filter(point -> point.timestamp() >= from && point.timestamp() <= to && Double.isFinite(point.value()))
                    .map(point -> new Number[]{point.timestamp(), point.value()}).toList();
            series.add(new SeriesView(id, view.placement(), line == null ? null : line.style(), points, view.references(), null));
        });
        return series;
    }

    /**
     * For each price measured from its top (bottom): that top on every shown candle, as the check read it. An all-time
     * top counts the history stored before the chart; a "last N candles" one the candles just before it. Volume and
     * indicators are measured from their own values, which the page reads along the chart.
     */
    private void extremes(List<CustomAlertDefinition.Condition> read, String symbol, TimeInterval interval, List<Number[]> shown,
                          Map<String, ConditionView> conditions) {
        long first = shown.getFirst()[0].longValue();
        for (CustomAlertDefinition.Condition condition : read) {
            if (!(condition instanceof ValueCondition value) || !value.fromExtreme()) continue;
            if (!"PRICE".equals(value.subject().kind()) || "VOLUME".equals(value.subject().field())) continue;
            boolean highest = "DOWN_FROM_HIGH".equals(value.operator());
            int column = highest ? 2 : 3;
            List<Number[]> earlier = value.candles() == null || value.candles() < 2 ? List.of()
                    : candles("timestamp < ? order by timestamp desc", symbol, CustomAlertFactsLoader.apiInterval(interval), first, value.candles() - 1);
            List<Number[]> counted = new ArrayList<>(earlier.reversed());
            counted.addAll(shown);
            double[] prices = counted.stream().mapToDouble(candle -> candle[column].doubleValue()).toArray();
            double before = Double.NaN;
            if (value.candles() == null) {
                try {
                    before = facts.earlierRange(symbol, interval, first)[highest ? 0 : 1];
                } catch (RuntimeException unavailable) {
                    log.debug("Earlier history unavailable for {}: {}", symbol, unavailable.getMessage());
                }
            }
            double[] extremes = CustomAlertEvaluator.extremes(prices, before, highest, value.candles());
            List<Number[]> points = new ArrayList<>();
            for (int index = earlier.size(); index < counted.size(); index++) {
                if (Double.isFinite(extremes[index])) points.add(new Number[]{counted.get(index)[0], extremes[index]});
            }
            ConditionView known = conditions.get(value.id());
            conditions.put(value.id(), known == null ? new ConditionView(null, null, null, null, null, points) : known.withExtremes(points));
        }
    }

    private static String register(Operand operand, Map<String, Operand> operands, Map<String, IndicatorConfiguration> configurations,
                                   Map<String, String> configurationOf) {
        if (operand == null || !operand.isIndicator()) return null;
        for (Map.Entry<String, Operand> known : operands.entrySet()) {
            if (known.getValue().seriesKey().equals(operand.seriesKey())) return known.getKey();
        }
        String id = "s" + operands.size();
        // Lines of one indicator with the same settings (MACD and its signal) come from one calculation.
        String settings = operand.type() + ":" + new TreeMap<>(operand.parameters());
        IndicatorConfiguration configuration = configurations.computeIfAbsent(settings,
                key -> new IndicatorConfiguration("c" + configurations.size(), operand.type(), operand.parameters()));
        operands.put(id, operand);
        configurationOf.put(id, configuration.id());
        return id;
    }

    // ------------------------------------------------------------------ divergences

    /**
     * A divergence's two lows (highs) on the price, labelled 1 and 2, so the chart widens to show the first. Their RSI
     * readings, the confirmation and its level come from the evidence the page already has.
     */
    private static ConditionView divergence(JsonNode found) {
        if (!found.path("first").path("at").isNumber() || !found.path("second").path("at").isNumber()) return null;
        String pivot = found.path("bullish").asBoolean(true) ? "LOW" : "HIGH";
        List<PointView> points = List.of(
                new PointView("1", found.path("first").path("at").asLong(), found.path("first").path("price").asDouble(), pivot),
                new PointView("2", found.path("second").path("at").asLong(), found.path("second").path("price").asDouble(), pivot));
        return new ConditionView(null, null, null, points, null);
    }

    // ------------------------------------------------------------------ patterns

    private ConditionView pattern(String family, JsonNode found, PatternSource source, TimeInterval timeframe) {
        if (!found.hasNonNull("pattern")) return null;
        String code = found.path("pattern").asString("");
        // A wave under way is drawn from the count that ended the wave before it.
        String type = found.path(found.hasNonNull("startType") ? "startType" : "type").asString("");
        long detectedAt = found.path("detectedAt").asLong(0);
        long anchorAt = found.path("anchorAt").asLong(0);
        return switch (family) {
            case "CANDLESTICK" -> {
                int candles;
                try {
                    candles = HistoricalCandlestickService.formationCandles(CandlePattern.valueOf(type));
                } catch (IllegalArgumentException unknown) {
                    candles = 0;
                }
                yield new ConditionView(null, null, Math.max(1, candles), null, null);
            }
            case "ELLIOTT_WAVE" -> new ConditionView(null, null, null, source.wave(code, type, detectedAt, timeframe), null);
            case "HARMONIC_FORMATION" -> new ConditionView(null, null, null, source.formation(type, anchorAt, detectedAt, timeframe), null);
            default -> null;
        };
    }

    /** Wave counts and formations as of the trigger candle, loaded once for every condition that needs them. */
    private final class PatternSource {
        private final StockAsset asset;
        private final CustomAlertService.TriggerView trigger;
        private final User owner;
        private CustomAlertFactsLoader.StockData data;

        PatternSource(StockAsset asset, CustomAlertService.TriggerView trigger, User owner) {
            this.asset = asset;
            this.trigger = trigger;
            this.owner = owner;
        }

        /** The candles the check read: the alert's own through the trigger, or the longer ones finished by then. */
        private CustomAlertFactsLoader.StockData data(TimeInterval timeframe) {
            if (data == null) data = facts.load(asset, trigger.interval(), trigger.candleTimestamp() + 1);
            return timeframe == null ? data : data.at(timeframe);
        }

        /** The wave count that confirmed {@code stage}, as the evaluated candle's count (or, redrawn since, its own) showed it. */
        List<PointView> wave(String code, String stage, long confirmedAt, TimeInterval timeframe) {
            try {
                var read = data(timeframe);
                var inputs = read.elliottInputs(owner);
                if (inputs == null) return null;
                for (long at : List.of(timeframe == null ? trigger.candleTimestamp() : read.candles().getLast().getTimestamp(), confirmedAt)) {
                    for (ElliottWaveDetectionService.DevelopingImpulse impulse : inputs.countAt(at)) {
                        if (!impulse.pattern().name().equals(code) || !impulse.stage().name().equals(stage)
                                || impulse.confirmationTimestamp() != confirmedAt) continue;
                        return impulse.points().stream().filter(point -> point.timestamp() != null)
                                .map(point -> new PointView(point.label(), point.timestamp(), point.price(), point.pivotType())).toList();
                    }
                }
            } catch (RuntimeException unavailable) {
                log.warn("Trigger {} wave count unavailable", trigger.id(), unavailable);
            }
            return null;
        }

        /** The formation completed at {@code anchorAt}, as the alert's own detection found it. */
        List<PointView> formation(String type, long anchorAt, long confirmedAt, TimeInterval timeframe) {
            try {
                for (PatternHit hit : data(timeframe).harmonicFormations(owner)) {
                    if (!hit.type().equals(type) || hit.anchorAt() != anchorAt || hit.availableAt() != confirmedAt) continue;
                    if (hit.source() instanceof HarmonicPatternDetectionService.HarmonicFormation formation) {
                        return formation.points().stream().map(point -> new PointView(point.label(), point.timestamp(), point.price(),
                                point.pivotType() == null ? null : point.pivotType().name())).toList();
                    }
                }
            } catch (RuntimeException unavailable) {
                log.warn("Trigger {} harmonic formation unavailable", trigger.id(), unavailable);
            }
            return null;
        }
    }

    // ------------------------------------------------------------------ filings

    /** The filings the condition counted (their ids are kept with the evidence), limited to this stock. */
    private ConditionView filings(String source, JsonNode found, long assetId) {
        List<Long> ids = new ArrayList<>();
        for (JsonNode id : found.path("ids")) if (id.isIntegralNumber()) ids.add(id.asLong());
        if (ids.isEmpty()) return new ConditionView(null, null, null, null, List.of());
        String placeholders = String.join(",", Collections.nCopies(ids.size(), "?"));
        List<Object> arguments = new ArrayList<>(ids);
        arguments.addFirst(assetId);
        List<FilingView> filings = "INSIDER".equals(source)
                ? db.query("select id, filing_date, insider_name, owner_role, transaction_type, shares, transaction_price from insider_trades"
                        + " where stock_asset_id = ? and id in (" + placeholders + ") order by filing_date, id", (row, index) -> {
                    BigDecimal shares = row.getBigDecimal("shares");
                    BigDecimal price = row.getBigDecimal("transaction_price");
                    Double value = shares == null || price == null ? null : shares.multiply(price).abs().doubleValue();
                    return new FilingView(row.getLong("id"), row.getDate("filing_date").toLocalDate().toString(), row.getString("insider_name"),
                            row.getString("owner_role"), row.getString("transaction_type"),
                            value == null ? null : "$" + String.format(java.util.Locale.ROOT, "%,.0f", value));
                }, arguments.toArray())
                : db.query("select id, disclosure_date, member_name, chamber, transaction_type, amount_range from congressional_trades"
                        + " where stock_asset_id = ? and id in (" + placeholders + ") order by disclosure_date, id",
                (row, index) -> new FilingView(row.getLong("id"), row.getDate("disclosure_date").toLocalDate().toString(),
                        row.getString("member_name"), row.getString("chamber"), row.getString("transaction_type"),
                        row.getString("amount_range")), arguments.toArray());
        return new ConditionView(null, null, null, null, filings);
    }

    private static long epoch(String date) {
        return LocalDate.parse(date).atStartOfDay(ZoneOffset.UTC).toEpochSecond();
    }
}
