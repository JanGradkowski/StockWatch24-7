package org.example.stockwatch247.service.customalert;

import org.example.stockwatch247.model.User;
import org.example.stockwatch247.model.enums.TimeInterval;
import org.example.stockwatch247.repository.UserRepository;
import org.example.stockwatch247.service.UserInputException;
import org.example.stockwatch247.service.customalert.CustomAlertService.SaveCommand;
import org.example.stockwatch247.service.customalert.CustomAlertService.TargetCommand;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Alerts whose conditions read different candles, on stored candles: a daily alert waits for the week to finish, needs
 * proof that it has, records which week it read, and is previewed as it would have been checked.
 */
@SpringBootTest(properties = {"alerts.schedule.enabled=false", "alerts.email.enabled=false", "custom-alerts.background-enabled=false"})
@Transactional
class CustomAlertConditionIntervalsIntegrationTest {
    @Autowired private CustomAlertService alerts;
    @Autowired private CustomAlertEngine engine;
    @Autowired private CustomAlertPreview preview;
    @Autowired private CustomAlertTriggerChart charts;
    @Autowired private ElliottHistoryBuilder histories;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper json;
    @Autowired private UserRepository users;

    private User owner;
    private String symbol;
    private long list;

    @BeforeEach
    void aStockOnAWatchlist() {
        String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 8);
        owner = users.findById(jdbc.queryForObject("""
                insert into users (email, password_hash, first_name, last_name, is_verified)
                values (?, 'test-hash', 'Two', 'Intervals', true) returning id
                """, Long.class, "intervals-" + suffix + "@example.com")).orElseThrow();
        symbol = "ZEI" + suffix.substring(0, 5).toUpperCase();
        jdbc.update("insert into stock_assets (ticker_symbol, company_name, exchange, currency, instrument_type) values (?, ?, 'TEST', 'USD', 'EQUITY')",
                symbol, symbol + " Inc.");
        list = jdbc.queryForObject("insert into watchlists (user_id, name) values (?, 'Mine') returning id", Long.class, owner.getId());
        jdbc.update("insert into watchlist_members (watchlist_id, stock_asset_id) select ?, id from stock_assets where ticker_symbol = ?", list, symbol);
    }

    private static long epoch(LocalDate day) { return day.atStartOfDay(ZoneOffset.UTC).toEpochSecond(); }

    private void candle(String interval, LocalDate day, double close) {
        jdbc.update("""
                insert into candles (symbol, time_interval, timestamp, open_price, high_price, low_price, close_price, volume, updated_at)
                values (?, ?, ?, ?, ?, ?, ?, 1000000, current_timestamp)
                """, symbol, interval, epoch(day), close, close + 1, close - 1, close);
    }

    private void days(LocalDate from, LocalDate to, double close) {
        for (LocalDate day = from; !day.isAfter(to); day = day.plusDays(1)) {
            if (day.getDayOfWeek() != DayOfWeek.SATURDAY && day.getDayOfWeek() != DayOfWeek.SUNDAY) candle("1d", day, close);
        }
    }

    private SaveCommand command(String rule, String... intervals) {
        return new SaveCommand("Two intervals", "", List.of(intervals), json.readTree(rule), "BECOMES_TRUE", 0, 3, true,
                List.of(new TargetCommand(list, "ALL_MEMBERS", List.of())), false, true, null);
    }

    /** The weekly close above 105 and the daily close above 100. */
    private static final String WEEK_AND_DAY = """
            {"version":1,"match":"ALL","groups":[{"id":"g1","match":"ALL","conditions":[
              {"id":"c1","kind":"VALUE","timeframe":"1wk","subject":{"kind":"PRICE","field":"CLOSE"},"operator":"ABOVE",
               "compare":{"kind":"VALUE","value":105}},
              {"id":"c2","kind":"VALUE","subject":{"kind":"PRICE","field":"CLOSE"},"operator":"ABOVE",
               "compare":{"kind":"VALUE","value":100}}]}]}
            """;

    @Test
    void aDailyAlertReadsAWeekOnceItHasFinishedAndTheNextOneIsStored() {
        LocalDate monday = LocalDate.of(2026, 1, 5);
        days(monday, LocalDate.of(2026, 1, 15), 101);
        candle("1wk", monday, 100);
        candle("1wk", monday.plusWeeks(1), 110);
        var alert = alerts.create(owner, command(WEEK_AND_DAY, "DAILY"));
        engine.establishBaselines();
        assertThat(alerts.states(owner, alert.id())).extracting(CustomAlertService.StockStateView::state)
                .as("the week that closed above 105 is still running").containsExactly("NOT_MATCHING");

        candle("1d", LocalDate.of(2026, 1, 16), 101);
        assertThat(engine.evaluate(symbol, TimeInterval.DAILY, null).triggered()).as("its Friday reads the week before").isZero();
        candle("1d", LocalDate.of(2026, 1, 19), 101);
        assertThat(engine.evaluate(symbol, TimeInterval.DAILY, null).triggered())
                .as("Monday, but no later weekly candle proves the stored one was final").isZero();

        candle("1wk", monday.plusWeeks(2), 90);
        candle("1d", LocalDate.of(2026, 1, 20), 101);
        assertThat(engine.evaluate(symbol, TimeInterval.DAILY, null).triggered()).as("the finished week counts, the new one does not").isEqualTo(1);
        candle("1d", LocalDate.of(2026, 1, 21), 101);
        assertThat(engine.evaluate(symbol, TimeInterval.DAILY, null).triggered()).as("still true").isZero();

        long event = jdbc.queryForObject("select id from custom_alert_events where alert_id = ?", Long.class, alert.id());
        var trigger = alerts.trigger(owner, event);
        var weekly = trigger.evidence().path("conditions").get(0).path("facts");
        assertThat(weekly.path("timeframe").asString()).isEqualTo("1wk");
        assertThat(weekly.path("candle").asLong()).isEqualTo(epoch(monday.plusWeeks(1)));
        assertThat(weekly.path("value").asDouble()).isEqualTo(110);
        assertThat(trigger.evidence().path("conditions").get(1).path("facts").has("candle")).isFalse();
        assertThat(trigger.ruleText()).isEqualTo("""
                All of these:
                - On weekly candles: Close price is above 105
                - Close price is above 100""");
        assertThat(jdbc.queryForObject("select definition::text from custom_alerts where id = ?", String.class, alert.id())).contains("1wk");

        // Its page can switch between the daily chart and a weekly one that ends on the week the check read.
        var chart = charts.chart(owner, event);
        assertThat(chart.interval()).isEqualTo("DAILY");
        assertThat(chart.trigger()).isEqualTo(epoch(LocalDate.of(2026, 1, 20)));
        assertThat(chart.longer()).singleElement().satisfies(weeks -> {
            assertThat(weeks.interval()).isEqualTo("WEEKLY");
            assertThat(weeks.trigger()).isEqualTo(epoch(monday.plusWeeks(1)));
            assertThat(weeks.candles()).extracting(candle -> candle[0].longValue()).contains(epoch(monday), epoch(monday.plusWeeks(1)));
            assertThat(weeks.triggers()).isEmpty();
            assertThat(weeks.trade()).isNull();
            assertThat(weeks.longer()).isEmpty();
        });
    }

    @Test
    void theFirstCheckWaitsWhileTheStoredWeeksAreLongOver() {
        LocalDate monday = LocalDate.of(2026, 1, 5);
        for (int week = 0; week < 2; week++) candle("1wk", monday.plusWeeks(week), 110);
        LocalDate later = monday.plusWeeks(8);
        days(later, later.plusDays(3), 101);
        var alert = alerts.create(owner, command(WEEK_AND_DAY, "DAILY"));
        engine.establishBaselines();
        assertThat(jdbc.queryForMap("select status, last_evaluated_timestamp from custom_alert_states where alert_id = ?", alert.id()))
                .as("January's week says nothing about March").containsEntry("status", "INSUFFICIENT_HISTORY")
                .containsEntry("last_evaluated_timestamp", null);

        for (int week = 2; week <= 8; week++) candle("1wk", monday.plusWeeks(week), 110);
        candle("1d", later.plusDays(4), 101);
        assertThat(engine.evaluate(symbol, TimeInterval.DAILY, null).triggered()).as("it matched all along, so it is the baseline").isZero();
        assertThat(alerts.states(owner, alert.id())).extracting(CustomAlertService.StockStateView::state).containsExactly("MATCHING");
    }

    @Test
    void aConditionMustReadLongerCandlesThanEveryIntervalOfItsAlert() {
        assertThatThrownBy(() -> alerts.create(owner, command(WEEK_AND_DAY, "DAILY", "WEEKLY"))).isInstanceOf(UserInputException.class)
                .hasMessage("A condition can only read longer candles than the alert is checked on.");
        assertThat(alerts.create(owner, command(WEEK_AND_DAY.replace("1wk", "1mo"), "DAILY", "WEEKLY")).intervals())
                .containsExactly("DAILY", "WEEKLY");
    }

    @Test
    void aTestReplaysEachDayWithTheWeekItKnewAndPreparesTheWeeklyWaveHistory() {
        LocalDate monday = LocalDate.of(2025, 1, 6);
        int weeks = 60;
        days(monday, monday.plusWeeks(weeks).minusDays(3), 101);
        for (int week = 0; week <= weeks; week++) candle("1wk", monday.plusWeeks(week), week % 10 == 5 ? 110 : 100);
        var shown = preview.preview(owner, new CustomAlertPreview.PreviewCommand("DAILY", json.readTree(WEEK_AND_DAY), symbol, "BECOMES_TRUE",
                0, 1, List.of(), null, null));
        assertThat(shown.history()).extracting(CustomAlertPreview.HistoryPoint::timestamp).as("the Monday after each week that closed at 110")
                .containsExactly(epoch(monday.plusWeeks(6)), epoch(monday.plusWeeks(16)), epoch(monday.plusWeeks(26)), epoch(monday.plusWeeks(36)),
                        epoch(monday.plusWeeks(46)), epoch(monday.plusWeeks(56)));

        String weeklyWave = """
                {"version":1,"match":"ALL","groups":[{"id":"g1","match":"ALL","conditions":[
                  {"id":"c1","kind":"PATTERN","timeframe":"1wk","family":"ELLIOTT_WAVE","status":"UNDER_WAY","direction":"BULLISH",
                   "patterns":["WAVE_III_END"],"window":{"mode":"ANY","candles":26}}]}]}
                """;
        var command = new CustomAlertPreview.PreviewCommand("DAILY", json.readTree(weeklyWave), symbol, "EVERY_CANDLE", 0, 1, List.of(), null, null);
        preview.preview(owner, command);
        assertThat(jdbc.queryForList("""
                select c.interval from custom_alert_elliott_coverage c join stock_assets s on s.id = c.stock_asset_id where s.ticker_symbol = ?
                """, String.class, symbol)).as("only the weekly count is read").containsExactly("WEEKLY");
        int slices = 0;
        while (histories.buildNextSlice() && slices < 20) slices++;
        String key = jdbc.queryForObject("""
                select c.settings_key from custom_alert_elliott_coverage c join stock_assets s on s.id = c.stock_asset_id
                where s.ticker_symbol = ? and c.status = 'READY'
                """, String.class, symbol);
        // Wave II ended in week 40 and was recognised in week 42; week 50's count shows the end of wave III.
        wave(key, "WAVE_II_END", monday.plusWeeks(42), monday.plusWeeks(40), 95);
        wave(key, "WAVE_III_END", monday.plusWeeks(50), monday.plusWeeks(48), 130);
        var replayed = preview.preview(owner, command);
        assertThat(replayed.elliottHistory()).isEqualTo("READY");
        assertThat(replayed.history()).extracting(CustomAlertPreview.HistoryPoint::timestamp).as("weeks 43 to 50, day by day").hasSize(40)
                .startsWith(epoch(monday.plusWeeks(43))).endsWith(epoch(monday.plusWeeks(50).plusDays(4)));
    }

    private void wave(String key, String stage, LocalDate confirmed, LocalDate anchor, double price) {
        jdbc.update("""
                insert into custom_alert_elliott_signals (stock_asset_id, interval, settings_key, pattern, stage, bullish, score,
                    confirmed_at, known_at, anchor_at, price)
                select id, 'WEEKLY', ?, ?, ?, true, 80, ?, ?, ?, ? from stock_assets where ticker_symbol = ?
                """, key, "ELLIOTT_BULLISH_" + stage, stage, epoch(confirmed), epoch(confirmed), epoch(anchor), price, symbol);
    }
}
