package org.example.stockwatch247.service;

import org.example.stockwatch247.model.Candle;
import org.example.stockwatch247.service.ChartTechnicalIndicatorService.IndicatorBatchRequest;
import org.example.stockwatch247.service.ChartTechnicalIndicatorService.IndicatorConfiguration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.math.MathContext;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Moves what accounts put on a chart themselves to the new prices when a split is applied: the points of their
 * drawings and the levels their chart alerts compare with. Without it a line drawn at 400 stays there while the stock
 * trades at 100, and an alert on it fires at once or never again. Called by {@link CorporateActionService} in the
 * transaction that rescales the candles.
 */
@Component
class ChartSplitRescaler {
    private static final Logger log = LoggerFactory.getLogger(ChartSplitRescaler.class);
    private static final int CANDLES = 1_500;
    private static final int COMPARED_POINTS = 50;
    private static final double RATIO_TOLERANCE = 0.005;

    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    /** Looked up when needed: the indicators themselves depend on the market data service, which applies splits. */
    private final ObjectProvider<ChartTechnicalIndicatorService> indicators;

    ChartSplitRescaler(JdbcTemplate jdbc, ObjectMapper json, ObjectProvider<ChartTechnicalIndicatorService> indicators) {
        this.jdbc = jdbc;
        this.json = json;
        this.indicators = indicators;
    }

    /**
     * Drawings on the price pane last changed before the split took effect. The new version number makes a chart that is
     * still open elsewhere reload the drawing instead of saving the old prices over it.
     */
    int rescaleDrawings(String symbol, Instant effective, double factor) {
        record Stored(long id, String payload) { }
        List<Stored> drawings = jdbc.query("""
                select id, payload from user_chart_drawings where symbol = upper(?) and updated_at < ? order by id for update
                """, (row, number) -> new Stored(row.getLong(1), row.getString(2)), symbol, Timestamp.from(effective));
        int changed = 0;
        for (Stored stored : drawings) {
            JsonNode drawing = read(stored.payload());
            if (drawing == null || !"price".equals(drawing.path("pane").asString("price"))) continue;
            drawing.path("points").forEach(point -> scale(point, "price", 1 / factor));
            changed += jdbc.update("update user_chart_drawings set payload = ?, version = version + 1 where id = ?",
                    json.writeValueAsString(drawing), stored.id());
        }
        return changed;
    }

    /**
     * The levels of the interval's chart alerts, unless the alert was set (or its drawing moved) after the split took
     * effect, and the prices recorded with their past triggers.
     */
    int rescaleAlerts(String symbol, String chartInterval, String ruleInterval, long cutoff, Instant effective, double factor) {
        record Stored(long id, String kind, String definition, boolean before) { }
        List<Stored> alerts = jdbc.query("""
                select a.id, a.source_kind, a.definition, a.created_at < ? and not exists (
                           select 1 from user_chart_drawings d where a.source_kind = 'DRAWING' and d.user_id = a.user_id
                             and d.symbol = a.symbol and d.drawing_id = a.source_id and d.updated_at >= ?)
                from chart_alerts a where a.symbol = upper(?) and a.interval = ? order by a.id for update
                """, (row, number) -> new Stored(row.getLong(1), row.getString(2), row.getString(3), row.getBoolean(4)),
                Timestamp.from(effective), Timestamp.from(effective), symbol, ruleInterval);
        int changed = 0;
        for (Stored alert : alerts) {
            JsonNode definition = read(alert.definition());
            if (definition == null) continue;
            double level = "DRAWING".equals(alert.kind()) ? 1 / factor : indicatorScale(symbol, chartInterval, definition, factor);
            jdbc.update("""
                    update chart_alert_events set close_price = close_price / ?, value = value * ?, level = level * ?
                    where alert_id = ? and candle_timestamp <= ?
                    """, factor, level, level, alert.id(), cutoff);
            if (!alert.before() || level == 1) continue;
            scaleLevels(definition, level);
            changed += jdbc.update("update chart_alerts set definition = ? where id = ?",
                    json.writeValueAsString(definition), alert.id());
        }
        return changed;
    }

    /** Every level an alert definition can hold; an indicator's own parameters are periods and multipliers, not prices. */
    static void scaleLevels(JsonNode definition, double by) {
        for (String field : List.of("price", "top", "bottom", "value")) scale(definition, field, by);
        for (String line : List.of("a", "b")) scale(definition.path(line), "price", by);
        for (String side : List.of("upper", "lower")) {
            scale(definition, side, by);
            for (String point : List.of("a", "b")) scale(definition.path(side).path(point), "price", by);
        }
    }

