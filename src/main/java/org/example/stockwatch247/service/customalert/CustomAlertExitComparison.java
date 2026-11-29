package org.example.stockwatch247.service.customalert;

import org.example.stockwatch247.model.Candle;
import org.example.stockwatch247.model.enums.TimeInterval;
import org.example.stockwatch247.service.ExitPlan;
import org.example.stockwatch247.service.ExitPlanPolicy;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * "Other stop and target settings, in hindsight": a fixed menu of plans replayed on an alert's own completed triggers,
 * split into an earlier and a later half. Offered only once an alert has enough completed triggers spread over enough
 * trading days in each half, never sorted or highlighted by result, and always labelled as hindsight: a row that looks
 * best was picked by looking at the results. Replays use stored candles only and are kept until a trigger completes.
 */
@Service
public class CustomAlertExitComparison {
    /** The newest completed triggers replayed at most. */
    static final int MAX_TRIGGERS = 1000;

    private final JdbcTemplate db;
    private final int minimumTriggers;
    private final int minimumDays;
    private final Map<String, ComparisonView> memo = java.util.Collections.synchronizedMap(new LinkedHashMap<>(16, .75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, ComparisonView> eldest) {
            return size() > 200;
        }
    });

    public CustomAlertExitComparison(JdbcTemplate db,
                                     @Value("${custom-alerts.hindsight.minimum-triggers:100}") int minimumTriggers,
                                     @Value("${custom-alerts.hindsight.minimum-days:20}") int minimumDays) {
        this.db = db;
        this.minimumTriggers = Math.max(2, minimumTriggers);
        this.minimumDays = Math.max(1, minimumDays);
    }

    /** How far an alert is from the comparison: its completed triggers (recorded after it was saved) and the minimum. */
    public record Status(int completed, int minimum) {
        public boolean enough() { return completed >= minimum; }
    }

    public Status status(long alertId) {
        Integer completed = db.queryForObject("""
                select count(*) from custom_alert_events where alert_id = ? and deleted_at is null and outcome_status = 'COMPLETE'
                  and kind = 'TRIGGERED'
                """, Integer.class, alertId);
        return new Status(completed == null ? 0 : completed, minimumTriggers);
    }

    /** One half's counted trades: qualified, ended, one position per stock at a time; no mean below the minimum. */
    public record Half(int trades, Double meanNetR) { }

    /**
     * One setting: its plan, whether it is the alert's own, the share of entered trades within the risk limits, the two
     * halves, and the triggers whose next open prevented the entry.
     */
    public record Row(tools.jackson.databind.JsonNode plan, boolean yours, Integer qualifiedPercent, Half earlier, Half later, int notEntered) { }

    /**
     * {@code available} false: {@code reason} says why ({@code FEW_TRIGGERS} or {@code FEW_DAYS}). Otherwise the halves'
     * date ranges, the rows in their fixed order, and {@code unstable} when the earlier half's best row is not among the
     * later half's best three.
     */
    public record ComparisonView(boolean available, String reason, int completed, int minimum, int minimumDays, String side,
                                 LocalDate earlierFrom, LocalDate earlierTo, LocalDate laterFrom, LocalDate laterTo, List<Row> rows,
                                 boolean unstable) { }

    /** The settings every alert is compared with, in this order, on the alert's side. */
    static List<ExitPlan> menu(ExitPlan.Side side) {
        ExitPlan.Target time = new ExitPlan.TimeExit();
        return List.of(
                new ExitPlan(side, new ExitPlan.AtrStop(2), time),
                new ExitPlan(side, new ExitPlan.AtrStop(1.5), time),
                // Wider, but inside every interval's ATR ceiling (3 ATR daily): exactly 3 rounds past it.
                new ExitPlan(side, new ExitPlan.AtrStop(2.5), time),
                new ExitPlan(side, new ExitPlan.AtrStop(2), new ExitPlan.RewardRiskTarget(2)),
                new ExitPlan(side, new ExitPlan.PercentStop(5), time),
                new ExitPlan(side, new ExitPlan.StructureStop(10), time));
    }

    private record Trigger(long id, String symbol, TimeInterval interval, long candle, int horizon) { }

    /** The comparison for an alert on {@code side}, with its own plan first when it is not one of the menu's. */
    public ComparisonView compare(long alertId, ExitPlan own, ExitPlan.Side side) {
        List<Trigger> triggers = db.query("""
                select e.id, s.ticker_symbol, e.interval, e.candle_timestamp, e.outcome_candles from custom_alert_events e
                join stock_assets s on s.id = e.stock_asset_id
                where e.alert_id = ? and e.deleted_at is null and e.outcome_status = 'COMPLETE' and e.kind = 'TRIGGERED'
                order by e.candle_timestamp desc, e.id desc limit ?
                """, (row, index) -> new Trigger(row.getLong(1), row.getString(2), TimeInterval.valueOf(row.getString(3)), row.getLong(4),
                row.getInt(5)), alertId, MAX_TRIGGERS);
        triggers = new ArrayList<>(triggers);
        java.util.Collections.reverse(triggers);
        String key = alertId + ":" + side + ":" + (own == null ? "" : own.text()) + ":" + triggers.size() + ":"
                + (triggers.isEmpty() ? 0 : triggers.getLast().id());
        ComparisonView cached = memo.get(key);
        if (cached != null) return cached;
        ComparisonView view = compare(triggers, own, side);
        memo.put(key, view);
        return view;
    }

    private ComparisonView compare(List<Trigger> triggers, ExitPlan own, ExitPlan.Side side) {
        if (triggers.size() < minimumTriggers) {
            return new ComparisonView(false, "FEW_TRIGGERS", triggers.size(), minimumTriggers, minimumDays, side.name(),
                    null, null, null, null, List.of(), false);
        }
        int middle = triggers.size() / 2;
        List<Trigger> earlier = triggers.subList(0, middle);
        List<Trigger> later = triggers.subList(middle, triggers.size());
        if (days(earlier) < minimumDays || days(later) < minimumDays) {
            return new ComparisonView(false, "FEW_DAYS", triggers.size(), minimumTriggers, minimumDays, side.name(),
                    null, null, null, null, List.of(), false);
        }
        List<ExitPlan> plans = new ArrayList<>(menu(side));
        boolean ownInMenu = own != null && own.side() == side && plans.contains(own);
        if (own != null && own.side() == side && !ownInMenu) plans.addFirst(own);
        Map<String, List<Candle>> series = new HashMap<>();
        List<Row> rows = new ArrayList<>();
        for (ExitPlan plan : plans) {
            Tally first = tally(plan, earlier, series);
            Tally second = tally(plan, later, series);
            int entered = first.entered + second.entered;
            int qualified = first.qualifiedEntered + second.qualifiedEntered;
            rows.add(new Row(plan.toJson(), plan.equals(own), entered == 0 ? null : Math.round(qualified * 100f / entered),
                    first.half(), second.half(), first.notEntered + second.notEntered));
        }
        return new ComparisonView(true, null, triggers.size(), minimumTriggers, minimumDays, side.name(), date(earlier.getFirst()),
                date(earlier.getLast()), date(later.getFirst()), date(later.getLast()), rows, unstable(rows));
    }

    /** The earlier half's best row is not among the later half's best three: the differences are likely noise. */
    static boolean unstable(List<Row> rows) {
        List<Row> ranked = rows.stream().filter(row -> row.earlier().meanNetR() != null && row.later().meanNetR() != null).toList();
        if (ranked.size() < 4) return false;
        Row best = ranked.stream().max(java.util.Comparator.comparingDouble(row -> row.earlier().meanNetR())).orElseThrow();
        List<Row> laterTop = ranked.stream().sorted(java.util.Comparator.comparingDouble((Row row) -> row.later().meanNetR()).reversed())
                .limit(3).toList();
        return !laterTop.contains(best);
    }

    private static final class Tally {
        final List<Double> counted = new ArrayList<>();
        int entered;
        int qualifiedEntered;
        int notEntered;

        Half half() {
            Double mean = counted.size() < CustomAlertTradePlans.PlanResults.MINIMUM ? null
                    : Math.round(counted.stream().mapToDouble(Double::doubleValue).average().orElseThrow() * 100) / 100.0;
            return new Half(counted.size(), mean);
        }
    }

    private Tally tally(ExitPlan plan, List<Trigger> triggers, Map<String, List<Candle>> series) {
        Tally tally = new Tally();
        Map<String, Long> busyUntil = new HashMap<>();
        for (Trigger trigger : triggers) {
            List<Candle> candles = series.computeIfAbsent(trigger.symbol() + ":" + trigger.interval(),
                    ignored -> candles(trigger.symbol(), trigger.interval()));
            int index = indexOf(candles, trigger.candle());
            if (index < 0) continue;
            var followed = ExitPlanPolicy.followThrough(plan, candles, index, trigger.interval(), trigger.horizon(), ExitPlanPolicy.PARENT_BARS);
            if (followed.status() == ExitPlanPolicy.Status.NOT_FILLED) {
                tally.notEntered++;
                continue;
            }
            if (!followed.status().ended()) continue;
            tally.entered++;
            if (!followed.qualified()) continue;
            tally.qualifiedEntered++;
            String stock = trigger.symbol() + ":" + trigger.interval();
            Long until = busyUntil.get(stock);
            long entry = followed.fill().timestamp();
            if (until != null && entry <= until) continue;
            busyUntil.put(stock, followed.resolution().exitTimestamp());
            tally.counted.add(followed.netR(ExitPlanPolicy.COST_BPS));
        }
        return tally;
    }

    private List<Candle> candles(String symbol, TimeInterval interval) {
        return db.query("""
                select timestamp, open_price, high_price, low_price, close_price, volume from candles
                where symbol = ? and time_interval = ? order by timestamp
                """, (row, index) -> new Candle(symbol, CustomAlertFactsLoader.apiInterval(interval), row.getLong(1), row.getDouble(2),
                row.getDouble(3), row.getDouble(4), row.getDouble(5), row.getObject(6) == null ? 0L : row.getLong(6)),
                symbol, CustomAlertFactsLoader.apiInterval(interval));
    }

    private static int indexOf(List<Candle> candles, long timestamp) {
        int low = 0, high = candles.size() - 1;
        while (low <= high) {
            int middle = (low + high) >>> 1;
            long at = candles.get(middle).getTimestamp();
            if (at == timestamp) return middle;
            if (at < timestamp) low = middle + 1; else high = middle - 1;
        }
        return -1;
    }

    private static int days(List<Trigger> triggers) {
        Set<LocalDate> days = new HashSet<>();
        triggers.forEach(trigger -> days.add(date(trigger)));
        return days.size();
    }

    private static LocalDate date(Trigger trigger) {
        return LocalDate.ofInstant(Instant.ofEpochSecond(trigger.candle()), ZoneOffset.UTC);
    }
}
