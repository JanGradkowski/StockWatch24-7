package org.example.stockwatch247.service.customalert;

import org.example.stockwatch247.model.Candle;
import org.example.stockwatch247.model.StockAsset;
import org.example.stockwatch247.model.enums.TimeInterval;
import org.example.stockwatch247.service.ExitPlan;
import org.example.stockwatch247.service.ExitPlanPolicy;
import org.example.stockwatch247.service.ExitPlanPolicy.Check;
import org.example.stockwatch247.service.ExitPlanPolicy.Levels;
import org.example.stockwatch247.service.ExitPlanPolicy.Status;
import org.example.stockwatch247.service.TradeExecutionService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Custom alert triggers followed as paper trades (table {@code custom_alert_trade_plans}). A trigger of an alert with a
 * trade plan gets a row when it is recorded, with the levels announced at its close; every later check of the stock
 * fills it at the next open and follows it until the stop, the target or the end of the alert's follow-up window.
 * The rules are {@link ExitPlanPolicy}'s; this class only stores them. Following again from the stored levels gives
 * the same answer, so retries and missed-run replays are safe. A plan saved later is applied to the triggers recorded
 * before by {@link CustomAlertTradeReplay}; its rows are followed on from there like the others, and a row whose plan
 * changed while a check ran is left alone ({@code and spec = ?}).
 */
@Service
public class CustomAlertTradePlans {
    private static final Logger log = LoggerFactory.getLogger(CustomAlertTradePlans.class);

    private final JdbcTemplate db;
    private final ObjectMapper json;
    private TradeExecutionService executions;

    public CustomAlertTradePlans(JdbcTemplate db, ObjectMapper json) {
        this.db = db;
        this.json = json;
    }

    @Autowired(required = false)
    void configureExecutions(TradeExecutionService executions) {
        this.executions = executions;
    }

    /** The plan stored on an alert, or null when it has none or it does not read. */
    public ExitPlan plan(String stored) {
        if (stored == null || stored.isBlank()) return null;
        try {
            return ExitPlan.parse(json.readTree(stored));
        } catch (RuntimeException unreadable) {
            return null;
        }
    }

    /**
     * Opens the trade of a new trigger: the levels at its close, waiting for the next candle's open. Called in the
     * transaction that recorded the trigger.
     */
    void open(long eventId, String storedPlan, int horizon, List<Candle> candles, int index, TimeInterval interval) {
        ExitPlan plan = plan(storedPlan);
        if (plan == null) return;
        Candle trigger = candles.get(index);
        var built = ExitPlanPolicy.levels(plan, candles, index, interval, trigger.getClosePrice() == null ? Double.NaN : trigger.getClosePrice());
        if (!built.available()) {
            db.update("""
                    insert into custom_alert_trade_plans (event_id, plan_version, spec, side, horizon_candles, cost_bps, status, reason)
                    values (?, ?, ?, ?, ?, ?, 'UNAVAILABLE', ?) on conflict (event_id) do nothing
                    """, eventId, ExitPlanPolicy.RULES, plan.text(), plan.side().signal().name(), horizon, ExitPlanPolicy.COST_BPS,
                    built.unavailable().name());
            return;
        }
        Levels levels = built.levels();
        db.update("""
                insert into custom_alert_trade_plans (event_id, plan_version, spec, side, horizon_candles, cost_bps, status, atr,
                    planned_entry, planned_stop, planned_target, uncapped_target_price, reward_risk, risk_atr, risk_percent,
                    qualified, qualification)
                values (?, ?, ?, ?, ?, ?, 'AWAITING_FILL', ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) on conflict (event_id) do nothing
                """, eventId, ExitPlanPolicy.RULES, plan.text(), plan.side().signal().name(), horizon, ExitPlanPolicy.COST_BPS,
                levels.atr(), levels.entry(), levels.stop(), levels.target(), levels.uncappedTarget(), levels.rewardRisk(),
                levels.riskAtr(), levels.riskPercent(), levels.qualified(), levels.check().name());
    }

    /**
     * Trades still waiting for their open or running, and trades that ended before their window did: those still need
     * the window's last close, so "held to the time limit" can be compared with them.
     */
    private static final String UNFINISHED = """
            (p.status in ('AWAITING_FILL', 'ACTIVE')
             or (p.status in ('TARGET_REACHED', 'STOPPED', 'TIME_STOPPED') and p.horizon_close is null))""";

