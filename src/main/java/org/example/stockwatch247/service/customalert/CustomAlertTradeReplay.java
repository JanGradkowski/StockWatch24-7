package org.example.stockwatch247.service.customalert;

import org.example.stockwatch247.model.Candle;
import org.example.stockwatch247.model.enums.TimeInterval;
import org.example.stockwatch247.service.ExitPlan;
import org.example.stockwatch247.service.ExitPlanPolicy;
import org.example.stockwatch247.service.ExitPlanPolicy.Check;
import org.example.stockwatch247.service.ExitPlanPolicy.FollowThrough;
import org.example.stockwatch247.service.ExitPlanPolicy.Levels;
import org.example.stockwatch247.service.ExitPlanPolicy.Status;
import org.example.stockwatch247.service.TradeExecutionService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Applies a custom alert's trade plan to the triggers it already has. Saving a new plan or follow-up window replays it
 * on every trigger from the stored candles, under the same rules a live trade follows ({@link ExitPlanPolicy}), so each
 * trigger shows the alert's current plan. Those rows are marked {@code REPLAY}: worked out after the fact. A trigger
 * whose levels were announced at its close under another plan keeps them in {@code sent_*}; going back to that plan
 * makes it {@code LIVE} again. Replays never notify anyone. Without a plan, the alert's trades are removed.
 */
@Service
public class CustomAlertTradeReplay {
    private final JdbcTemplate db;
    private final CustomAlertCandles stored;
    private TradeExecutionService executions;

    public CustomAlertTradeReplay(JdbcTemplate db, CustomAlertCandles stored) {
        this.db = db;
        this.stored = stored;
    }

    @Autowired(required = false)
    void configureExecutions(TradeExecutionService executions) {
        this.executions = executions;
    }

    /** One trigger and its current trade, if any. */
    private record Trigger(long id, String symbol, TimeInterval interval, long candle, String origin, String spec,
                           Integer horizon, String version, Double plannedEntry, Double plannedStop, Double plannedTarget,
                           String sentSpec, Double sentEntry, Double sentStop, Double sentTarget) {
        boolean hasTrade() { return spec != null; }
    }

    /** What a trigger's row keeps of the levels announced at its close: none, or those of an earlier plan. */
    private record Sent(String spec, Double entry, Double stop, Double target) {
        static final Sent NONE = new Sent(null, null, null, null);
    }

    /**
     * Follows {@code plan} over {@code horizon} candles on every trigger of the alert and stores the results; with no
     * plan, removes the alert's trades. Runs in the caller's transaction. Returns how many triggers it changed.
     */
    public int replay(long alertId, ExitPlan plan, int horizon) {
        if (plan == null) {
            return db.update("delete from custom_alert_trade_plans p using custom_alert_events e where e.id = p.event_id and e.alert_id = ?",
                    alertId);
        }
        List<Trigger> triggers = db.query("""
                select e.id, s.ticker_symbol, e.interval, e.candle_timestamp, p.origin, p.spec, p.horizon_candles, p.plan_version,
                       p.planned_entry, p.planned_stop, p.planned_target, p.sent_spec, p.sent_entry, p.sent_stop, p.sent_target
                from custom_alert_events e join stock_assets s on s.id = e.stock_asset_id
                left join custom_alert_trade_plans p on p.event_id = e.id
                where e.alert_id = ? and e.deleted_at is null order by e.id
                """, (row, index) -> trigger(row), alertId);
        String spec = plan.text();
        Map<String, List<Candle>> series = new HashMap<>();
        Map<String, ExitPlanPolicy.BarRefiner> refiners = new HashMap<>();
        List<Object[]> rows = new ArrayList<>();
        for (Trigger trigger : triggers) {
            // Already on this plan and window under the current rules: nothing to change.
            if (spec.equals(trigger.spec()) && Integer.valueOf(horizon).equals(trigger.horizon())
                    && ExitPlanPolicy.RULES.equals(trigger.version())) continue;
            String key = trigger.symbol() + ":" + trigger.interval();
            List<Candle> candles = series.computeIfAbsent(key, ignored -> stored.completed(trigger.symbol(), trigger.interval()));
            ExitPlanPolicy.BarRefiner refiner = refiners.computeIfAbsent(key, ignored -> executions == null ? ExitPlanPolicy.PARENT_BARS
                    : executions.refiner(trigger.symbol(), trigger.interval()));
            int index = CustomAlertCandles.indexOf(candles, trigger.candle());
            FollowThrough followed = index < 0
                    ? new FollowThrough(Status.UNAVAILABLE, ExitPlanPolicy.Unavailable.INVALID_CANDLES, null, null, null)
                    : ExitPlanPolicy.followThrough(plan, candles, index, trigger.interval(), horizon, refiner);
            rows.add(row(trigger, plan, horizon, followed));
        }
        if (rows.isEmpty()) return 0;
        db.batchUpdate(UPSERT, rows);
        return rows.size();
    }

