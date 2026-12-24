package org.example.stockwatch247.service.screener;

import org.example.stockwatch247.model.StockAsset;
import org.example.stockwatch247.model.User;
import org.example.stockwatch247.repository.StockAssetRepository;
import org.example.stockwatch247.repository.UserRepository;
import org.example.stockwatch247.service.CorporateActionService;
import org.example.stockwatch247.service.TwelveDataService;
import org.example.stockwatch247.service.YahooFinanceService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.UUID;
import java.util.stream.StreamSupport;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * Index screens (docs/market-screener-plan.md §1.7, §1.8, §6.4, PR C2) over the days PR C1 prepares: an index reads its
 * newest READY day, also while a newer one is prepared; its results are shared between accounts and reused until the
 * next day; pattern screens wait while members move past the ready day; an index this server doesn't prepare, or one
 * not prepared yet, is refused; saved screens keep an index; a split ends reuse. No provider is called.
 */
@SpringBootTest(properties = {"alerts.schedule.enabled=false", "alerts.email.enabled=false", "custom-alerts.background-enabled=false",
        "insider-activity.schedule-enabled=false", "screener.enabled=true", "screener.background=false",
        "screener.refresh.enabled=true", "screener.refresh.universes=dow", "screener.refresh.cron=-", "screener.refresh.retry-cron=-",
        "screener.refresh.initial-delay-ms=3600000"})
@AutoConfigureMockMvc
@Transactional
class IndexScreenIntegrationTest {
    /** A Friday: the prepared day. */
    private static final LocalDate DAY = LocalDate.of(2026, 11, 13);
    private static final String EVERY_STOCK = ScreenRulesTest.RSI_BELOW_30.replace("BELOW", "ABOVE").replace("30}", "0}");
    private static final String NO_RECENT_CANDLESTICK = """
            {"id":"c1","kind":"PATTERN","negate":true,"family":"CANDLESTICK","direction":"ANY","patterns":[],
             "window":{"mode":"ANY","candles":3}}""";

    @Autowired private MockMvc mvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private UserRepository users;
    @Autowired private StockAssetRepository assets;
    @Autowired private ScreenRunExecutor executor;
    @Autowired private ScreenUniverses universes;
    @Autowired private ScreenPresetWarmup warmup;
    @Autowired private ScreenPresets presets;
    @Autowired private CorporateActionService corporateActions;
    @Autowired private ObjectMapper json;
    @jakarta.persistence.PersistenceContext private jakarta.persistence.EntityManager entityManager;

    @MockitoBean private TwelveDataService twelveData;
    @MockitoBean private YahooFinanceService yahoo;

    // ------------------------------------------------------------------ fixtures

    private User account() {
        User user = new User();
        user.setEmail("index-" + UUID.randomUUID().toString().substring(0, 8) + "@example.com");
        user.setFirstName("Index");
        user.setLastName("Tester");
        user.setPasswordHash("test-only-password-hash");
        user.setVerified(true);
        return users.saveAndFlush(user);
    }

    private RequestPostProcessor as(User account) {
        return request -> {
            request.getSession().setAttribute(org.example.stockwatch247.security.AccountSession.SECURITY_VERSION, account.getSecurityVersion());
            return org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors
                    .user(account.getEmail()).postProcessRequest(request);
        };
    }

    /** A Dow member whose 60 weekday candles from Twelve Data end on {@code last}. */
    private StockAsset member(LocalDate last) {
        String symbol = "ZIX" + UUID.randomUUID().toString().replace("-", "").substring(0, 5).toUpperCase();
        jdbc.update("insert into stock_assets (ticker_symbol, company_name, exchange, currency, instrument_type) values (?, ?, 'NYSE', 'USD', 'EQUITY')",
                symbol, symbol + " Inc.");
        List<LocalDate> days = new ArrayList<>();
        for (LocalDate day = last; days.size() < 60; day = day.minusDays(1)) {
            if (day.getDayOfWeek() != DayOfWeek.SATURDAY && day.getDayOfWeek() != DayOfWeek.SUNDAY) days.addFirst(day);
        }
        Random random = new Random(symbol.hashCode());
        double close = 100;
        List<Object[]> rows = new ArrayList<>();
        for (LocalDate day : days) {
            double open = close;
            close = Math.max(5, open * (1 + random.nextGaussian() * 0.02));
            rows.add(new Object[]{symbol, day.atStartOfDay(ZoneOffset.UTC).toEpochSecond(), open, Math.max(open, close) * 1.004,
                    Math.min(open, close) * 0.996, close, 1_000_000L});
        }
        jdbc.batchUpdate("""
                insert into candles (symbol, time_interval, timestamp, open_price, high_price, low_price, close_price, volume, source, updated_at)
                values (?, '1d', ?, ?, ?, ?, ?, ?, 'TWELVE_DATA', current_timestamp)
                """, rows);
        StockAsset asset = assets.findByTickerSymbolIgnoreCase(symbol).orElseThrow();
        jdbc.update("insert into screen_universe_members (universe_id, stock_asset_id) values ('dow', ?)", asset.getId());
        return asset;
    }