    /** Whether this stock has a trade on this interval that a check still has to move on. */
    boolean hasOpen(long assetId, TimeInterval interval) {
        return Boolean.TRUE.equals(db.queryForObject("""
                select exists(select 1 from custom_alert_trade_plans p join custom_alert_events e on e.id = p.event_id
                              where e.stock_asset_id = ? and e.interval = ? and e.deleted_at is null and """ + UNFINISHED + ")",
                Boolean.class, assetId, interval.name()));
    }

    private record OpenPlan(long eventId, long candle, String spec, String version, String side, int horizon, int costBps,
                            Status status, Double atr, Double plannedEntry, Double plannedStop, Double plannedTarget,
                            String qualification, Long fillTimestamp, Double entry, Double stop, Double target) { }

    private static OpenPlan openPlan(ResultSet row) throws SQLException {
        return new OpenPlan(row.getLong("event_id"), row.getLong("candle_timestamp"), row.getString("spec"),
                row.getString("plan_version"), row.getString("side"), row.getInt("horizon_candles"), row.getInt("cost_bps"),
                Status.valueOf(row.getString("status")), number(row, "atr"), number(row, "planned_entry"),
                number(row, "planned_stop"), number(row, "planned_target"), row.getString("qualification"),
                (Long) row.getObject("fill_timestamp"), number(row, "entry_price"), number(row, "stop_price"), number(row, "target_price"));
    }

    /**
     * Moves this stock's open trades on to the candles the check loaded: fills those whose next candle exists, then
     * follows each entered one from its entry candle. Returns how many rows changed.
     */
    int advance(StockAsset asset, TimeInterval interval, List<Candle> candles) {
        List<OpenPlan> open = db.query("""
                select p.*, e.candle_timestamp from custom_alert_trade_plans p join custom_alert_events e on e.id = p.event_id
                where e.stock_asset_id = ? and e.interval = ? and e.deleted_at is null and """ + UNFINISHED + """

                order by p.event_id limit 500
                """, (row, index) -> openPlan(row), asset.getId(), interval.name());
        if (open.isEmpty() || candles.isEmpty()) return 0;
        Map<Long, Integer> indexByTime = new HashMap<>();
        for (int at = 0; at < candles.size(); at++) indexByTime.put(candles.get(at).getTimestamp(), at);
        ExitPlanPolicy.BarRefiner refiner = executions == null ? ExitPlanPolicy.PARENT_BARS
                : executions.refiner(asset.getTickerSymbol(), interval);
        int changed = 0;
        for (OpenPlan plan : open) {
            try {
                changed += advance(plan, candles, indexByTime, interval, refiner);
            } catch (RuntimeException failure) {
                if (org.example.stockwatch247.service.InfrastructureRecovery.isDatabaseUnavailable(failure)) throw failure;
                log.warn("Trade plan of custom alert trigger {} could not be followed", plan.eventId(), failure);
            }
        }
        return changed;
    }