    /** What the row keeps of the levels announced at the trigger close, now that its trade follows {@code spec}. */
    private static Sent sent(Trigger trigger, String spec) {
        if (!trigger.hasTrade()) return Sent.NONE;
        if ("LIVE".equals(trigger.origin())) {
            // A live trade on this same plan stays live; one on another plan keeps what was announced then.
            if (spec.equals(trigger.spec()) || trigger.plannedStop() == null) return Sent.NONE;
            return new Sent(trigger.spec(), trigger.plannedEntry(), trigger.plannedStop(), trigger.plannedTarget());
        }
        // Back to the plan that was announced: live again.
        if (spec.equals(trigger.sentSpec())) return Sent.NONE;
        return new Sent(trigger.sentSpec(), trigger.sentEntry(), trigger.sentStop(), trigger.sentTarget());
    }

    /** LIVE when the trade still follows the plan announced at the trigger close, REPLAY otherwise. */
    private static String origin(Trigger trigger, String spec) {
        boolean announced = "LIVE".equals(trigger.origin()) ? spec.equals(trigger.spec()) : spec.equals(trigger.sentSpec());
        return trigger.hasTrade() && announced ? "LIVE" : "REPLAY";
    }

    private static Object[] row(Trigger trigger, ExitPlan plan, int horizon, FollowThrough followed) {
        String spec = plan.text();
        String origin = origin(trigger, spec);
        Sent sent = "LIVE".equals(origin) ? Sent.NONE : sent(trigger, spec);
        Levels announced = followed.announced();
        var fill = followed.fill();
        Levels entered = followed.entered();
        var resolution = followed.resolution();
        Status status = followed.status();
        String reason = switch (status) {
            case UNAVAILABLE -> followed.unavailable() != null ? followed.unavailable().name()
                    : fill != null && fill.entered() != null && fill.entered().unavailable() != null ? fill.entered().unavailable().name() : null;
            case NOT_FILLED -> fill.notFilled().name();
            case TARGET_REACHED, STOPPED, TIME_STOPPED -> resolution.reason().name();
            default -> null;
        };
        Check check = entered != null ? fill.check() : announced == null ? null : announced.check();
        Double exit = resolution == null ? null : resolution.exitPrice() != null ? resolution.exitPrice() : resolution.markPrice();
        boolean ended = status.ended();
        return new Object[] {
                trigger.id(), ExitPlanPolicy.RULES, spec, plan.side().signal().name(), horizon, ExitPlanPolicy.COST_BPS,
                status.name(), reason,
                announced == null ? null : announced.atr(),
                announced == null ? null : announced.entry(),
                announced == null ? null : announced.stop(),
                announced == null ? null : announced.target(),
                fill == null ? null : fill.timestamp(),
                fill == null ? null : finite(fill.open()),
                entered == null ? null : entered.entry(),
                entered == null ? null : entered.stop(),
                entered == null ? null : entered.target(),
                entered != null ? entered.uncappedTarget() : announced == null ? null : announced.uncappedTarget(),
                entered != null ? entered.rewardRisk() : announced == null ? null : announced.rewardRisk(),
                entered != null ? entered.riskAtr() : announced == null ? null : announced.riskAtr(),
                entered != null ? entered.riskPercent() : announced == null ? null : announced.riskPercent(),
                check == null ? null : check == Check.QUALIFIED,
                check == null ? null : check.name(),
                ended ? resolution.exitTimestamp() : null,
                ended ? resolution.exitPrice() : null,
                resolution == null ? null : resolution.candlesHeld(),
                resolution == null ? null : resolution.markPrice(),
                resolution == null ? null : resolution.markTimestamp(),
                resolution == null ? null : resolution.horizonClose(),
                entered == null || exit == null ? null : round(ExitPlanPolicy.returnPercent(entered.side(), entered.entry(), exit)),
                entered == null || exit == null ? null : round(ExitPlanPolicy.grossR(entered.side(), entered.entry(), exit, entered.risk())),
                entered == null || exit == null ? null
                        : round(ExitPlanPolicy.netR(entered.side(), entered.entry(), exit, entered.risk(), ExitPlanPolicy.COST_BPS)),
                origin, sent.spec(), sent.entry(), sent.stop(), sent.target()
        };
    }

