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
 * the same answer, so retries and missed-run replays are safe.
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
    ExitPlan plan(String stored) {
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

    /** Whether this stock has a trade still waiting for its open or still running on this interval. */
    boolean hasOpen(long assetId, TimeInterval interval) {
        return Boolean.TRUE.equals(db.queryForObject("""
                select exists(select 1 from custom_alert_trade_plans p join custom_alert_events e on e.id = p.event_id
                              where e.stock_asset_id = ? and e.interval = ? and e.deleted_at is null
                                and p.status in ('AWAITING_FILL', 'ACTIVE'))
                """, Boolean.class, assetId, interval.name()));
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
                where e.stock_asset_id = ? and e.interval = ? and e.deleted_at is null and p.status in ('AWAITING_FILL', 'ACTIVE')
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
                               updated_at = current_timestamp where event_id = ? and status = 'AWAITING_FILL'
                        """, fill.notFilled().name(), fill.timestamp(), finite(fill.open()), stored.eventId());
            }
            if (!fill.filled()) {
                return db.update("""
                        update custom_alert_trade_plans set status = 'UNAVAILABLE', reason = ?, fill_timestamp = ?, fill_open = ?,
                               updated_at = current_timestamp where event_id = ? and status = 'AWAITING_FILL'
                        """, fill.entered().unavailable().name(), fill.timestamp(), finite(fill.open()), stored.eventId());
            }
            Levels entered = fill.entered().levels();
            db.update("""
                    update custom_alert_trade_plans set status = 'ACTIVE', fill_timestamp = ?, fill_open = ?, entry_price = ?,
                           stop_price = ?, target_price = ?, uncapped_target_price = ?, reward_risk = ?, risk_atr = ?, risk_percent = ?,
                           qualified = ?, qualification = ?, updated_at = current_timestamp
                    where event_id = ? and status = 'AWAITING_FILL'
                    """, fill.timestamp(), fill.open(), entered.entry(), entered.stop(), entered.target(), entered.uncappedTarget(),
                    entered.rewardRisk(), entered.riskAtr(), entered.riskPercent(), fill.check() == Check.QUALIFIED, fill.check().name(),
                    stored.eventId());
            stored = new OpenPlan(stored.eventId(), stored.candle(), stored.spec(), stored.version(), stored.side(), stored.horizon(),
                    stored.costBps(), Status.ACTIVE, stored.atr(), stored.plannedEntry(), stored.plannedStop(), stored.plannedTarget(),
                    fill.check().name(), fill.timestamp(), entered.entry(), entered.stop(), entered.target());
        }
        Integer entryIndex = stored.fillTimestamp() == null ? null : indexByTime.get(stored.fillTimestamp());
        if (entryIndex == null || stored.entry() == null || stored.stop() == null) return 1;
        var resolution = ExitPlanPolicy.resolve(side, stored.stop(), stored.target(), candles, entryIndex, stored.horizon(), refiner);
        double risk = side.sign() * (stored.entry() - stored.stop());
        double exit = resolution.exitPrice() != null ? resolution.exitPrice() : resolution.markPrice();
        boolean ended = resolution.status().ended();
        db.update("""
                update custom_alert_trade_plans set status = ?, reason = ?, exit_timestamp = ?, exit_price = ?, candles_held = ?,
                       mark_price = ?, mark_timestamp = ?, horizon_close = ?, return_percent = ?, r_gross = ?, r_net = ?,
                       updated_at = current_timestamp
                where event_id = ? and status = 'ACTIVE'
                """, resolution.status().name(), ended ? resolution.reason().name() : null, resolution.exitTimestamp(),
                resolution.exitPrice(), resolution.candlesHeld(), resolution.markPrice(), resolution.markTimestamp(),
                resolution.horizonClose(), round(ExitPlanPolicy.returnPercent(side, stored.entry(), exit), 4),
                round(ExitPlanPolicy.grossR(side, stored.entry(), exit, risk), 4),
                round(ExitPlanPolicy.netR(side, stored.entry(), exit, risk, stored.costBps()), 4), stored.eventId());
        return 1;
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