    private void prepared(LocalDate day, String status, int members) {
        jdbc.update("insert into screen_prepared_days (universe_id, trading_day, status, members, fresh) values ('dow', ?, ?, ?, ?)",
                day, status, members, "PREPARING".equals(status) ? 0 : members);
    }

    /** The night's factory outlook of a member (PR C2b). */
    private void outlook(StockAsset asset, LocalDate day, String classification, double score) {
        jdbc.update("""
                insert into screen_member_facts (stock_asset_id, interval, candle_timestamp, status, outlook_classification, outlook_score)
                values (?, 'DAILY', ?, 'FRESH', ?, ?)
                on conflict (stock_asset_id, interval, candle_timestamp) do update
                    set outlook_classification = excluded.outlook_classification, outlook_score = excluded.outlook_score
                """, asset.getId(), day.atStartOfDay(ZoneOffset.UTC).toEpochSecond(), classification, score);
    }

    private static String request(String index, String rule) {
        return """
                {"universe":{"kind":"INDEX","id":"%s"},"interval":"DAILY","sort":"change,desc","definition":%s}
                """.formatted(index, rule);
    }

    private static String rule(String... conditions) {
        return ScreenRulesTest.rule(conditions).toString();
    }

    private record Response(int status, JsonNode body) {
        UUID id() {
            return UUID.fromString(body.path("id").asString());
        }
    }

    private Response call(MvcResult result) throws Exception {
        String text = result.getResponse().getContentAsString();
        return new Response(result.getResponse().getStatus(), text.isEmpty() ? json.nullNode() : json.readTree(text));
    }

    private Response send(User user, MockHttpServletRequestBuilder request, String body) throws Exception {
        entityManager.flush();
        if (body != null) request = request.contentType(MediaType.APPLICATION_JSON).content(body);
        return call(mvc.perform(request.with(as(user)).with(csrf())).andReturn());
    }

    private Response read(User user, String path) throws Exception {
        entityManager.flush();
        return call(mvc.perform(get(path).with(as(user))).andReturn());
    }

    private Response finish(User user, Response started) throws Exception {
        entityManager.flush();
        entityManager.clear();
        executor.process(started.id());
        return read(user, "/api/screens/runs/" + started.id());
    }

    private static JsonNode index(JsonNode catalog, String id) {
        return StreamSupport.stream(catalog.path("indexes").spliterator(), false)
                .filter(entry -> id.equals(entry.path("id").asString())).findFirst().orElseThrow();
    }

    // ------------------------------------------------------------------ tests

    @Test
    void presetScreensOfAReadyIndexDayAreComputedBeforeAnyoneAsks() throws Exception {
        User user = account();
        member(DAY);
        member(DAY);
        prepared(DAY.minusDays(1), "PREPARING", 2);
        assertThat(warmup.warmReadyDays()).as("an index prepared for the first time has nothing to warm").isZero();
        jdbc.update("update screen_prepared_days set status = 'READY' where universe_id = 'dow'");
        prepared(DAY, "PREPARING", 2);
        assertThat(warmup.warmReadyDays()).as("while tonight's day is prepared, the ready day is about to be replaced").isZero();
        jdbc.update("update screen_prepared_days set status = 'READY' where universe_id = 'dow' and trading_day = ?", DAY);

        // The outlook preset waits for prepared outlooks; every other preset is computed once for the day.
        int expected = (int) presets.all().stream().filter(preset -> !"strong-buy-outlook".equals(preset.id())).count();
        assertThat(warmup.warmReadyDays()).isEqualTo(expected);
        assertThat(warmup.warmReadyDays()).as("a day is warmed once").isZero();
        assertThat(jdbc.queryForObject("select count(*) from screen_result_sets where universe_key = ? and data_day = ? and status = 'READY'",
                Integer.class, ScreenUniverses.indexKey("dow"), DAY)).isEqualTo(expected);
        assertThat(jdbc.queryForObject("select count(*) from screen_runs where universe_key = ? and data_day = ?", Integer.class,
                ScreenUniverses.indexKey("dow"), DAY)).as("no run is made for a warm-up").isZero();

        ScreenPresets.Preset divergence = presets.find("bearish-rsi-divergence").orElseThrow();
        Response started = send(user, post("/api/screens/runs"), """
                {"universe":{"kind":"INDEX","id":"dow"},"interval":"DAILY","sort":"change,desc","presetId":"%s","definition":%s}
                """.formatted(divergence.id(), divergence.definition()));
        assertThat(started.status()).isEqualTo(200);
        assertThat(started.body().path("status").asString()).as("a preset screen of the index reads the warmed set").isEqualTo("DONE");
        assertThat(started.body().path("computed").asBoolean()).as("so it isn't a new screen for the day's quota").isFalse();
        assertThat(started.body().path("dataDay").asString()).isEqualTo(DAY.toString());
        verifyNoInteractions(twelveData, yahoo);
    }