    private static void scale(JsonNode node, String field, double by) {
        if (!(node instanceof ObjectNode object) || !node.path(field).isNumber()) return;
        object.put(field, BigDecimal.valueOf(node.path(field).asDouble() * by).round(new MathContext(10)).doubleValue());
    }

    /**
     * What an indicator's level is multiplied by: a moving average moves with the price, an RSI does not, an average of
     * the volume moves the other way. Found by calculating the alert's own indicator on the stored candles twice, once
     * at {@code factor} times the price, so it holds for every setting and formula. 1 (left alone) when it cannot be told.
     */
    private double indicatorScale(String symbol, String chartInterval, JsonNode definition, double factor) {
        try {
            ChartTechnicalIndicatorService service = indicators.getIfAvailable();
            if (service == null) return 1;
            List<IndicatorConfiguration> configurations = ChartAlertService.configurations(definition.path("indicators"));
            String target = definition.path("target").asString(configurations.getLast().id());
            String output = definition.path("output").asString("");
            Map<Long, Double> plain = values(service, symbol, chartInterval, configurations, target, output, 1);
            Map<Long, Double> scaled = values(service, symbol, chartInterval, configurations, target, output, factor);
            List<Double> ratios = plain.entrySet().stream().sorted(Map.Entry.<Long, Double>comparingByKey().reversed())
                    .filter(point -> Math.abs(point.getValue()) > 1e-9 && scaled.containsKey(point.getKey())).limit(COMPARED_POINTS)
                    .map(point -> scaled.get(point.getKey()) / point.getValue()).toList();
            for (double expected : new double[]{factor, 1 / factor, 1}) {
                if (!ratios.isEmpty() && ratios.stream().allMatch(ratio -> Math.abs(ratio / expected - 1) < RATIO_TOLERANCE)) {
                    return 1 / expected;
                }
            }
            log.info("Chart alert level on {} {} left as it is: {} does not move with the price evenly", symbol, chartInterval, target);
        } catch (RuntimeException unavailable) {
            log.warn("Chart alert level on {} {} left as it is: {}", symbol, chartInterval, unavailable.toString());
        }
        return 1;
    }

    private Map<Long, Double> values(ChartTechnicalIndicatorService service, String symbol, String interval,
                                     List<IndicatorConfiguration> configurations, String target, String output, double priceFactor) {
        var batch = service.calculateForScan(symbol, interval, candles(symbol, interval, null, priceFactor),
                new IndicatorBatchRequest(null, null, configurations),
                (other, period, to) -> candles(other, period, to, other.equalsIgnoreCase(symbol) ? priceFactor : 1));
        Map<Long, Double> values = new HashMap<>();
        batch.indicators().stream().filter(view -> target.equals(view.id()) && view.error() == null)
                .flatMap(view -> view.series().stream()).filter(series -> series.key().equals(output))
                .flatMap(series -> series.points().stream()).forEach(point -> values.put(point.timestamp(), point.value()));
        return values;
    }

    /** The newest stored candles, oldest first, as if every price were {@code priceFactor} times higher. */
    private List<Candle> candles(String symbol, String interval, Long to, double priceFactor) {
        List<Candle> newest = new ArrayList<>(jdbc.query("""
                select timestamp, open_price, high_price, low_price, close_price, volume from candles
                where symbol = ? and time_interval = ? and timestamp <= ? order by timestamp desc limit ?
                """, (row, number) -> {
            long volume = row.getLong(6);
            Long traded = row.wasNull() ? null : Math.round(volume / priceFactor);
            return new Candle(symbol, interval, row.getLong(1), row.getDouble(2) * priceFactor, row.getDouble(3) * priceFactor,
                    row.getDouble(4) * priceFactor, row.getDouble(5) * priceFactor, traded);
        }, symbol, interval, to == null ? Long.MAX_VALUE : to, CANDLES));
        Collections.reverse(newest);
        return newest;
    }

    private JsonNode read(String text) {
        try {
            JsonNode node = json.readTree(text);
            return node.isObject() ? node : null;
        } catch (RuntimeException unreadable) {
            log.warn("A stored chart drawing or alert could not be read while applying a split");
            return null;
        }
    }
}