    private int advance(OpenPlan stored, List<Candle> candles, Map<Long, Integer> indexByTime, TimeInterval interval,
                        ExitPlanPolicy.BarRefiner refiner) {
        // Rows opened under other rules are shown as stored and not moved on.
        if (!ExitPlanPolicy.RULES.equals(stored.version())) return 0;
        ExitPlan plan = plan(stored.spec());
        Integer index = indexByTime.get(stored.candle());
        if (plan == null || index == null) return 0;
        ExitPlan.Side side = plan.side();
        if (stored.status() == Status.AWAITING_FILL) {
            Levels announced = new Levels(side, stored.plannedEntry(), stored.plannedStop(), stored.plannedTarget(), null,
                    stored.atr(), Check.valueOf(stored.qualification()));
            var fill = ExitPlanPolicy.fill(plan, announced, candles, index, interval);
            if (fill == null) return 0;
            if (fill.notFilled() != null) {
                return db.update("""
                        update custom_alert_trade_plans set status = 'NOT_FILLED', reason = ?, fill_timestamp = ?, fill_open = ?,
                               updated_at = current_timestamp where event_id = ? and status = 'AWAITING_FILL' and spec = ?
                        """, fill.notFilled().name(), fill.timestamp(), finite(fill.open()), stored.eventId(), stored.spec());
            }
            if (!fill.filled()) {
                return db.update("""
                        update custom_alert_trade_plans set status = 'UNAVAILABLE', reason = ?, fill_timestamp = ?, fill_open = ?,
                               updated_at = current_timestamp where event_id = ? and status = 'AWAITING_FILL' and spec = ?
                        """, fill.entered().unavailable().name(), fill.timestamp(), finite(fill.open()), stored.eventId(), stored.spec());
            }
            Levels entered = fill.entered().levels();
            db.update("""
                    update custom_alert_trade_plans set status = 'ACTIVE', fill_timestamp = ?, fill_open = ?, entry_price = ?,
                           stop_price = ?, target_price = ?, uncapped_target_price = ?, reward_risk = ?, risk_atr = ?, risk_percent = ?,
                           qualified = ?, qualification = ?, updated_at = current_timestamp
                    where event_id = ? and status = 'AWAITING_FILL' and spec = ?
                    """, fill.timestamp(), fill.open(), entered.entry(), entered.stop(), entered.target(), entered.uncappedTarget(),
                    entered.rewardRisk(), entered.riskAtr(), entered.riskPercent(), fill.check() == Check.QUALIFIED, fill.check().name(),
                    stored.eventId(), stored.spec());
            stored = new OpenPlan(stored.eventId(), stored.candle(), stored.spec(), stored.version(), stored.side(), stored.horizon(),
                    stored.costBps(), Status.ACTIVE, stored.atr(), stored.plannedEntry(), stored.plannedStop(), stored.plannedTarget(),
                    fill.check().name(), fill.timestamp(), entered.entry(), entered.stop(), entered.target());
        }
        Integer entryIndex = stored.fillTimestamp() == null ? null : indexByTime.get(stored.fillTimestamp());
        if (entryIndex == null || stored.entry() == null || stored.stop() == null) return 1;
        if (stored.status().ended()) {
            // Ended before its window: only the window's last close is still to come.
            int last = entryIndex + stored.horizon() - 1;
            if (last >= candles.size()) return 0;
            return db.update("update custom_alert_trade_plans set horizon_close = ?, updated_at = current_timestamp where event_id = ? and spec = ?",
                    candles.get(last).getClosePrice(), stored.eventId(), stored.spec());
        }
        var resolution = ExitPlanPolicy.resolve(side, stored.stop(), stored.target(), candles, entryIndex, stored.horizon(), refiner);
        double risk = side.sign() * (stored.entry() - stored.stop());
        double exit = resolution.exitPrice() != null ? resolution.exitPrice() : resolution.markPrice();
        boolean ended = resolution.status().ended();
        db.update("""
                update custom_alert_trade_plans set status = ?, reason = ?, exit_timestamp = ?, exit_price = ?, candles_held = ?,
                       mark_price = ?, mark_timestamp = ?, horizon_close = ?, return_percent = ?, r_gross = ?, r_net = ?,
                       updated_at = current_timestamp
                where event_id = ? and status = 'ACTIVE' and spec = ?
                """, resolution.status().name(), ended ? resolution.reason().name() : null, resolution.exitTimestamp(),
                resolution.exitPrice(), resolution.candlesHeld(), resolution.markPrice(), resolution.markTimestamp(),
                resolution.horizonClose(), round(ExitPlanPolicy.returnPercent(side, stored.entry(), exit), 4),
                round(ExitPlanPolicy.grossR(side, stored.entry(), exit, risk), 4),
                round(ExitPlanPolicy.netR(side, stored.entry(), exit, risk, stored.costBps()), 4), stored.eventId(), stored.spec());
        return 1;
    }

    // ------------------------------------------------------------------ reading

