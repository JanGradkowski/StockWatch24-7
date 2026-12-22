package org.example.stockwatch247.service;

import jakarta.persistence.EntityManager;
import org.example.stockwatch247.model.Candle;
import org.example.stockwatch247.model.StockAsset;
import org.example.stockwatch247.model.User;
import org.example.stockwatch247.model.enums.InstrumentType;
import org.example.stockwatch247.model.enums.TimeInterval;
import org.example.stockwatch247.repository.StockAssetRepository;
import org.example.stockwatch247.repository.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.time.temporal.TemporalAdjusters;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** What a 4:1 split does to the prices an account chose itself, against the real schema. */
@SpringBootTest(properties = "alerts.schedule.enabled=false")
@Transactional
class SplitRescalingIntegrationTest {
    private static final String SYMBOL = "ZZSPL";

    @Autowired private JdbcTemplate jdbc;
    @Autowired private CorporateActionService corporateActions;
    @Autowired private VirtualTradeService trades;
    @Autowired private ChartAlertService chartAlerts;
    @Autowired private ObjectMapper json;
    @Autowired private CandleBatchStore candles;
    @Autowired private UserRepository users;
    @Autowired private StockAssetRepository assets;
    @Autowired private EntityManager entityManager;

    private User user;
    private StockAsset asset;
    /** A Monday five weeks back; the split takes effect on the Monday after it. */
    private LocalDate monday;

    @BeforeEach
    void setUp() {
        user = new User();
        user.setEmail("split-" + UUID.randomUUID() + "@example.com");
        user.setFirstName("Split");
        user.setLastName("Test");
        user.setVerified(true);
        user.setPasswordHash("unused");
        users.saveAndFlush(user);
        asset = new StockAsset();
        asset.setTickerSymbol(SYMBOL);
        asset.setCompanyName("Split Inc.");
        asset.setExchange("NASDAQ");
        asset.setCurrency("USD");
        asset.setInstrumentType(InstrumentType.EQUITY);
        assets.saveAndFlush(asset);
        monday = LocalDate.now(ZoneOffset.UTC).minusWeeks(5).with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
    }

    @Test
    void aDemoTradeKeepsItsStopAndTargetInPlace() {
        long trade = trade("DAILY", "400", "360", "480");
        daysAfterTheSplit(101);

        split();

        assertThat(price(trade, "entry_price")).isEqualByComparingTo("100");
        assertThat(price(trade, "quantity")).isEqualByComparingTo("40");
        assertThat(price(trade, "stop_price")).isEqualByComparingTo("90");
        assertThat(price(trade, "target_price")).isEqualByComparingTo("120");
        assertThat(trades.closeAtPlanLevel(trade)).isFalse();
        assertThat(status(trade)).isEqualTo("TRACKING");
    }

    @Test
    void aDemoTradeWithoutAPlanIsRescaledToo() {
        long trade = trade("DAILY", "400", null, null);

        split();

        assertThat(price(trade, "entry_price")).isEqualByComparingTo("100");
        assertThat(price(trade, "stop_price")).isNull();
        assertThat(price(trade, "target_price")).isNull();
    }

    @Test
    void aLevelReachedAfterTheSplitStillClosesTheTrade() {
        long trade = trade("DAILY", "400", "360", "480");
        daysAfterTheSplit(88);

        split();

        assertThat(trades.closeAtPlanLevel(trade)).isTrue();
        entityManager.flush();
        assertThat(status(trade)).isEqualTo("CLOSED");
        assertThat(price(trade, "exit_price")).isLessThanOrEqualTo(new BigDecimal("90"));
    }

    @Test
    void aWeeklyTradeWaitsUntilItsCandlesAreOnTheNewPricesToo() {
        long trade = trade("WEEKLY", "400", "360", "480");
        daysAfterTheSplit(101);
        // The daily candles are adjusted; the week after the split still shows the old prices.
        LocalDate week = monday.plusWeeks(1);
        candles.upsert(List.of(new Candle(SYMBOL, "1wk", epoch(week), 404, 408, 400, 404.0, 100L)));

        split();
        assertThat(trades.closeAtPlanLevel(trade)).isFalse();

        candles.upsert(List.of(new Candle(SYMBOL, "1wk", epoch(week), 101, 125, 100, 101.0, 100L)));
        entityManager.clear();
        assertThat(trades.closeAtPlanLevel(trade)).isTrue();
    }

