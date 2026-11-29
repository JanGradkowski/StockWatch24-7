package org.example.stockwatch247.service.customalert;

import org.example.stockwatch247.model.User;
import org.example.stockwatch247.repository.UserRepository;
import org.example.stockwatch247.service.ExitPlan;
import org.example.stockwatch247.service.customalert.CustomAlertExitComparison.Half;
import org.example.stockwatch247.service.customalert.CustomAlertExitComparison.Row;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The hindsight comparison: offered only once an alert has enough completed triggers on enough days, with the fixed menu
 * in its order and the alert's own plan first, each split into an earlier and a later half.
 */
@SpringBootTest(properties = {"alerts.schedule.enabled=false", "alerts.email.enabled=false",
        "custom-alerts.hindsight.minimum-triggers=6", "custom-alerts.hindsight.minimum-days=3"})
@Transactional
class CustomAlertExitComparisonIntegrationTest {
    @Autowired private CustomAlertService alerts;
    @Autowired private CustomAlertExitComparison comparison;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper json;
    @Autowired private UserRepository users;

    private final List<Long> days = new ArrayList<>();

    private User user() {
        String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 8);
        long id = jdbc.queryForObject("""
                insert into users (email, password_hash, first_name, last_name, is_verified)
                values (?, 'test-hash', 'Hind', 'Sight', true) returning id
                """, Long.class, "hindsight-" + suffix + "@example.com");
        return users.findById(id).orElseThrow();
    }

    /** A stock with 80 weekday candles: calm (ATR 2), slowly rising so trades end in the black. */
    private String stock() {
        String symbol = "ZH" + UUID.randomUUID().toString().replace("-", "").substring(0, 5).toUpperCase();
        jdbc.update("insert into stock_assets (ticker_symbol, company_name, exchange, currency, instrument_type) values (?, ?, 'TEST', 'USD', 'EQUITY')",
                symbol, symbol);
        LocalDate day = LocalDate.of(2026, 1, 5);
        days.clear();
        for (int i = 0; i < 80; i++) {
            while (day.getDayOfWeek() == DayOfWeek.SATURDAY || day.getDayOfWeek() == DayOfWeek.SUNDAY) day = day.plusDays(1);
            long time = day.atStartOfDay(ZoneOffset.UTC).toEpochSecond();
            double close = 100 + i * 0.1;
            jdbc.update("""
                    insert into candles (symbol, time_interval, timestamp, open_price, high_price, low_price, close_price, volume, updated_at)
                    values (?, '1d', ?, ?, ?, ?, ?, 1000, current_timestamp)
                    """, symbol, time, close - 0.1, close, close - 2, close);
            days.add(time);
            day = day.plusDays(1);
        }
        return symbol;
    }

    private long alert(User owner, String symbol, String plan) {
        long list = jdbc.queryForObject("insert into watchlists (user_id, name) values (?, 'H') returning id", Long.class, owner.getId());
        jdbc.update("insert into watchlist_members (watchlist_id, stock_asset_id) select ?, id from stock_assets where ticker_symbol = ?", list, symbol);
        return alerts.create(owner, new CustomAlertService.SaveCommand("Hindsight", "", List.of("DAILY"), json.readTree("""
                {"version":1,"match":"ALL","groups":[{"id":"g1","match":"ALL","conditions":[{"id":"c1","kind":"VALUE",
                 "subject":{"kind":"PRICE","field":"CLOSE"},"operator":"ABOVE","compare":{"kind":"VALUE","value":1}}]}]}
                """), "BECOMES_TRUE", 0, 3, false, List.of(new CustomAlertService.TargetCommand(list, "ALL_MEMBERS", List.of())),
                false, true, null, plan == null ? null : json.readTree(plan))).id();
    }

    private void completedTrigger(long alertId, String symbol, int candle, String kind) {
        jdbc.update("""
                insert into custom_alert_events (alert_id, stock_asset_id, interval, candle_timestamp, kind, close_price, revision,
                                                 rule_text, evidence, matched_conditions, total_conditions, outcome_candles, outcome_status)
                select ?, id, 'DAILY', ?, ?, 100, 1, 'rule', '{}', 1, 1, 3, 'COMPLETE' from stock_assets where ticker_symbol = ?
                """, alertId, days.get(candle), kind, symbol);
    }

    @Test
    void itWaitsForEnoughTriggersAndEnoughDays() {
        User owner = user();
        String symbol = stock();
        long alertId = alert(owner, symbol, null);
        for (int candle : new int[]{30, 31, 32, 33, 34}) completedTrigger(alertId, symbol, candle, "TRIGGERED");
        // Triggers recorded at save do not count towards the minimum.
        completedTrigger(alertId, symbol, 35, "MATCHED_ON_APPLY");
        assertThat(comparison.status(alertId).completed()).isEqualTo(5);
        assertThat(comparison.status(alertId).enough()).isFalse();
        var few = comparison.compare(alertId, null, ExitPlan.Side.LONG);
        assertThat(few.available()).isFalse();
        assertThat(few.reason()).isEqualTo("FEW_TRIGGERS");
        assertThat(few.rows()).isEmpty();

        // Six triggers on three days in each half (30, 31, 32 | 33, 34, 40): enough.
        completedTrigger(alertId, symbol, 40, "TRIGGERED");
        assertThat(comparison.compare(alertId, null, ExitPlan.Side.LONG).available()).isTrue();

        // Six triggers of two stocks on the same three days: each half covers two days, too few to compare.
        String other = stock();
        long crowded = alert(owner, other, null);
        jdbc.update("insert into watchlist_members (watchlist_id, stock_asset_id) select w.id, s.id from watchlists w, stock_assets s "
                + "where w.user_id = ? and s.ticker_symbol = ? on conflict do nothing", owner.getId(), symbol);
        for (int candle : new int[]{30, 31, 32}) {
            completedTrigger(crowded, other, candle, "TRIGGERED");
            completedTrigger(crowded, symbol, candle, "TRIGGERED");
        }
        var sameDays = comparison.compare(crowded, null, ExitPlan.Side.LONG);
        assertThat(sameDays.available()).isFalse();
        assertThat(sameDays.reason()).isEqualTo("FEW_DAYS");
    }

    @Test
    void theMenuKeepsItsOrderWithTheAlertsOwnPlanFirst() {
        User owner = user();
        String symbol = stock();
        String own = "{\"side\":\"LONG\",\"stop\":{\"kind\":\"PERCENT\",\"percent\":3},\"target\":{\"kind\":\"TIME\"}}";
        long alertId = alert(owner, symbol, own);
        for (int candle = 30; candle < 60; candle += 2) completedTrigger(alertId, symbol, candle, "TRIGGERED");
        ExitPlan plan = ExitPlan.parse(json.readTree(own));

        var view = comparison.compare(alertId, plan, ExitPlan.Side.LONG);
        assertThat(view.available()).isTrue();
        assertThat(view.completed()).isEqualTo(15);
        assertThat(view.rows()).hasSize(7);
        assertThat(view.rows().getFirst().yours()).isTrue();
        assertThat(view.rows().getFirst().plan().toString()).isEqualTo(plan.text());
        assertThat(view.rows().stream().skip(1).map(row -> row.plan().toString()).toList())
                .isEqualTo(CustomAlertExitComparison.menu(ExitPlan.Side.LONG).stream().map(ExitPlan::text).toList());
        // Triggers every other candle with a three-candle window overlap, so a stock counts one trade at a time.
        Row first = view.rows().get(1);
        assertThat(first.earlier().trades() + first.later().trades()).isLessThan(15).isGreaterThan(0);
        assertThat(first.earlier().meanNetR()).as("no mean below ten trades").isNull();
        assertThat(view.earlierFrom()).isBefore(view.laterFrom());

        // The alert's plan when it is one of the menu's: marked there, not repeated.
        ExitPlan menuPlan = CustomAlertExitComparison.menu(ExitPlan.Side.LONG).get(3);
        var marked = comparison.compare(alertId, menuPlan, ExitPlan.Side.LONG);
        assertThat(marked.rows()).hasSize(6);
        assertThat(marked.rows().get(3).yours()).isTrue();
        // Another side: the menu only.
        assertThat(comparison.compare(alertId, plan, ExitPlan.Side.SHORT).rows()).hasSize(6).noneMatch(Row::yours);
    }

    @Test
    void theEarlierBestMissingFromTheLaterTopThreeIsFlagged() {
        Row a = row(1.0, -0.5);
        Row b = row(0.2, 0.9);
        Row c = row(0.1, 0.8);
        Row d = row(0.0, 0.7);
        assertThat(CustomAlertExitComparison.unstable(List.of(a, b, c, d))).isTrue();
        assertThat(CustomAlertExitComparison.unstable(List.of(row(1.0, 1.0), b, c, d))).isFalse();
        assertThat(CustomAlertExitComparison.unstable(List.of(a, b, c))).as("too few rows to say").isFalse();
    }

    private Row row(double earlier, double later) {
        return new Row(null, false, 100, new Half(12, earlier), new Half(12, later), 0);
    }
}