    /**
     * One trigger's trade as the pages show it. Prices are null where the trade has not got that far; {@code rNet},
     * {@code rGross} and {@code returnPercent} are "so far" while it runs.
     */
    public record PlanView(long eventId, ExitPlan plan, String spec, int horizon, int costBps, String status, String reason,
                           Double atr, Double plannedEntry, Double plannedStop, Double plannedTarget, Long fillTimestamp,
                           Double fillOpen, Double entry, Double stop, Double target, Double uncappedTarget, Double rewardRisk,
                           Double riskAtr, Double riskPercent, Boolean qualified, String qualification, Long exitTimestamp,
                           Double exitPrice, Integer candlesHeld, Double markPrice, Long markTimestamp, Double horizonClose,
                           Double returnPercent, Double rGross, Double rNet, String origin, String sentSpec, Double sentEntry,
                           Double sentStop, Double sentTarget) {
        /** Worked out after the fact with the alert's current plan, not followed from the trigger's close. */
        public boolean replayed() { return "REPLAY".equals(origin); }
        /** A replay of a trigger whose levels were announced at its close under an earlier plan: those levels. */
        public boolean sent() { return sentStop != null; }
        public boolean isLong() { return plan == null || plan.side() == ExitPlan.Side.LONG; }
        public boolean unavailable() { return "UNAVAILABLE".equals(status); }
        public boolean awaitingFill() { return "AWAITING_FILL".equals(status); }
        public boolean active() { return "ACTIVE".equals(status); }
        public boolean notFilled() { return "NOT_FILLED".equals(status); }
        public boolean ended() { return Status.valueOf(status).ended(); }
        public boolean entered() { return entry != null; }
        public boolean projection() { return !Boolean.TRUE.equals(qualified); }
        /** ATR, PERCENT or STRUCTURE. */
        public String stopKind() {
            return plan == null ? null : switch (plan.stop()) {
                case ExitPlan.AtrStop ignored -> "ATR";
                case ExitPlan.PercentStop ignored -> "PERCENT";
                case ExitPlan.StructureStop ignored -> "STRUCTURE";
            };
        }
        /** The stop's number: its ATR multiple, its percent, or its candles. */
        public double stopValue() {
            return plan == null ? 0 : switch (plan.stop()) {
                case ExitPlan.AtrStop atr -> atr.multiple();
                case ExitPlan.PercentStop percent -> percent.percent();
                case ExitPlan.StructureStop structure -> structure.candles();
            };
        }
        public boolean timeExit() { return plan == null || plan.target() instanceof ExitPlan.TimeExit; }
        public Double targetMultiple() { return plan != null && plan.target() instanceof ExitPlan.RewardRiskTarget rr ? rr.multiple() : null; }
        public Double risk() { return entry == null || stop == null ? null : (isLong() ? entry - stop : stop - entry); }
        public boolean capped() { return uncappedTarget != null; }
    }

    private PlanView view(ResultSet row) throws SQLException {
        String spec = row.getString("spec");
        return new PlanView(row.getLong("event_id"), plan(spec), spec, row.getInt("horizon_candles"), row.getInt("cost_bps"),
                row.getString("status"), row.getString("reason"), number(row, "atr"), number(row, "planned_entry"),
                number(row, "planned_stop"), number(row, "planned_target"), (Long) row.getObject("fill_timestamp"),
                number(row, "fill_open"), number(row, "entry_price"), number(row, "stop_price"), number(row, "target_price"),
                number(row, "uncapped_target_price"), number(row, "reward_risk"), number(row, "risk_atr"),
                number(row, "risk_percent"), (Boolean) row.getObject("qualified"), row.getString("qualification"),
                (Long) row.getObject("exit_timestamp"), number(row, "exit_price"), (Integer) row.getObject("candles_held"),
                number(row, "mark_price"), (Long) row.getObject("mark_timestamp"), number(row, "horizon_close"),
                number(row, "return_percent"), number(row, "r_gross"), number(row, "r_net"), row.getString("origin"),
                row.getString("sent_spec"), number(row, "sent_entry"), number(row, "sent_stop"), number(row, "sent_target"));
    }

    /** A trigger's trade, or null when it has none. The caller has checked the trigger is the user's. */
    public PlanView forTrigger(long eventId) {
        return db.query("select * from custom_alert_trade_plans where event_id = ?", (row, index) -> view(row), eventId)
                .stream().findFirst().orElse(null);
    }

    /** The trades of an alert's triggers, by trigger id. The caller has checked the alert is the user's. */
    public Map<Long, PlanView> forAlert(long alertId) {
        Map<Long, PlanView> views = new HashMap<>();
        db.query("""
                select p.* from custom_alert_trade_plans p join custom_alert_events e on e.id = p.event_id
                where e.alert_id = ? and e.deleted_at is null
                """, row -> {
            PlanView view = view(row);
            views.put(view.eventId(), view);
        }, alertId);
        return views;
    }