    @Test
    void theScheduledCheckReachesEveryOpenPlan() {
        // More open plans than one page, none of them reached; the newest one's stop is.
        long first = trade("DAILY", "100", "10", "900");
        jdbc.update("""
                insert into virtual_trades(user_id, stock_asset_id, side, status, analysis_interval, entry_price, entry_at,
                    entry_quote_timestamp, entry_candle_timestamp, entry_quote_source, currency, quantity, entry_snapshot,
                    client_request_id, created_at, updated_at, stop_price, target_price)
                select user_id, stock_asset_id, side, status, analysis_interval, entry_price, entry_at, entry_quote_timestamp,
                    entry_candle_timestamp, entry_quote_source, currency, quantity, entry_snapshot, 'page-' || copy, created_at, updated_at,
                    stop_price, target_price from virtual_trades, generate_series(1, 520) copy where id = ?
                """, first);
        long last = trade("DAILY", "100", "95", "120");
        daysAfterTheSplit(94);

        new VirtualTradePlanExits(jdbc, trades, true).closeReachedPlans();

        entityManager.flush();
        assertThat(status(last)).isEqualTo("CLOSED");
        assertThat(status(first)).isEqualTo("TRACKING");
    }

    @Test
    void theWeekendBeforeTheSplitStillCountsAsBeforeIt() {
        long saturday = trade("DAILY", "400", "360", "480");
        long afterwards = trade("DAILY", "100", "90", "120");
        jdbc.update("update virtual_trades set entry_at = ? where id = ?", at(monday.plusDays(5)), saturday);
        jdbc.update("update virtual_trades set entry_at = ? where id = ?", at(monday.plusDays(7)), afterwards);

        split();

        assertThat(price(saturday, "stop_price")).isEqualByComparingTo("90");
        assertThat(price(afterwards, "stop_price")).isEqualByComparingTo("90");
        assertThat(price(afterwards, "entry_price")).isEqualByComparingTo("100");
    }

    @Test
    void drawingsMoveWithThePriceTheyWereDrawnAt() {
        String line = """
                {"id":"%s","type":"trendLine","version":2,"points":[{"time":1700000000,"price":400},{"time":1700600000,"price":421.5}],
                 "style":{"width":2}%s}""";
        drawing("line", line.formatted("line", ""), monday.plusDays(2));
        drawing("rsi", line.formatted("rsi", ",\"pane\":\"ind-1\""), monday.plusDays(2));
        drawing("later", line.formatted("later", ""), monday.plusDays(8));

        split();

        JsonNode moved = json.readTree(payload("line"));
        assertThat(moved.path("points").path(0).path("price").asDouble()).isEqualTo(100);
        assertThat(moved.path("points").path(1).path("price").asDouble()).isEqualTo(105.375);
        assertThat(moved.path("points").path(0).path("time").asLong()).isEqualTo(1_700_000_000L);
        assertThat(moved.path("style").path("width").asInt()).isEqualTo(2);
        assertThat(version("line")).as("an open chart must not save the old prices over it").isEqualTo(2);
        assertThat(payload("rsi")).as("a line in an indicator's own pane").contains("421.5");
        assertThat(payload("later")).as("drawn on the new prices").contains("421.5");
        assertThat(version("later")).isEqualTo(1);
    }