    @Test
    void anIndexScreenReadsItsReadyDayAndItsResultsAreSharedBetweenAccounts() throws Exception {
        User first = account();
        User second = account();
        String dow = universes.indexName("dow");

        Response off = send(first, post("/api/screens/runs"), request("sp500", rule(EVERY_STOCK)));
        assertThat(off.status()).isEqualTo(400);
        assertThat(off.body().path("error").asString()).isEqualTo("Index screens need the nightly index data, which is off here.");
        Response unknown = send(first, post("/api/screens/runs"), request("ftse", rule(EVERY_STOCK)));
        assertThat(unknown.status()).isEqualTo(400);
        assertThat(unknown.body().path("error").asString()).isEqualTo("Choose a watchlist or an index to screen.");
        assertThat(index(read(first, "/api/screens/catalog").body(), "dow").path("state").asString()).isEqualTo("PREPARING");
        Response notYet = send(first, post("/api/screens/runs"), request("dow", rule(EVERY_STOCK)));
        assertThat(notYet.status()).isEqualTo(400);
        assertThat(notYet.body().path("error").asString()).isEqualTo("This index is being prepared for the first time. Try again later.");

        List<StockAsset> members = List.of(member(DAY), member(DAY), member(DAY));
        // One member's row before DAY came from Yahoo Finance: fallback data, so it is checked and marked (plan §2.5).
        String fallback = members.get(1).getTickerSymbol();
        jdbc.update("""
                update candles set source = 'YAHOO_FINANCE' where symbol = ? and time_interval = '1d'
                  and timestamp = (select max(timestamp) from candles where symbol = ? and time_interval = '1d' and timestamp < ?)
                """, fallback, fallback, DAY.atStartOfDay(ZoneOffset.UTC).toEpochSecond());
        prepared(DAY, "READY", 3);
        JsonNode catalog = read(first, "/api/screens/catalog").body();
        JsonNode ready = index(catalog, "dow");
        assertThat(ready.path("state").asString()).isEqualTo("READY");
        assertThat(ready.path("readyDay").asString()).isEqualTo(DAY.toString());
        assertThat(ready.path("members").asInt()).isEqualTo(3);
        assertThat(ready.path("current").asInt()).isEqualTo(3);
        assertThat(index(catalog, "sp500").path("state").asString()).isEqualTo("NOT_PREPARED");

        Response started = send(first, post("/api/screens/runs"), request("dow", rule(EVERY_STOCK)));
        assertThat(started.status()).isEqualTo(202);
        assertThat(started.body().path("computed").asBoolean()).isTrue();
        Response done = finish(first, started);
        assertThat(done.body().path("status").asString()).isEqualTo("DONE");
        assertThat(done.body().path("dataDay").asString()).isEqualTo(DAY.toString());
        assertThat(done.body().path("universe").path("kind").asString()).isEqualTo("INDEX");
        assertThat(done.body().path("universe").path("id").asString()).isEqualTo("dow");
        assertThat(done.body().path("universe").path("name").asString()).isEqualTo(dow);
        assertThat(done.body().path("checked").asInt()).isEqualTo(3);
        assertThat(done.body().path("matched").asInt()).isEqualTo(3);
        JsonNode match = done.body().path("rows").get(0);
        assertThat(match.path("sparkline").path("path").asString()).as("PR G: the last 30 closes").startsWith("M0.0 ").contains(" L100.0 ");
        assertThat(match.path("signalAge").asInt()).as("a latest-value rule holds on the latest close").isZero();
        JsonNode rows = done.body().path("rows");
        for (int index = 0; index < rows.size(); index++) {
            JsonNode row = rows.get(index);
            assertThat(row.path("fallback").asBoolean()).as(row.path("symbol").asString())
                    .isEqualTo(fallback.equals(row.path("symbol").asString()));
        }
        assertThat(jdbc.queryForObject("""
                select reusable_until > current_timestamp + interval '47 hours' from screen_result_sets s join screen_runs r on r.cache_key = s.cache_key
                where r.id = ?""", Boolean.class, started.id())).as("an index set is reused until the next day").isTrue();

        Response shared = send(second, post("/api/screens/runs"), request("dow", rule(EVERY_STOCK)));
        assertThat(shared.status()).isEqualTo(200);
        assertThat(shared.body().path("status").asString()).isEqualTo("DONE");
        assertThat(shared.body().path("computed").asBoolean()).as("another account reuses the day's results").isFalse();
        assertThat(shared.body().path("matched").asInt()).isEqualTo(3);

        JsonNode recent = read(second, "/api/screens/runs").body().path("runs").get(0);
        assertThat(recent.path("universe").path("kind").asString()).isEqualTo("INDEX");
        assertThat(recent.path("universe").path("name").asString()).isEqualTo(dow);

        // A split rescales a member's history: the day's stored results were computed on the old prices.
        corporateActions.apply(members.getFirst().getTickerSymbol(), "1d",
                new CorporateActionService.SplitAdjustment(DAY.minusDays(10).atStartOfDay(ZoneOffset.UTC).toEpochSecond(), 2, 2, 1));
        Response afterSplit = send(second, post("/api/screens/runs"), request("dow", rule(EVERY_STOCK)));
        assertThat(afterSplit.status()).isEqualTo(202);
        assertThat(afterSplit.body().path("computed").asBoolean()).as("a split ends reuse of the index's results").isTrue();
        verifyNoInteractions(twelveData, yahoo);
    }