    /**
     * How an alert's trades did under its current plan. The headline counts qualified trades that ended, from triggers
     * recorded after the alert was saved, one position per stock at a time, whether followed live or replayed after the
     * plan was set ({@code replayed}); everything else is counted apart.
     *
     * @param counted      trades in the headline
     * @param holdNetR     the same trades held to the time limit instead (mean net R over {@code holdCount} of them)
     * @param overlapped   qualified trades left out because the stock already had a counted trade running
     * @param atSave       ended trades of triggers recorded when the alert was saved
     * @param otherPlans   triggers followed with earlier plan settings or another follow-up window
     * @param replayed     counted trades worked out after the fact (the plan was set after their trigger)
     */
    public record PlanResults(ExitPlan plan, int horizon, int costBps, int counted, Double meanNetR, Double medianNetR,
                              Double worstNetR, int targets, int stops, int timeExits, Double holdNetR, int holdCount,
                              int overlapped, int atSave, int projections, Double projectionNetR, int notEntered, int open,
                              int unavailable, int otherPlans, int replayed) {
        /** Counted trades followed from their trigger's close. */
        public int live() { return counted - replayed; }
        /** No average is shown below this many counted trades. */
        public static final int MINIMUM = 10;
        /** Below this many the figures come with a warning that they can still change a lot. */
        public static final int FEW = 30;
        public boolean showMean() { return counted >= MINIMUM && meanNetR != null; }
        public boolean few() { return counted < FEW; }
        public boolean any() { return counted + overlapped + atSave + projections + notEntered + open + unavailable + otherPlans > 0; }
        public String side() { return plan.side() == ExitPlan.Side.LONG ? "BUY" : "SELL"; }
        public String stopKind() {
            return switch (plan.stop()) {
                case ExitPlan.AtrStop ignored -> "ATR";
                case ExitPlan.PercentStop ignored -> "PERCENT";
                case ExitPlan.StructureStop ignored -> "STRUCTURE";
            };
        }
        /** The stop's number as people write it: "2", "2.5", "10". */
        public String stopValue() {
            return switch (plan.stop()) {
                case ExitPlan.AtrStop atr -> plain(atr.multiple());
                case ExitPlan.PercentStop percent -> plain(percent.percent());
                case ExitPlan.StructureStop structure -> String.valueOf(structure.candles());
            };
        }
        public String targetKind() { return plan.target() instanceof ExitPlan.RewardRiskTarget ? "REWARD_RISK" : "TIME"; }
        public String targetValue() { return plan.target() instanceof ExitPlan.RewardRiskTarget rr ? plain(rr.multiple()) : ""; }

        /** What is counted apart from the headline, in order, leaving out what is zero. */
        public List<Part> apart() {
            List<Part> parts = new java.util.ArrayList<>();
            if (overlapped > 0) parts.add(new Part("customAlerts.kpi.apart.overlapped", overlapped, null));
            if (atSave > 0) parts.add(new Part("customAlerts.kpi.apart.atSave", atSave, null));
            if (projections > 0) parts.add(projectionNetR == null || projections < MINIMUM
                    ? new Part("customAlerts.kpi.apart.projectionsNoMean", projections, null)
                    : new Part("customAlerts.kpi.apart.projections", projections, projectionNetR));
            if (notEntered > 0) parts.add(new Part("customAlerts.kpi.apart.notEntered", notEntered, null));
            if (open > 0) parts.add(new Part("customAlerts.kpi.apart.open", open, null));
            if (unavailable > 0) parts.add(new Part("customAlerts.kpi.apart.unavailable", unavailable, null));
            if (otherPlans > 0) parts.add(new Part("customAlerts.kpi.apart.other", otherPlans, null));
            return parts;
        }
    }

    /** One "counted apart" item: its message key, its count and, for projections, their mean net R. */
    public record Part(String key, int count, Double r) { }

    private static String plain(double value) {
        return java.math.BigDecimal.valueOf(value).stripTrailingZeros().toPlainString();
    }