    @Test
    void anAlertOnADrawnLineNeitherFiresFalselyNorGoesSilent() {
        history();
        long below = alert("DRAWING", "level", "BELOW", "{\"geometry\":\"HORIZONTAL\",\"price\":380}");
        long box = alert("DRAWING", "box", "EXITS", "{\"geometry\":\"BOX\",\"from\":1,\"to\":2,\"top\":440,\"bottom\":380,\"extendRight\":true}");
        long channel = alert("DRAWING", "channel", "EXITS", """
                {"geometry":"CHANNEL","upper":{"a":{"time":1,"price":440},"b":{"time":9,"price":444}},
                 "lower":{"a":{"time":1,"price":380},"b":{"time":9,"price":384}}}""");
        jdbc.update("insert into chart_alert_events (alert_id, candle_timestamp, close_price, value, level) values (?, ?, 376, 376, 380)",
                below, epoch(monday));
        daysAfterTheSplit(101);

        split();

        assertThat(definition(below).path("price").asDouble()).isEqualTo(95);
        assertThat(definition(box).path("top").asDouble()).isEqualTo(110);
        assertThat(definition(box).path("bottom").asDouble()).isEqualTo(95);
        assertThat(definition(box).path("to").asLong()).as("a date, not a price").isEqualTo(2);
        assertThat(definition(channel).path("upper").path("b").path("price").asDouble()).isEqualTo(111);
        assertThat(definition(channel).path("lower").path("a").path("price").asDouble()).isEqualTo(95);
        assertThat(jdbc.queryForMap("select close_price, value, level from chart_alert_events where alert_id = ?", below).values())
                .containsExactly(94.0, 94.0, 95.0);
        assertThat(chartAlerts.evaluate(SYMBOL, TimeInterval.DAILY).triggered()).isZero();

        daysAfterTheSplit(94);
        jdbc.update("update chart_alerts set last_checked_timestamp = ?", epoch(monday.plusDays(17)));
        entityManager.clear();
        assertThat(chartAlerts.evaluate(SYMBOL, TimeInterval.DAILY).triggered()).as("still heard once it really is below").isPositive();
    }

    @Test
    void indicatorLevelsMoveOnlyWhenTheIndicatorDoes() {
        history();
        String watch = """
                {"indicators":[{"id":"i1","type":"%s","parameters":%s}],"target":"i1","output":"%s","compare":"%s",%s}""";
        long average = alert("INDICATOR", "i1", "BELOW", watch.formatted("SMA", "{\"period\":5}", "value", "VALUE", "\"value\":380"));
        long strength = alert("INDICATOR", "i2", "BELOW", watch.formatted("RSI", "{}", "value", "VALUE", "\"value\":30"));
        long volume = alert("INDICATOR", "i3", "ABOVE", watch.formatted("VOLUME_MA", "{\"period\":5}", "value", "VALUE", "\"value\":1000"));
        long channel = alert("INDICATOR", "i4", "EXITS", watch.formatted("SMA", "{\"period\":5}", "value", "CHANNEL", "\"lower\":380,\"upper\":440"));
        long later = alert("INDICATOR", "i5", "BELOW", watch.formatted("SMA", "{\"period\":5}", "value", "VALUE", "\"value\":95"));
        jdbc.update("update chart_alerts set created_at = ? where id = ?", at(monday.plusDays(8)), later);

        split();

        assertThat(definition(average).path("value").asDouble()).isEqualTo(95);
        assertThat(definition(strength).path("value").asDouble()).isEqualTo(30);
        assertThat(definition(volume).path("value").asDouble()).isEqualTo(4000);
        assertThat(definition(channel).path("lower").asDouble()).isEqualTo(95);
        assertThat(definition(channel).path("upper").asDouble()).isEqualTo(110);
        assertThat(definition(later).path("value").asDouble()).as("set on the new prices").isEqualTo(95);
    }

    @Test
    void aWeeklyAlertMovesWithTheWeeklyCandles() {
        long daily = alert("DRAWING", "level", "BELOW", "{\"geometry\":\"HORIZONTAL\",\"price\":380}");
        long weekly = alert("DRAWING", "level", "BELOW", "{\"geometry\":\"HORIZONTAL\",\"price\":380}");
        jdbc.update("update chart_alerts set interval = 'WEEKLY' where id = ?", weekly);

        split();
        assertThat(definition(daily).path("price").asDouble()).isEqualTo(95);
        assertThat(definition(weekly).path("price").asDouble()).isEqualTo(380);

        corporateActions.apply(SYMBOL, "1wk", new CorporateActionService.SplitAdjustment(epoch(monday), 4.0, 4, 1));
        assertThat(definition(weekly).path("price").asDouble()).isEqualTo(95);
        assertThat(definition(daily).path("price").asDouble()).isEqualTo(95);
    }