    @Test
    void aMemberStoredAsAnotherMarketsListingIsNotCheckedOnItsCandles() throws Exception {
        User user = account();
        StockAsset checked = member(DAY);
        StockAsset foreign = member(DAY);
        // The ticker's row is the Vienna listing, so its candles on the prepared day are in euros (MNST and RTX on 2026-12-24).
        jdbc.update("update stock_assets set exchange = 'VSE', mic_code = 'XWBO', country = 'Austria', currency = 'EUR' where id = ?",
                foreign.getId());
        outlook(foreign, DAY, "STRONG BUY outlook", 9);
        prepared(DAY, "READY", 2);

        Response done = finish(user, send(user, post("/api/screens/runs"), request("dow", rule(EVERY_STOCK))));

        assertThat(done.body().path("status").asString()).isEqualTo("DONE");
        assertThat(done.body().path("notChecked").path("total").asInt()).isEqualTo(1);
        assertThat(done.body().path("checked").asInt()).isEqualTo(1);
        assertThat(done.body().path("rows")).singleElement()
                .satisfies(row -> assertThat(row.path("symbol").asString()).isEqualTo(checked.getTickerSymbol()));
        assertThat(done.body().path("notChecked").path("byReason").path("NOT_US").asInt()).isEqualTo(1);
        verifyNoInteractions(twelveData, yahoo);
    }

    @Test
    void whileANewerDayIsPreparedValueScreensReadTheReadyDayAndPatternScreensWait() throws Exception {
        User user = account();
        LocalDate next = DAY.plusDays(3);
        for (int i = 0; i < 2; i++) member(DAY);
        member(next);
        prepared(DAY, "READY", 3);
        prepared(next, "PREPARING", 3);

        JsonNode updating = index(read(user, "/api/screens/catalog").body(), "dow");
        assertThat(updating.path("state").asString()).isEqualTo("UPDATING");
        assertThat(updating.path("readyDay").asString()).isEqualTo(DAY.toString());
        assertThat(updating.path("preparingDay").asString()).isEqualTo(next.toString());

        Response pattern = send(user, post("/api/screens/runs"), request("dow", rule(NO_RECENT_CANDLESTICK)));
        assertThat(pattern.status()).isEqualTo(400);
        assertThat(pattern.body().path("error").asString())
                .isEqualTo("Pattern and outlook screens on this index open again when the new data is ready.");

        Response value = finish(user, send(user, post("/api/screens/runs"), request("dow", rule(EVERY_STOCK))));
        assertThat(value.body().path("dataDay").asString()).isEqualTo(DAY.toString());
        assertThat(value.body().path("checked").asInt()).as("a member with newer data is checked on the ready day").isEqualTo(3);
        assertThat(value.body().path("newerData").asInt()).isEqualTo(1);
    }