    private record Row(String kind, long stock, String interval, PlanView view) { }

    /** One position per stock and interval at a time. Asked in the order of the entries. */
    public static final class Positions {
        private final Map<String, Long> busyUntil = new HashMap<>();

        /** True for a trade that counts, which keeps its stock busy until {@code exit}; false while an earlier one still ran. */
        public boolean opens(long stock, String interval, Long fill, Long exit) {
            String key = stock + ":" + interval;
            Long until = busyUntil.get(key);
            if (until != null && fill != null && fill <= until) return false;
            busyUntil.put(key, exit);
            return true;
        }
    }

    /** The alert's results under {@code plan} and {@code horizon}; null without a plan. */
    public PlanResults results(long alertId, ExitPlan plan, int horizon) {
        if (plan == null) return null;
        List<Row> rows = db.query("""
                select e.kind, e.stock_asset_id, e.interval, p.* from custom_alert_trade_plans p
                join custom_alert_events e on e.id = p.event_id
                where e.alert_id = ? and e.deleted_at is null order by e.stock_asset_id, e.interval, p.fill_timestamp nulls last, e.id
                """, (row, index) -> new Row(row.getString("kind"), row.getLong("stock_asset_id"), row.getString("interval"), view(row)),
                alertId);
        String spec = plan.text();
        List<Double> counted = new java.util.ArrayList<>();
        List<Double> held = new java.util.ArrayList<>();
        List<Double> projections = new java.util.ArrayList<>();
        int targets = 0, stops = 0, timeExits = 0, overlapped = 0, atSave = 0, notEntered = 0, open = 0, unavailable = 0, other = 0;
        int replayed = 0;
        Positions positions = new Positions();
        for (Row row : rows) {
            PlanView view = row.view();
            if (!spec.equals(view.spec()) || view.horizon() != horizon) {
                other++;
                continue;
            }
            switch (view.status()) {
                case "UNAVAILABLE" -> unavailable++;
                case "NOT_FILLED" -> notEntered++;
                case "AWAITING_FILL", "ACTIVE" -> open++;
                default -> {
                    if ("MATCHED_ON_APPLY".equals(row.kind())) {
                        atSave++;
                    } else if (!Boolean.TRUE.equals(view.qualified())) {
                        projections.add(view.rNet());
                    } else {
                        if (!positions.opens(row.stock(), row.interval(), view.fillTimestamp(), view.exitTimestamp())) {
                            overlapped++;
                        } else {
                            counted.add(view.rNet());
                            if (view.replayed()) replayed++;
                            switch (view.status()) {
                                case "TARGET_REACHED" -> targets++;
                                case "STOPPED" -> stops++;
                                default -> timeExits++;
                            }
                            if (view.horizonClose() != null && view.risk() != null && view.risk() > 0) {
                                held.add(ExitPlanPolicy.netR(plan.side(), view.entry(), view.horizonClose(), view.risk(), view.costBps()));
                            }
                        }
                    }
                }
            }
        }
        return new PlanResults(plan, horizon, ExitPlanPolicy.COST_BPS, counted.size(), mean(counted), median(counted),
                counted.stream().min(Double::compare).orElse(null), targets, stops, timeExits, mean(held), held.size(), overlapped,
                atSave, projections.size(), mean(projections), notEntered, open, unavailable, other, replayed);
    }

    private static Double mean(List<Double> values) {
        return values.isEmpty() ? null : round(values.stream().mapToDouble(Double::doubleValue).average().orElseThrow(), 2);
    }

    private static Double median(List<Double> values) {
        if (values.isEmpty()) return null;
        double[] sorted = values.stream().mapToDouble(Double::doubleValue).sorted().toArray();
        int middle = sorted.length / 2;
        return round(sorted.length % 2 == 1 ? sorted[middle] : (sorted[middle - 1] + sorted[middle]) / 2, 2);
    }

    private static Double number(ResultSet row, String column) throws SQLException {
        Object value = row.getObject(column);
        return value instanceof Number number ? number.doubleValue() : null;
    }

    private static Double finite(double value) {
        return Double.isFinite(value) ? value : null;
    }

    private static double round(double value, int decimals) {
        double scale = Math.pow(10, decimals);
        return Math.round(value * scale) / scale;
    }
}