    /** Sixty weekdays up to the split at about 400, never flat, so every indicator has something to say. */
    private void history() {
        LocalDate day = monday.plusDays(4);
        for (int bar = 0; bar < 60; day = day.minusDays(1)) {
            if (day.getDayOfWeek().getValue() > 5) continue;
            double close = 400 + 12 * Math.sin(bar / 3.0);
            candles.upsert(List.of(new Candle(SYMBOL, "1d", epoch(day), close - 1, close + 3, close - 4, close, 1_000L + 40 * (bar % 7))));
            bar++;
        }
    }

    private long alert(String kind, String source, String condition, String definition) {
        return jdbc.queryForObject("""
                insert into chart_alerts (user_id, symbol, interval, source_kind, source_id, label, condition, definition, frequency,
                    last_checked_timestamp, created_at, updated_at)
                values (?, ?, 'DAILY', ?, ?, 'Test', ?, ?, 'EVERY_BAR', ?, ?, ?) returning id
                """, Long.class, user.getId(), SYMBOL, kind, source, condition, definition, epoch(monday.plusDays(4)),
                at(monday.plusDays(2)), at(monday.plusDays(2)));
    }

    private JsonNode definition(long alert) {
        return json.readTree(jdbc.queryForObject("select definition from chart_alerts where id = ?", String.class, alert));
    }

    private void drawing(String id, String payload, LocalDate updated) {
        jdbc.update("insert into user_chart_drawings (user_id, symbol, drawing_id, payload, updated_at) values (?, ?, ?, ?, ?)",
                user.getId(), SYMBOL, id, payload, at(updated));
    }

    private String payload(String drawing) {
        return jdbc.queryForObject("select payload from user_chart_drawings where user_id = ? and drawing_id = ?", String.class, user.getId(), drawing);
    }

    private int version(String drawing) {
        return jdbc.queryForObject("select version from user_chart_drawings where user_id = ? and drawing_id = ?", Integer.class, user.getId(), drawing);
    }

    private static Timestamp at(LocalDate day) {
        return Timestamp.valueOf(LocalDateTime.of(day, LocalTime.of(15, 0)));
    }

    private void split() {
        entityManager.flush();
        assertThat(corporateActions.apply(SYMBOL, "1d",
                new CorporateActionService.SplitAdjustment(epoch(monday.plusDays(4)), 4.0, 4, 1))).isTrue();
        entityManager.clear();
    }

    /** Two weeks of daily candles on the new prices, closing at {@code close}. */
    private void daysAfterTheSplit(double close) {
        for (int day = 7; day < 21; day++) {
            LocalDate date = monday.plusDays(day);
            if (date.getDayOfWeek().getValue() > 5) continue;
            candles.upsert(List.of(new Candle(SYMBOL, "1d", epoch(date), close, close + 1, close - 1, close, 100L)));
        }
    }

    /** A demo buy of 10 opened on the Wednesday before the split. */
    private long trade(String interval, String entry, String stop, String target) {
        LocalDate day = monday.plusDays(2);
        return jdbc.queryForObject("""
                insert into virtual_trades(user_id, stock_asset_id, side, status, analysis_interval, entry_price, entry_at,
                    entry_quote_timestamp, entry_candle_timestamp, entry_quote_source, currency, quantity, entry_snapshot,
                    client_request_id, created_at, updated_at, stop_price, target_price)
                values (?, ?, 'BUY', 'TRACKING', ?, ?, ?, ?, ?, 'Live', 'USD', 10, '{}', ?, now(), now(), ?, ?) returning id
                """, Long.class, user.getId(), asset.getId(), interval, new BigDecimal(entry),
                Timestamp.from(day.atTime(15, 0).toInstant(ZoneOffset.UTC)), epoch(day), epoch(day.minusDays(1)),
                UUID.randomUUID().toString(), stop == null ? null : new BigDecimal(stop), target == null ? null : new BigDecimal(target));
    }

    private BigDecimal price(long trade, String column) {
        return jdbc.queryForObject("select " + column + " from virtual_trades where id = ?", BigDecimal.class, trade);
    }

    private String status(long trade) {
        return jdbc.queryForObject("select status from virtual_trades where id = ?", String.class, trade);
    }

    private static long epoch(LocalDate date) {
        return date.atStartOfDay(ZoneOffset.UTC).toEpochSecond();
    }
}