    /** Every column is written, so nothing of the trade it replaces is left behind. */
    private static final String UPSERT = """
            insert into custom_alert_trade_plans (event_id, plan_version, spec, side, horizon_candles, cost_bps, status, reason, atr,
                planned_entry, planned_stop, planned_target, fill_timestamp, fill_open, entry_price, stop_price, target_price,
                uncapped_target_price, reward_risk, risk_atr, risk_percent, qualified, qualification, exit_timestamp, exit_price,
                candles_held, mark_price, mark_timestamp, horizon_close, return_percent, r_gross, r_net, origin, sent_spec,
                sent_entry, sent_stop, sent_target, replayed_at, updated_at)
            values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?,
                    current_timestamp, current_timestamp)
            on conflict (event_id) do update set plan_version = excluded.plan_version, spec = excluded.spec, side = excluded.side,
                horizon_candles = excluded.horizon_candles, cost_bps = excluded.cost_bps, status = excluded.status,
                reason = excluded.reason, atr = excluded.atr, planned_entry = excluded.planned_entry,
                planned_stop = excluded.planned_stop, planned_target = excluded.planned_target,
                fill_timestamp = excluded.fill_timestamp, fill_open = excluded.fill_open, entry_price = excluded.entry_price,
                stop_price = excluded.stop_price, target_price = excluded.target_price,
                uncapped_target_price = excluded.uncapped_target_price, reward_risk = excluded.reward_risk,
                risk_atr = excluded.risk_atr, risk_percent = excluded.risk_percent, qualified = excluded.qualified,
                qualification = excluded.qualification, exit_timestamp = excluded.exit_timestamp, exit_price = excluded.exit_price,
                candles_held = excluded.candles_held, mark_price = excluded.mark_price, mark_timestamp = excluded.mark_timestamp,
                horizon_close = excluded.horizon_close, return_percent = excluded.return_percent, r_gross = excluded.r_gross,
                r_net = excluded.r_net, origin = excluded.origin, sent_spec = excluded.sent_spec, sent_entry = excluded.sent_entry,
                sent_stop = excluded.sent_stop, sent_target = excluded.sent_target, replayed_at = excluded.replayed_at,
                updated_at = excluded.updated_at
            """;

    private static Trigger trigger(ResultSet row) throws SQLException {
        return new Trigger(row.getLong("id"), row.getString("ticker_symbol"), TimeInterval.valueOf(row.getString("interval")),
                row.getLong("candle_timestamp"), row.getString("origin"), row.getString("spec"), (Integer) row.getObject("horizon_candles"),
                row.getString("plan_version"), number(row, "planned_entry"), number(row, "planned_stop"), number(row, "planned_target"),
                row.getString("sent_spec"), number(row, "sent_entry"), number(row, "sent_stop"), number(row, "sent_target"));
    }

    private static Double number(ResultSet row, String column) throws SQLException {
        Object value = row.getObject(column);
        return value instanceof Number number ? number.doubleValue() : null;
    }

    private static Double finite(double value) {
        return Double.isFinite(value) ? value : null;
    }

    private static double round(double value) {
        return Math.round(value * 10_000) / 10_000.0;
    }
}
