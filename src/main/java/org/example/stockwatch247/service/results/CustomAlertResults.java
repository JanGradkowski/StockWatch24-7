package org.example.stockwatch247.service.results;

import org.example.stockwatch247.service.ExitPlan;
import org.example.stockwatch247.service.customalert.CustomAlertTradePlans;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * How the account's custom alerts did (docs/signal-results-plan.md, "Custom alerts"): one row per alert, from the same
 * triggers its own page counts. An alert with a trade plan is measured like a signal; one without a plan has no target,
 * stop or side, so only the price change after its follow-up window is known.
 */
@Service
public class CustomAlertResults {
    /**
     * @param rows    alerts with something to show, most results first
     * @param waiting alerts the filters allow that have no result yet
     */
    public record Report(List<Row> rows, int waiting) {
        public boolean any() { return !rows.isEmpty() || waiting > 0; }
    }

    /**
     * One alert.
     *
     * @param plan     its stop and target, or null
     * @param window   its follow-up window in candles
     * @param trades   with a plan: how its trades ended, qualified ones and projections together
     * @param replayed trades among those that were worked out after the fact, with a plan the alert got later
     * @param moves    without a plan: how the price moved
     */
    public record Row(long id, String name, ExitPlan plan, int window, SignalTally trades, int replayed, Moves moves) {
        public int results() { return trades != null ? trades.finished() : moves.finished(); }

        public boolean buy() { return plan != null && plan.side() == ExitPlan.Side.LONG; }

        /** False for a plan that only has a stop and a time limit. */
        public boolean hasTarget() { return plan != null && !(plan.target() instanceof ExitPlan.TimeExit); }

        public boolean enough() { return results() >= SignalTally.MINIMUM; }

        public boolean few() { return results() < SignalTally.FEW; }

        public Double average() { return trades != null ? trades.average() : moves.average(); }

        public Double median() { return trades != null ? trades.median() : moves.median(); }
    }

    /** Price changes after the follow-up window: {@code finished} less {@code higher} and {@code lower} did not move. */
    public record Moves(int finished, int higher, int lower, Double average, Double median) {
    }

    /** One trigger with its trade, if the alert follows any. */
    private record Trigger(String kind, long stock, String interval, long candle, Double change, String spec, int horizon, String status,
                           boolean qualified, Long fill, Long exit, Double result, boolean replayed) {
    }

    private record Alert(long id, String name, ExitPlan plan, int window, List<Trigger> triggers) {
    }

    private final JdbcTemplate jdbc;
    private final CustomAlertTradePlans plans;

    public CustomAlertResults(JdbcTemplate jdbc, CustomAlertTradePlans plans) {
        this.jdbc = jdbc;
        this.plans = plans;
    }

    /** The account's alerts under the page's interval, side, plan and date filters; a date is the trigger candle's. */
    @Transactional(readOnly = true)
    public Report report(long userId, SignalResultsFilter filter) {
        List<Row> rows = new ArrayList<>();
        int waiting = 0;
        for (Alert alert : alerts(userId)) {
            // Without a plan there is neither a side nor a qualified trade to filter on.
            if (alert.plan() == null && (filter.buy() != null || filter.qualified() != null)) continue;
            if (filter.buy() != null && filter.buy() != (alert.plan().side() == ExitPlan.Side.LONG)) continue;
            Row row = alert.plan() == null ? moves(alert, filter) : trades(alert, filter);
            if (row.results() > 0) rows.add(row);
            else waiting++;
        }
        rows.sort(Comparator.comparingInt((Row row) -> -row.results()).thenComparing(Row::name, String.CASE_INSENSITIVE_ORDER).thenComparing(Row::id));
        return new Report(rows, waiting);
    }