    @Test
    void outlookScreensReadTheNightsOutlooksOnceTheyArePrepared() throws Exception {
        User user = account();
        StockAsset strong = member(DAY);
        StockAsset moderate = member(DAY);
        StockAsset none = member(DAY);
        prepared(DAY, "READY", 3);
        String strongBuy = rule("""
                {"id":"c1","kind":"OUTLOOK","negate":false,"direction":"BUY","strength":"STRONG"}""");

        JsonNode before = read(user, "/api/screens/catalog").body();
        assertThat(before.path("kinds").toString()).doesNotContain("OUTLOOK");
        assertThat(before.path("presets").toString()).doesNotContain("strong-buy-outlook");
        assertThat(send(user, post("/api/screens/runs"), request("dow", strongBuy)).status()).isEqualTo(400);

        outlook(strong, DAY, "Strong buy outlook", 0.8);
        outlook(moderate, DAY, "Moderate buy outlook", 0.4);
        assertThat(universes.outlookDay()).contains(DAY);
        JsonNode after = read(user, "/api/screens/catalog").body();
        assertThat(after.path("kinds").toString()).contains("OUTLOOK");
        assertThat(after.path("presets").toString()).contains("strong-buy-outlook");

        Response run = finish(user, send(user, post("/api/screens/runs"), request("dow", strongBuy)));
        assertThat(run.body().path("matched").asInt()).isEqualTo(1);
        assertThat(run.body().path("outlooks").asInt()).isEqualTo(1);
        JsonNode row = run.body().path("rows").get(0);
        assertThat(row.path("symbol").asString()).isEqualTo(strong.getTickerSymbol());
        assertThat(row.path("outlook").path("classification").asString()).isEqualTo("Strong buy outlook");
        assertThat(run.body().path("notChecked").path("byReason").path("NOT_PREPARED").asInt())
                .as("a member without an outlook is not prepared for this rule").isEqualTo(1);

        // Every stock, sorted by outlook: stocks without one come last.
        Response all = finish(user, send(user, post("/api/screens/runs"), request("dow", rule(EVERY_STOCK)).replace("change,desc", "outlook,desc")));
        assertThat(all.body().path("outlooks").asInt()).isEqualTo(2);
        List<String> order = new ArrayList<>();
        all.body().path("rows").forEach(listed -> order.add(listed.path("symbol").asString()));
        assertThat(order).containsExactly(strong.getTickerSymbol(), moderate.getTickerSymbol(), none.getTickerSymbol());

        // While the next night is prepared, outlook rules wait as pattern rules do.
        prepared(DAY.plusDays(3), "PREPARING", 3);
        Response waits = send(user, post("/api/screens/runs"), request("dow", strongBuy.replace("STRONG", "MODERATE")));
        assertThat(waits.status()).isEqualTo(400);
        assertThat(waits.body().path("error").asString())
                .isEqualTo("Pattern and outlook screens on this index open again when the new data is ready.");
    }

    @Test
    void aSavedIndexScreenKeepsItsIndexAndRunsIt() throws Exception {
        User user = account();
        member(DAY);
        prepared(DAY, "READY", 1);

        Response saved = send(user, post("/api/screens/saved"), """
                {"name":"Dow strength","universe":{"kind":"INDEX","id":"dow"},"definition":%s}""".formatted(rule(EVERY_STOCK)));
        assertThat(saved.status()).isEqualTo(201);
        assertThat(saved.body().path("universeKind").asString()).isEqualTo("INDEX");
        assertThat(saved.body().path("indexId").asString()).isEqualTo("dow");
        assertThat(saved.body().path("indexName").asString()).isEqualTo(universes.indexName("dow"));
        assertThat(saved.body().path("watchlistId").isNull()).isTrue();
        Response refused = send(user, post("/api/screens/saved"), """
                {"name":"Big caps","universe":{"kind":"INDEX","id":"sp500"},"definition":%s}""".formatted(rule(EVERY_STOCK)));
        assertThat(refused.status()).isEqualTo(400);

        long id = saved.body().path("id").asLong();
        String body = request("dow", rule(EVERY_STOCK)).strip();
        Response run = send(user, post("/api/screens/runs"), body.substring(0, body.length() - 1) + ",\"savedScreenId\":" + id + "}");
        assertThat(run.status()).isEqualTo(202);
        assertThat(jdbc.queryForObject("select last_run_at is not null from saved_screens where id = ?", Boolean.class, id)).isTrue();
    }
}