    /** In the order {@link CustomAlertTradePlans.Positions} needs: each stock's trades by their entry. */
    private List<Alert> alerts(long userId) {
        Map<Long, Alert> alerts = new LinkedHashMap<>();
        jdbc.query("""
                select a.id, a.name, a.exit_plan, a.outcome_candles, e.id event_id, e.kind, e.stock_asset_id, e.interval, e.candle_timestamp,
                       case when e.outcome_status = 'COMPLETE' then e.outcome_return end change, p.spec, p.horizon_candles, p.status,
                       p.qualified, p.fill_timestamp, p.exit_timestamp, p.return_percent, p.origin
                from custom_alerts a
                left join custom_alert_events e on e.alert_id = a.id and e.deleted_at is null
                left join custom_alert_trade_plans p on p.event_id = e.id
                where a.user_id = ?
                order by a.id, e.stock_asset_id, e.interval, p.fill_timestamp nulls last, e.id
                """, row -> {
            Alert alert = alerts.get(row.getLong("id"));
            if (alert == null) {
                alert = new Alert(row.getLong("id"), row.getString("name"), plans.plan(row.getString("exit_plan")), row.getInt("outcome_candles"), new ArrayList<>());
                alerts.put(alert.id(), alert);
            }
            if (row.getObject("event_id") != null) alert.triggers().add(trigger(row));
        }, userId);
        return List.copyOf(alerts.values());
    }

    private static Trigger trigger(ResultSet row) throws SQLException {
        return new Trigger(row.getString("kind"), row.getLong("stock_asset_id"), row.getString("interval"), row.getLong("candle_timestamp"),
                row.getObject("change", Double.class), row.getString("spec"), row.getInt("horizon_candles"), row.getString("status"),
                row.getBoolean("qualified"), row.getObject("fill_timestamp", Long.class), row.getObject("exit_timestamp", Long.class),
                row.getObject("return_percent", Double.class), "REPLAY".equals(row.getString("origin")));
    }

    private static Row moves(Alert alert, SignalResultsFilter filter) {
        List<Double> changes = alert.triggers().stream().filter(trigger -> trigger.change() != null && matches(trigger, filter)).map(Trigger::change).toList();
        return new Row(alert.id(), alert.name(), null, alert.window(), null, 0,
                new Moves(changes.size(), (int) changes.stream().filter(change -> change > 0).count(), (int) changes.stream().filter(change -> change < 0).count(),
                        SignalTally.mean(changes), SignalTally.median(changes)));
    }

    /**
     * The trades the alert's own page counts, plus the projections it counts apart. Which trades overlap is decided
     * before the filters, so a filter never brings back a trade the alert's page leaves out.
     */
    private static Row trades(Alert alert, SignalResultsFilter filter) {
        String spec = alert.plan().text();
        var positions = new CustomAlertTradePlans.Positions();
        List<Trigger> counted = alert.triggers().stream()
                .filter(trigger -> spec.equals(trigger.spec()) && trigger.horizon() == alert.window() && ending(trigger) != null
                        && trigger.result() != null && !"MATCHED_ON_APPLY".equals(trigger.kind()))
                .filter(trigger -> !trigger.qualified() || positions.opens(trigger.stock(), trigger.interval(), trigger.fill(), trigger.exit()))
                .filter(trigger -> matches(trigger, filter) && (filter.qualified() == null || filter.qualified() == trigger.qualified()))
                .toList();
        List<Double> results = counted.stream().map(Trigger::result).toList();
        SignalTally tally = new SignalTally(counted.size(), count(counted, SignalEnding.TARGET), count(counted, SignalEnding.STOPPED),
                count(counted, SignalEnding.TIME), (int) counted.stream().filter(Trigger::qualified).count(), SignalTally.mean(results),
                SignalTally.median(results), null, (int) counted.stream().map(Trigger::stock).distinct().count(), null, null);
        return new Row(alert.id(), alert.name(), alert.plan(), alert.window(), tally,
                (int) counted.stream().filter(Trigger::replayed).count(), null);
    }

    private static boolean matches(Trigger trigger, SignalResultsFilter filter) {
        LocalDate date = SignalResult.date(trigger.candle());
        return (filter.interval() == null || filter.interval().equals(trigger.interval()))
                && (filter.from() == null || !date.isBefore(filter.from())) && (filter.to() == null || !date.isAfter(filter.to()));
    }

    private static int count(List<Trigger> trades, SignalEnding ending) {
        return (int) trades.stream().filter(trade -> ending(trade) == ending).count();
    }

    private static SignalEnding ending(Trigger trigger) {
        return switch (trigger.status() == null ? "" : trigger.status()) {
            case "TARGET_REACHED" -> SignalEnding.TARGET;
            case "STOPPED" -> SignalEnding.STOPPED;
            case "TIME_STOPPED" -> SignalEnding.TIME;
            default -> null;
        };
    }
}
