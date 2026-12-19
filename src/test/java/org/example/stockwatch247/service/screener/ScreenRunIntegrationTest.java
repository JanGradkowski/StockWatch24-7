package org.example.stockwatch247.service.screener;

import org.example.stockwatch247.model.StockAsset;
import org.example.stockwatch247.model.User;
import org.example.stockwatch247.repository.StockAssetRepository;
import org.example.stockwatch247.repository.UserRepository;
import org.example.stockwatch247.service.TwelveDataService;
import org.example.stockwatch247.service.YahooFinanceService;
import org.example.stockwatch247.service.customalert.SharedAnalysisStore;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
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
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * Screen runs over the API (docs/market-screener-plan.md §5, §9.4, §11): a watchlist screen lists its matches and
 * says why others were not checked; equal requests reuse a result set; a re-sort never recomputes (T2); a pattern rule
 * reads the list's newest day and prepares missing patterns without credits (T1, N2); quotas, the one active run and
 * the queue cap; cancelling releases a set; other accounts' runs and lists answer 404; no provider is called.
 * Runs are worked by calling the executor in the test's thread, so everything stays in the test's transaction.
 */
@SpringBootTest(properties = {"alerts.schedule.enabled=false", "alerts.email.enabled=false", "custom-alerts.background-enabled=false",
        "insider-activity.schedule-enabled=false", "screener.enabled=true", "screener.background=false", "screener.max-queued-runs=3"})
@AutoConfigureMockMvc
@Transactional
class ScreenRunIntegrationTest {
    /** A Friday; synthetic histories end here unless a test says otherwise. */
    private static final LocalDate DAY = LocalDate.of(2026, 11, 13);
    /** RSI above 0: every stock that can be checked matches. */
    private static final String EVERY_STOCK = ScreenRulesTest.RSI_BELOW_30.replace("BELOW", "ABOVE").replace("30}", "0}");
    private static final String NO_RECENT_CANDLESTICK = """
            {"id":"c1","kind":"PATTERN","negate":true,"family":"CANDLESTICK","direction":"ANY","patterns":[],
             "window":{"mode":"ANY","candles":3}}""";

    @Autowired private MockMvc mvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private UserRepository users;
    @Autowired private StockAssetRepository assets;
    @Autowired private ScreenRunExecutor executor;
    @Autowired private SharedAnalysisStore store;
    @Autowired private ObjectMapper json;
    @Autowired private org.example.stockwatch247.service.AccountDataExportService export;
    @jakarta.persistence.PersistenceContext private jakarta.persistence.EntityManager entityManager;

    @MockitoBean private TwelveDataService twelveData;
    @MockitoBean private YahooFinanceService yahoo;

    // ------------------------------------------------------------------ fixtures

    private User account() {
        User user = new User();
        user.setEmail("screen-" + UUID.randomUUID().toString().substring(0, 8) + "@example.com");
        user.setFirstName("Screen");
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

    /** A US stock whose {@code count} weekday candles end on {@code last}, on a seeded random walk. */
    private StockAsset stock(int count, LocalDate last) {
        return stock(count, last, "NASDAQ", "USD");
    }

    private StockAsset stock(int count, LocalDate last, String exchange, String currency) {
        String symbol = "ZSR" + UUID.randomUUID().toString().replace("-", "").substring(0, 5).toUpperCase();
        jdbc.update("insert into stock_assets (ticker_symbol, company_name, exchange, currency, instrument_type) values (?, ?, ?, ?, 'EQUITY')",
                symbol, symbol + " Inc.", exchange, currency);
        List<LocalDate> days = new ArrayList<>();
        for (LocalDate day = last; days.size() < count; day = day.minusDays(1)) {
            if (day.getDayOfWeek() != DayOfWeek.SATURDAY && day.getDayOfWeek() != DayOfWeek.SUNDAY) days.addFirst(day);
        }
        Random random = new Random(symbol.hashCode());
        double close = 100;
        List<Object[]> rows = new ArrayList<>();
        for (LocalDate day : days) {
            double open = close;
            close = Math.max(5, open * (1 + random.nextGaussian() * 0.02));
            double high = Math.max(open, close) * (1 + Math.abs(random.nextGaussian()) * 0.006);
            double low = Math.min(open, close) * (1 - Math.abs(random.nextGaussian()) * 0.006);
            rows.add(new Object[]{symbol, day.atStartOfDay(ZoneOffset.UTC).toEpochSecond(), open, high, low, close,
                    1_000_000L + random.nextInt(500_000)});
        }
        jdbc.batchUpdate("""
                insert into candles (symbol, time_interval, timestamp, open_price, high_price, low_price, close_price, volume, source, updated_at)
                values (?, '1d', ?, ?, ?, ?, ?, ?, 'TWELVE_DATA', current_timestamp)
                """, rows);
        return assets.findByTickerSymbolIgnoreCase(symbol).orElseThrow();
    }

    private long list(User owner, StockAsset... members) {
        long id = jdbc.queryForObject("insert into watchlists (user_id, name) values (?, ?) returning id", Long.class,
                owner.getId(), "Screen list " + UUID.randomUUID().toString().substring(0, 4));
        for (StockAsset member : members) {
            jdbc.update("insert into watchlist_members (watchlist_id, stock_asset_id) values (?, ?)", id, member.getId());
        }
        return id;
    }

    private static String rule(String... conditions) {
        return ScreenRulesTest.rule(conditions).toString();
    }

    private static String request(long listId, String rule, String sort) {
        return """
                {"universe":{"kind":"WATCHLIST","watchlistId":%d},"interval":"DAILY","sort":"%s","definition":%s}
                """.formatted(listId, sort, rule);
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

    private Response start(User user, String body) throws Exception {
        entityManager.flush();
        return call(mvc.perform(post("/api/screens/runs").with(as(user)).with(csrf()).contentType(MediaType.APPLICATION_JSON).content(body))
                .andReturn());
    }

    private Response read(User user, String path) throws Exception {
        entityManager.flush();
        return call(mvc.perform(get(path).with(as(user))).andReturn());
    }

    private Response sort(User user, UUID id, String sort) throws Exception {
        return call(mvc.perform(post("/api/screens/runs/" + id + "/sort").with(as(user)).with(csrf())
                .contentType(MediaType.APPLICATION_JSON).content("{\"sort\":\"" + sort + "\"}")).andReturn());
    }

    /** Works the run as a screener thread would, then reads it back. */
    private Response finish(User user, Response started) throws Exception {
        entityManager.flush();
        entityManager.clear();
        executor.process(started.id());
        return read(user, "/api/screens/runs/" + started.id());
    }

    private Response makeList(User user, UUID id, String body) throws Exception {
        entityManager.flush();
        return call(mvc.perform(post("/api/screens/runs/" + id + "/watchlist").with(as(user)).with(csrf())
                .contentType(MediaType.APPLICATION_JSON).content(body)).andReturn());
    }

    /** A write with a JSON body (or none), as the page sends it. */
    private Response send(User user, org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder request, String body)
            throws Exception {
        entityManager.flush();
        if (body != null) request = request.contentType(MediaType.APPLICATION_JSON).content(body);
        return call(mvc.perform(request.with(as(user)).with(csrf())).andReturn());
    }

    /** {@link #request} naming the saved screen the run comes from. */
    private static String fromSaved(String request, long savedScreenId) {
        String body = request.strip();
        return body.substring(0, body.length() - 1) + ",\"savedScreenId\":" + savedScreenId + "}";
    }

    private static List<Long> ids(JsonNode rows) {
        return StreamSupport.stream(rows.spliterator(), false).map(row -> row.path("id").asLong()).toList();
    }

    private static List<String> symbols(JsonNode rows) {
        return StreamSupport.stream(rows.spliterator(), false).map(row -> row.path("symbol").asString()).toList();
    }

    private String status(UUID id) {
        return jdbc.queryForObject("select status from screen_runs where id = ?", String.class, id);
    }

    // ------------------------------------------------------------------ tests

    @Test
    void aWatchlistScreenListsItsMatchesAndSaysWhyOthersWereNotChecked() throws Exception {
        User owner = account();
        StockAsset first = stock(300, DAY), second = stock(300, DAY), third = stock(300, DAY);
        StockAsset stale = stock(300, DAY.minusDays(1));
        StockAsset missing = stock(0, DAY);
        StockAsset foreign = stock(300, DAY, "XETRA", "EUR");
        long listId = list(owner, first, second, third, stale, missing, foreign);
        long otherList = list(owner, second);

        Response started = start(owner, request(listId, rule(EVERY_STOCK), "symbol,asc"));
        assertThat(started.status()).isEqualTo(202);
        assertThat(started.body().path("status").asString()).isEqualTo("QUEUED");
        assertThat(started.body().path("computed").asBoolean()).isTrue();
        assertThat(started.body().path("pollAfterMs").asInt()).isEqualTo(1000);

        Response done = finish(owner, started);
        JsonNode view = done.body();
        assertThat(view.path("status").asString()).isEqualTo("DONE");
        // A value rule reads the newest day at least half of the US members with candles have: three of four are on DAY.
        assertThat(view.path("dataDay").asString()).isEqualTo(DAY.toString());
        assertThat(view.path("settings").asString()).isEqualTo("FACTORY");
        assertThat(view.path("universe").path("members").asInt()).isEqualTo(6);
        assertThat(view.path("checked").asInt()).isEqualTo(3);
        assertThat(view.path("matched").asInt()).isEqualTo(3);
        assertThat(view.path("listed").asInt()).isEqualTo(3);
        assertThat(view.path("pages").asInt()).isEqualTo(1);
        assertThat(view.path("notChecked").path("total").asInt()).isEqualTo(3);
        assertThat(view.path("notChecked").path("byReason").path("STALE").asInt()).isEqualTo(1);
        assertThat(view.path("notChecked").path("byReason").path("MISSING").asInt()).isEqualTo(1);
        assertThat(view.path("notChecked").path("byReason").path("NOT_US").asInt()).isEqualTo(1);
        assertThat(symbols(view.path("rows"))).containsExactly(
                List.of(first, second, third).stream().map(StockAsset::getTickerSymbol).sorted().toArray(String[]::new));
        JsonNode row = StreamSupport.stream(view.path("rows").spliterator(), false)
                .filter(candidate -> candidate.path("symbol").asString().equals(second.getTickerSymbol())).findFirst().orElseThrow();
        assertThat(row.path("close").asDouble()).isPositive();
        assertThat(row.path("conditionsMet").asInt()).isEqualTo(1);
        assertThat(row.path("conditions").get(0).path("kind").asString()).isEqualTo("VALUE");
        assertThat(row.path("followed").asBoolean()).isFalse();
        assertThat(StreamSupport.stream(row.path("watchlistIds").spliterator(), false).map(JsonNode::asLong).toList())
                .containsExactlyInAnyOrder(listId, otherList);

        Response notChecked = read(owner, "/api/screens/runs/" + started.id() + "/not-checked");
        assertThat(notChecked.body().path("total").asInt()).isEqualTo(3);
        JsonNode staleRow = StreamSupport.stream(notChecked.body().path("rows").spliterator(), false)
                .filter(candidate -> candidate.path("reason").asString().equals("STALE")).findFirst().orElseThrow();
        assertThat(staleRow.path("symbol").asString()).isEqualTo(stale.getTickerSymbol());
        assertThat(staleRow.path("lastData").asString()).isEqualTo(DAY.minusDays(1).toString());

        Response recent = read(owner, "/api/screens/runs");
        assertThat(recent.body().path("runs").get(0).path("id").asString()).isEqualTo(started.id().toString());
        assertThat(recent.body().path("runs").get(0).path("matched").asInt()).isEqualTo(3);
        verifyNoInteractions(twelveData, yahoo);
    }

    @Test
    void anEqualRequestReusesTheSetAndOnlyNewComputationsCountTowardTheThirty() throws Exception {
        User owner = account();
        long listId = list(owner, stock(300, DAY), stock(300, DAY));
        String body = request(listId, rule(EVERY_STOCK), "change,desc");
        Response first = finish(owner, start(owner, body));
        assertThat(first.body().path("status").asString()).isEqualTo("DONE");

        // The same rule written with other ids and names is the same rule.
        Response reused = start(owner, body.replace("\"c1\"", "\"rsi-check\"").replace("\"g1\"", "\"main\""));
        assertThat(reused.status()).isEqualTo(200);
        assertThat(reused.body().path("status").asString()).isEqualTo("DONE");
        assertThat(reused.body().path("computed").asBoolean()).isFalse();
        assertThat(reused.body().path("matched").asInt()).isEqualTo(2);
        JsonNode quota = read(owner, "/api/screens/catalog").body().path("quota");
        assertThat(quota.path("computedLeft").asInt()).isEqualTo(29);
        assertThat(quota.path("runsLeft").asInt()).isEqualTo(198);

        // Fifteen minutes later a watchlist set is no longer reused: the next request computes again.
        jdbc.update("update screen_result_sets set reusable_until = current_timestamp - interval '1 second'");
        Response again = start(owner, body);
        assertThat(again.status()).isEqualTo(202);
        assertThat(again.body().path("computed").asBoolean()).isTrue();
        assertThat(finish(owner, again).body().path("matched").asInt()).isEqualTo(2);
        assertThat(read(owner, "/api/screens/catalog").body().path("quota").path("computedLeft").asInt()).isEqualTo(28);
    }

    @Test
    void reSortingAWatchlistRunLaterReadsTheSameSetWithoutRecomputing() throws Exception {
        User owner = account();
        long listId = list(owner, stock(300, DAY), stock(300, DAY), stock(300, DAY));
        Response done = finish(owner, start(owner, request(listId, rule(EVERY_STOCK), "change,desc")));
        java.sql.Timestamp computedAt = jdbc.queryForObject("select computed_at from screen_result_sets", java.sql.Timestamp.class);
        // Twenty minutes later: past the set's 15 minutes of reuse, within its week of keeping.
        jdbc.update("update screen_result_sets set reusable_until = current_timestamp - interval '5 minutes'");

        Response resorted = sort(owner, done.id(), "symbol,asc");
        assertThat(resorted.status()).isEqualTo(200);
        assertThat(resorted.body().path("status").asString()).isEqualTo("DONE");
        assertThat(resorted.body().path("computed").asBoolean()).isFalse();
        assertThat(resorted.body().path("dataDay").asString()).isEqualTo(done.body().path("dataDay").asString());
        List<String> bySymbol = symbols(resorted.body().path("rows"));
        assertThat(bySymbol).isSorted().containsExactlyInAnyOrderElementsOf(symbols(done.body().path("rows")));
        List<Double> changes = StreamSupport.stream(done.body().path("rows").spliterator(), false)
                .map(row -> row.path("changePercent").asDouble()).toList();
        assertThat(changes).isSortedAccordingTo(java.util.Comparator.reverseOrder());
        assertThat(jdbc.queryForObject("select computed_at from screen_result_sets", java.sql.Timestamp.class)).isEqualTo(computedAt);
        JsonNode quota = read(owner, "/api/screens/catalog").body().path("quota");
        assertThat(quota.path("computedLeft").asInt()).isEqualTo(29);
        assertThat(quota.path("runsLeft").asInt()).isEqualTo(198);
        // Sorts of one set are one entry among recent screens.
        assertThat(read(owner, "/api/screens/runs").body().path("runs")).hasSize(1);
        assertThat(sort(owner, done.id(), "price,asc").status()).isEqualTo(400);
    }

    /**
     * T1 and N2: 40% of the list on D, 60% three sessions behind. A pattern rule reads D; the members behind are
     * stale and not prepared; the members on D whose scans are missing are queued for preparation, free of credits.
     * Once prepared, running it again within the hour does not count as new and checks them, with no new preparing.
     */
    @Test
    void aPatternRuleReadsTheNewestDayAndPreparesMissingPatternsInTheBackground() throws Exception {
        jdbc.update("delete from analysis_requests");
        User owner = account();
        StockAsset onDay1 = stock(1_250, DAY), onDay2 = stock(1_250, DAY);
        StockAsset behind1 = stock(1_250, DAY.minusDays(3)), behind2 = stock(1_250, DAY.minusDays(3)), behind3 = stock(1_250, DAY.minusDays(3));
        long listId = list(owner, onDay1, onDay2, behind1, behind2, behind3);
        String body = request(listId, rule(NO_RECENT_CANDLESTICK), "symbol,asc");

        JsonNode first = finish(owner, start(owner, body)).body();
        assertThat(first.path("dataDay").asString()).isEqualTo(DAY.toString());
        assertThat(first.path("checked").asInt()).isZero();
        assertThat(first.path("preparing").asInt()).isEqualTo(2);
        assertThat(first.path("notChecked").path("byReason").path("PREPARING").asInt()).isEqualTo(2);
        assertThat(first.path("notChecked").path("byReason").path("STALE").asInt()).isEqualTo(3);
        assertThat(jdbc.queryForList("select stock_asset_id from analysis_requests where priority = ?", Long.class, SharedAnalysisStore.SCREENED))
                .containsExactlyInAnyOrder(onDay1.getId(), onDay2.getId());
        assertThat(jdbc.queryForObject("select reusable_until < current_timestamp + interval '3 minutes' from screen_result_sets", Boolean.class))
                .as("a set that queued preparations is reused for two minutes only").isTrue();

        entityManager.flush();
        entityManager.clear();
        // A slice stops at its time limit, so a cold first snapshot can leave the second for the next slice.
        int prepared = 0;
        for (int slice = 0, handled; slice < 5 && (handled = store.work()) > 0; slice++) prepared += handled;
        assertThat(prepared).isEqualTo(2);
        jdbc.update("update screen_result_sets set reusable_until = current_timestamp - interval '1 second'");

        Response rerun = start(owner, body);
        assertThat(rerun.body().path("computed").asBoolean()).isTrue();
        JsonNode second = finish(owner, rerun).body();
        assertThat(second.path("checked").asInt()).isEqualTo(2);
        assertThat(second.path("preparing").asInt()).isZero();
        assertThat(second.path("notChecked").path("byReason").path("STALE").asInt()).isEqualTo(3);
        assertThat(jdbc.queryForObject("select count(*) from analysis_requests", Integer.class)).isZero();
        assertThat(read(owner, "/api/screens/catalog").body().path("quota").path("computedLeft").asInt())
                .as("the re-run within the hour is free").isEqualTo(29);
        verifyNoInteractions(twelveData, yahoo);
    }

    @Test
    void oneActiveRunPerAccountQuotasAndTheQueueCap() throws Exception {
        User owner = account();
        long listId = list(owner, stock(300, DAY));
        Response queued = start(owner, request(listId, rule(EVERY_STOCK), "change,desc"));
        Response second = start(owner, request(listId, rule(EVERY_STOCK), "symbol,asc"));
        assertThat(second.status()).isEqualTo(409);
        assertThat(second.body().path("activeRunId").asString()).isEqualTo(queued.id().toString());
        assertThat(second.body().path("error").asString()).contains("already running");

        // Cancelled and failed computations still count; past 30 a new computation is refused until midnight UTC.
        jdbc.update("update screen_runs set status = 'CANCELLED' where id = ?", queued.id());
        for (int index = 0; index < 29; index++) {
            jdbc.update("""
                    insert into screen_runs (id, user_id, universe_kind, universe_key, interval, data_day, definition, cache_key, status, computed)
                    values (?, ?, 'WATCHLIST', 'watchlist:test', 'DAILY', ?, '{}'::jsonb, ?, 'FAILED', true)
                    """, UUID.randomUUID(), owner.getId(), DAY, "x".repeat(64));
        }
        Response refused = start(owner, request(listId, rule(EVERY_STOCK), "change,desc"));
        assertThat(refused.status()).isEqualTo(429);
        assertThat(refused.body().path("retryAt").asString())
                .startsWith(LocalDate.now(ZoneOffset.UTC).plusDays(1) + "T00:00");

        // The queue is shared: past its cap (3 here) the server is busy.
        User other = account();
        long otherList = list(other, stock(300, DAY));
        for (int index = 0; index < 3; index++) {
            User waiting = account();
            jdbc.update("""
                    insert into screen_runs (id, user_id, universe_kind, universe_key, interval, data_day, definition, cache_key, status)
                    values (?, ?, 'WATCHLIST', 'watchlist:test', 'DAILY', ?, '{}'::jsonb, ?, 'QUEUED')
                    """, UUID.randomUUID(), waiting.getId(), DAY, "y".repeat(64));
        }
        assertThat(start(other, request(otherList, rule(EVERY_STOCK), "change,desc")).status()).isEqualTo(503);
    }

    @Test
    void cancellingTheOnlyRunReleasesTheSetSoTheNextRunComputesIt() throws Exception {
        User owner = account();
        long listId = list(owner, stock(300, DAY), stock(300, DAY));
        String body = request(listId, rule(EVERY_STOCK), "change,desc");
        Response queued = start(owner, body);
        String key = jdbc.queryForObject("select cache_key from screen_runs where id = ?", String.class, queued.id());
        // Another instance is computing it.
        jdbc.update("""
                insert into screen_result_sets (cache_key, universe_key, interval, data_day, status, lease_owner, lease_until, reusable_until, keep_until)
                values (?, 'watchlist:test', 'DAILY', ?, 'COMPUTING', 'other-instance', current_timestamp + interval '1 minute',
                        current_timestamp, current_timestamp + interval '7 days')
                """, key, DAY);

        Response cancelled = call(mvc.perform(post("/api/screens/runs/" + queued.id() + "/cancel").with(as(owner)).with(csrf())).andReturn());
        assertThat(cancelled.body().path("status").asString()).isEqualTo("CANCELLED");
        assertThat(jdbc.queryForMap("select status, lease_owner from screen_result_sets where cache_key = ?", key))
                .containsEntry("status", "FAILED").containsEntry("lease_owner", null);
        executor.process(queued.id());
        assertThat(status(queued.id())).as("a cancelled run is not worked").isEqualTo("CANCELLED");

        Response next = start(owner, body);
        assertThat(next.body().path("computed").asBoolean()).isTrue();
        assertThat(finish(owner, next).body().path("matched").asInt()).isEqualTo(2);
    }

    @Test
    void aRunTakesOverASetWhoseComputingInstanceStopped() throws Exception {
        User owner = account();
        long listId = list(owner, stock(300, DAY));
        Response queued = start(owner, request(listId, rule(EVERY_STOCK), "change,desc"));
        String key = jdbc.queryForObject("select cache_key from screen_runs where id = ?", String.class, queued.id());
        // A set whose computing instance stopped: its lease ran out, so this run takes it over.
        jdbc.update("""
                insert into screen_result_sets (cache_key, universe_key, interval, data_day, status, lease_owner, lease_until, reusable_until, keep_until)
                values (?, 'watchlist:test', 'DAILY', ?, 'COMPUTING', 'stopped-instance', current_timestamp - interval '1 second',
                        current_timestamp, current_timestamp + interval '7 days')
                """, key, DAY);
        assertThat(finish(owner, queued).body().path("status").asString()).isEqualTo("DONE");
    }

    @Test
    void refusedRulesAndUniversesSayWhy() throws Exception {
        User owner = account();
        long listId = list(owner, stock(300, DAY));
        Response insiders = start(owner, request(listId, rule(EVERY_STOCK, """
                {"id":"c2","kind":"INSIDER","transaction":"PURCHASE","days":30}"""), "change,desc"));
        assertThat(insiders.status()).isEqualTo(400);
        assertThat(StreamSupport.stream(insiders.body().path("unsupported").spliterator(), false).map(JsonNode::asString).toList())
                .containsExactly("c2");

        Response outlook = start(owner, request(listId, rule("""
                {"id":"c1","kind":"OUTLOOK","direction":"BUY","strength":"STRONG"}"""), "change,desc"));
        assertThat(outlook.status()).isEqualTo(400);
        assertThat(outlook.body().path("error").asString()).contains("nightly index data");

        Response index = start(owner, """
                {"universe":{"kind":"INDEX","id":"sp500"},"interval":"DAILY","definition":%s}""".formatted(rule(EVERY_STOCK)));
        assertThat(index.status()).isEqualTo(400);
        assertThat(start(owner, request(listId, rule(EVERY_STOCK), "change,sideways")).status()).isEqualTo(400);
        assertThat(start(owner, request(listId, rule(EVERY_STOCK), "change,desc").replace("DAILY", "WEEKLY")).status()).isEqualTo(400);

        // A list over 600 stocks.
        long big = jdbc.queryForObject("insert into watchlists (user_id, name) values (?, 'Big') returning id", Long.class, owner.getId());
        jdbc.update("""
                insert into stock_assets (ticker_symbol, company_name, exchange, currency, instrument_type)
                select 'ZBIG' || n, 'Big ' || n, 'NASDAQ', 'USD', 'EQUITY' from generate_series(1, 601) n
                """);
        jdbc.update("insert into watchlist_members (watchlist_id, stock_asset_id) select ?, id from stock_assets where ticker_symbol like 'ZBIG%'", big);
        Response tooBig = start(owner, request(big, rule(EVERY_STOCK), "change,desc"));
        assertThat(tooBig.status()).isEqualTo(400);
        assertThat(tooBig.body().path("error").asString()).contains("600").contains("601");
        assertThat(jdbc.queryForObject("select count(*) from screen_runs where user_id = ?", Integer.class, owner.getId())).isZero();
    }

    @Test
    void anotherAccountsRunsAndListsAnswerNotFound() throws Exception {
        User owner = account();
        User stranger = account();
        long listId = list(owner, stock(300, DAY));
        Response done = finish(owner, start(owner, request(listId, rule(EVERY_STOCK), "change,desc")));

        assertThat(read(stranger, "/api/screens/runs/" + done.id()).status()).isEqualTo(404);
        assertThat(read(stranger, "/api/screens/runs/" + done.id() + "/not-checked").status()).isEqualTo(404);
        assertThat(read(stranger, "/api/screens/runs/not-a-uuid").status()).isEqualTo(404);
        assertThat(sort(stranger, done.id(), "symbol,asc").status()).isEqualTo(404);
        assertThat(start(stranger, request(listId, rule(EVERY_STOCK), "change,desc")).status()).isEqualTo(404);
        assertThat(read(stranger, "/api/screens/runs").body().path("runs")).isEmpty();
    }

    /**
     * Plan §8: the room an alert on a screen's listed matches needs counts only the stocks new to the account; the
     * whole list screened is offered with its own room and whether it allows custom alerts. A list of the listed
     * matches is made in one request. Another account's run, a run still working and results no longer kept are
     * refused, as a re-sort is.
     */
    @Test
    void aFinishedScreenShowsTheRoomAnAlertNeedsAndMakesAListOfItsMatches() throws Exception {
        User owner = account();
        StockAsset followed = stock(300, DAY), second = stock(300, DAY), third = stock(300, DAY);
        StockAsset stale = stock(300, DAY.minusDays(14));
        jdbc.update("insert into technical_outlook_subscriptions (user_id, stock_asset_id, interval, is_active) values (?, ?, 'DAILY', true)",
                owner.getId(), followed.getId());
        long listId = list(owner, followed, second, third, stale);
        Response done = finish(owner, start(owner, request(listId, rule(EVERY_STOCK), "symbol,asc")));
        assertThat(done.body().path("listed").asInt()).isEqualTo(3);
        String roomPath = "/api/screens/runs/" + done.id() + "/alert-room";

        JsonNode room = read(owner, roomPath).body();
        assertThat(room.path("listed").asInt()).isEqualTo(3);
        assertThat(room.path("matched").asInt()).isEqualTo(3);
        assertThat(room.path("alertsLeft").asInt()).isEqualTo(25);
        JsonNode listed = room.path("listedMatches");
        assertThat(listed.path("stocks").asInt()).isEqualTo(3);
        assertThat(listed.path("newForYou").asInt()).as("the followed stock costs nothing").isEqualTo(2);
        assertThat(listed.path("roomForYou").asInt()).isEqualTo(299);
        assertThat(listed.path("fits").asBoolean()).isTrue();
        JsonNode whole = room.path("watchlist");
        assertThat(whole.path("id").asLong()).isEqualTo(listId);
        assertThat(whole.path("allowsCustomAlerts").asBoolean()).isTrue();
        assertThat(whole.path("alert").path("stocks").asInt()).as("the stale member is watched too").isEqualTo(4);
        assertThat(whole.path("alert").path("newForYou").asInt()).isEqualTo(3);
        jdbc.update("insert into watchlist_disallowed_signals (watchlist_id, signal_type) values (?, 'CUSTOM')", listId);
        assertThat(read(owner, roomPath).body().path("watchlist").path("allowsCustomAlerts").asBoolean()).isFalse();

        Response made = makeList(owner, done.id(), "{\"name\":\"  Oversold bounce, 13 Nov \"}");
        assertThat(made.status()).isEqualTo(201);
        long created = made.body().path("id").asLong();
        assertThat(made.body().path("name").asString()).isEqualTo("Oversold bounce, 13 Nov");
        assertThat(made.body().path("stocks").asInt()).isEqualTo(3);
        assertThat(jdbc.queryForList("select stock_asset_id from watchlist_members where watchlist_id = ?", Long.class, created))
                .containsExactlyInAnyOrder(followed.getId(), second.getId(), third.getId());
        assertThat(jdbc.queryForObject("select user_id from watchlists where id = ?", Long.class, created)).isEqualTo(owner.getId());
        assertThat(makeList(owner, done.id(), "{\"name\":\" \"}").status()).isEqualTo(400);

        User stranger = account();
        assertThat(read(stranger, roomPath).status()).isEqualTo(404);
        assertThat(makeList(stranger, done.id(), "{\"name\":\"Mine\"}").status()).isEqualTo(404);

        Response working = start(owner, request(listId, rule(NO_RECENT_CANDLESTICK), "symbol,asc"));
        assertThat(read(owner, "/api/screens/runs/" + working.id() + "/alert-room").status()).isEqualTo(409);
        jdbc.update("update screen_result_sets set keep_until = current_timestamp - interval '1 minute'");
        assertThat(read(owner, roomPath).status()).isEqualTo(409);
        assertThat(makeList(owner, done.id(), "{\"name\":\"Late\"}").status()).isEqualTo(409);
        verifyNoInteractions(twelveData, yahoo);
    }

    @Test
    void savedScreensKeepAListRuleAndSortRunAgainAndBelongToTheirAccount() throws Exception {
        User owner = account();
        StockAsset first = stock(300, DAY), second = stock(300, DAY);
        long listId = list(owner, first, second);
        String screen = """
                {"name":"  Strong closes ","universe":{"kind":"WATCHLIST","watchlistId":%d},"definition":%s,"presetId":"no-such-preset",
                 "sort":"symbol,asc"}
                """.formatted(listId, rule(EVERY_STOCK));
        Response saved = send(owner, post("/api/screens/saved"), screen);
        assertThat(saved.status()).isEqualTo(201);
        long id = saved.body().path("id").asLong();
        assertThat(saved.body().path("name").asString()).isEqualTo("Strong closes");
        assertThat(saved.body().path("watchlistId").asLong()).isEqualTo(listId);
        assertThat(saved.body().path("watchlistName").asString()).startsWith("Screen list");
        assertThat(saved.body().path("presetId").isNull()).as("an unknown preset is dropped").isTrue();
        assertThat(saved.body().path("sort").asString()).isEqualTo("symbol,asc");
        assertThat(saved.body().path("lastRunAt").isNull()).isTrue();
        assertThat(saved.body().path("definition").path("groups").size()).isEqualTo(1);
        assertThat(send(owner, post("/api/screens/saved"), screen.replace("Strong closes", " ")).status()).isEqualTo(400);
        assertThat(send(owner, post("/api/screens/saved"), screen.replace("symbol,asc", "price,up")).status()).isEqualTo(400);

        // Pinned first, then the most recently changed; pinning is not a change.
        long second2 = send(owner, post("/api/screens/saved"), screen.replace("Strong closes", "Second")).body().path("id").asLong();
        assertThat(ids(read(owner, "/api/screens/saved").body().path("screens"))).containsExactly(second2, id);
        assertThat(send(owner, put("/api/screens/saved/" + id + "/pinned"), "{\"pinned\":true}").body().path("pinned").asBoolean()).isTrue();
        JsonNode listed = read(owner, "/api/screens/saved").body();
        assertThat(ids(listed.path("screens"))).containsExactly(id, second2);
        assertThat(listed.path("max").asInt()).isEqualTo(SavedScreenService.MAX_PER_ACCOUNT);
        assertThat(send(owner, put("/api/screens/saved/" + id), "{\"name\":\" Renamed \"}").body().path("name").asString()).isEqualTo("Renamed");
        assertThat(send(owner, put("/api/screens/saved/" + id), "{\"name\":\"\"}").status()).isEqualTo(400);

        // A run from it links back, records when it ran, and Recent names it.
        Response run = finish(owner, start(owner, fromSaved(request(listId, rule(EVERY_STOCK), "symbol,asc"), id)));
        assertThat(run.body().path("savedScreenId").asLong()).isEqualTo(id);
        assertThat(read(owner, "/api/screens/saved/" + id).body().path("lastRunAt").isNull()).isFalse();
        assertThat(read(owner, "/api/screens/runs").body().path("runs").get(0).path("savedName").asString()).isEqualTo("Renamed");
        Response resorted = sort(owner, run.id(), "change,desc");
        assertThat(resorted.body().path("savedScreenId").asLong()).as("a re-sort keeps the link").isEqualTo(id);

        // Another account's screen looks missing, also when a run names it; so does another account's list.
        User stranger = account();
        long strangerList = list(stranger, first);
        assertThat(read(stranger, "/api/screens/saved/" + id).status()).isEqualTo(404);
        assertThat(send(stranger, put("/api/screens/saved/" + id), "{\"name\":\"Mine\"}").status()).isEqualTo(404);
        assertThat(send(stranger, put("/api/screens/saved/" + id + "/pinned"), "{\"pinned\":false}").status()).isEqualTo(404);
        assertThat(send(stranger, delete("/api/screens/saved/" + id), null).status()).isEqualTo(404);
        assertThat(start(stranger, fromSaved(request(strangerList, rule(EVERY_STOCK), "symbol,asc"), id)).status()).isEqualTo(404);
        assertThat(send(stranger, post("/api/screens/saved"), screen).status()).isEqualTo(404);
        assertThat(read(stranger, "/api/screens/saved").body().path("screens").size()).isZero();

        // The account export carries them.
        @SuppressWarnings("unchecked")
        List<java.util.Map<String, Object>> exported = (List<java.util.Map<String, Object>>) export.collect(owner.getId()).get("savedScreens");
        assertThat(exported).extracting(row -> row.get("name")).containsExactly("Renamed", "Second");

        // A deleted list leaves the screen without one; a deleted screen leaves its runs, unlinked.
        jdbc.update("delete from watchlists where id = ?", listId);
        JsonNode orphan = read(owner, "/api/screens/saved/" + id).body();
        assertThat(orphan.path("watchlistId").isNull()).isTrue();
        assertThat(orphan.path("watchlistName").isNull()).isTrue();
        assertThat(send(owner, delete("/api/screens/saved/" + id), null).status()).isEqualTo(204);
        assertThat(jdbc.queryForObject("select count(*) from screen_runs where saved_screen_id is null and id in (?, ?)", Integer.class,
                run.id(), resorted.id())).isEqualTo(2);
        assertThat(read(owner, "/api/screens/saved/" + id).status()).isEqualTo(404);

        // 25 per account.
        long another = list(owner, second);
        for (int i = 0; i < SavedScreenService.MAX_PER_ACCOUNT - 1; i++) {
            jdbc.update("insert into saved_screens (user_id, name, universe_kind, watchlist_id, definition) values (?, ?, 'WATCHLIST', ?, '{}'::jsonb)",
                    owner.getId(), "Filler " + i, another);
        }
        String full = screen.replace("\"watchlistId\":" + listId, "\"watchlistId\":" + another);
        assertThat(send(owner, post("/api/screens/saved"), full).status()).isEqualTo(409);

        // Deleting the account deletes them.
        assertThat(jdbc.queryForObject("""
                select confdeltype::text from pg_constraint
                where conrelid = 'saved_screens'::regclass and confrelid = 'users'::regclass and contype = 'f'
                """, String.class)).isEqualTo("c");
        verifyNoInteractions(twelveData, yahoo);
    }

    /** Plan §4, retention: stuck runs fail after half an hour, runs go after 7 days, sets once nobody read them for 7. */
    @Test
    void cleanupFailsStuckRunsAndDropsWhatIsNoLongerKept() throws Exception {
        User owner = account();
        long listId = list(owner, stock(300, DAY));
        Response done = finish(owner, start(owner, request(listId, rule(EVERY_STOCK), "change,desc")));
        UUID stuck = UUID.randomUUID(), old = UUID.randomUUID();
        User other = account();
        jdbc.update("""
                insert into screen_runs (id, user_id, universe_kind, universe_key, interval, data_day, definition, cache_key, status, created_at)
                values (?, ?, 'WATCHLIST', 'watchlist:test', 'DAILY', ?, '{}'::jsonb, ?, 'RUNNING', current_timestamp - interval '31 minutes'),
                       (?, ?, 'WATCHLIST', 'watchlist:test', 'DAILY', ?, '{}'::jsonb, ?, 'DONE', current_timestamp - interval '8 days')
                """, stuck, other.getId(), DAY, "s".repeat(64), old, other.getId(), DAY, "o".repeat(64));

        executor.cleanup();
        assertThat(status(stuck)).isEqualTo("FAILED");
        assertThat(jdbc.queryForObject("select count(*) from screen_runs where id = ?", Integer.class, old)).isZero();
        assertThat(jdbc.queryForObject("select count(*) from screen_result_sets", Integer.class)).as("still kept").isEqualTo(1);

        jdbc.update("update screen_result_sets set keep_until = current_timestamp - interval '1 second'");
        executor.cleanup();
        assertThat(jdbc.queryForObject("select count(*) from screen_result_sets", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("select count(*) from screen_result_rows", Integer.class)).isZero();
        assertThat(read(owner, "/api/screens/runs/" + done.id()).body().path("expired").asBoolean()).isTrue();
        assertThat(sort(owner, done.id(), "symbol,asc").status()).isEqualTo(409);
    }

    @Test
    void theCatalogOffersOwnListsWithTheirDataAgeAndTheIndexesAsNotPrepared() throws Exception {
        User owner = account();
        long listId = list(owner, stock(300, DAY), stock(300, DAY), stock(300, DAY.minusDays(1)), stock(300, DAY, "XETRA", "EUR"));
        JsonNode catalog = read(owner, "/api/screens/catalog").body();

        assertThat(StreamSupport.stream(catalog.path("indexes").spliterator(), false).map(index -> index.path("id").asString()).toList())
                .containsExactly("sp500", "nasdaq100", "dow");
        assertThat(catalog.path("indexes")).allSatisfy(index -> assertThat(index.path("state").asString()).isEqualTo("NOT_PREPARED"));
        JsonNode list = catalog.path("watchlists").get(0);
        assertThat(list.path("id").asLong()).isEqualTo(listId);
        assertThat(list.path("members").asInt()).isEqualTo(4);
        assertThat(list.path("usMembers").asInt()).isEqualTo(3);
        assertThat(list.path("newestDay").asString()).isEqualTo(DAY.toString());
        assertThat(list.path("current").asInt()).isEqualTo(2);
        assertThat(StreamSupport.stream(catalog.path("presets").spliterator(), false).map(preset -> preset.path("id").asString()).toList())
                .contains("oversold-bounce", "golden-cross").doesNotContain("insider-cluster", "congress-trend", "uptrend-pullback");
        assertThat(StreamSupport.stream(catalog.path("kinds").spliterator(), false).map(JsonNode::asString).toList())
                .containsExactly("VALUE", "DIVERGENCE", "PATTERN");
        assertThat(catalog.path("limits").path("members").asInt()).isEqualTo(600);
        assertThat(catalog.path("limits").path("computedPerDay").asInt()).isEqualTo(30);
        assertThat(catalog.path("limits").path("runsPerDay").asInt()).isEqualTo(200);
        assertThat(catalog.path("quota").path("computedLeft").asInt()).isEqualTo(30);
        // The screen-only presets follow the examples, named by the screener's own texts.
        assertThat(StreamSupport.stream(catalog.path("presets").spliterator(), false)
                .filter(preset -> "screener".equals(preset.path("source").asString())).map(preset -> preset.path("id").asString()).toList())
                .containsExactly("bearish-rsi-divergence", "confirmed-bullish-candlestick");
        assertThat(catalog.path("presets")).allSatisfy(preset -> assertThat(preset.path("definition").path("groups").isArray()).isTrue());
    }

    @Test
    void thePageOpensUnderSignalsAndWatchlistsOfferToScreenAList() throws Exception {
        User owner = account();
        String page = mvc.perform(get("/screener").param("watchlist", "5").param("run", "not-a-run").with(as(owner)))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.view().name("screener"))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.model().attribute("navigationSection", "screener"))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.model().attribute("selectedWatchlist", 5L))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.model().attribute("openedRun", (Object) null))
                .andReturn().getResponse().getContentAsString();
        assertThat(page).containsPattern("data-nav-section=\"screener\"[^>]*aria-current=\"page\"").contains("data-watchlist=\"5\"")
                .doesNotContain("data-run=").doesNotContain("data-saved=");
        String saved = mvc.perform(get("/screener/saved/12").with(as(owner))).andReturn().getResponse().getContentAsString();
        assertThat(saved).contains("data-saved=\"12\"").containsPattern("data-nav-section=\"screener\"[^>]*aria-current=\"page\"");
        String watchlists = mvc.perform(get("/watchlists").with(as(owner))).andReturn().getResponse().getContentAsString();
        assertThat(watchlists).contains("data-screener=\"on\"").contains("data-nav-section=\"screener\"");
    }

    /** PR F: the builder's rule-only mode, its "Find stocks that match now", and an alert page's link to the screener. */
    @Test
    void theBuilderEditsAScreensRuleAndAlertsLeadToTheScreener() throws Exception {
        User owner = account();
        String forScreen = mvc.perform(get("/custom-alerts/new").param("for", "screen").with(as(owner))).andReturn().getResponse().getContentAsString();
        assertThat(forScreen).contains("data-for-screen=\"on\"").contains("ca-for-screen").contains("data-ca-screen-run")
                .contains("Rule for a screen").contains("href=\"/screener\"").doesNotContain("data-ca-find-stocks")
                .containsPattern("data-nav-section=\"screener\"[^>]*aria-current=\"page\"");
        String builder = mvc.perform(get("/custom-alerts/new").with(as(owner))).andReturn().getResponse().getContentAsString();
        assertThat(builder).doesNotContain("data-for-screen").doesNotContain("data-ca-screen-run")
                .contains("data-ca-find-stocks").contains("target=\"_blank\"");
        String other = mvc.perform(get("/custom-alerts/new").param("for", "anything").with(as(owner))).andReturn().getResponse().getContentAsString();
        assertThat(other).doesNotContain("data-for-screen");

        String screener = mvc.perform(get("/screener").param("alert", "5").param("from", "builder").with(as(owner)))
                .andReturn().getResponse().getContentAsString();
        assertThat(screener).contains("data-alert=\"5\"").contains("data-from-builder=\"on\"").contains("data-sc-builder-link");
        String plain = mvc.perform(get("/screener").param("from", "elsewhere").with(as(owner))).andReturn().getResponse().getContentAsString();
        assertThat(plain).doesNotContain("data-from-builder").doesNotContain("data-alert=");

        long alert = alert(owner, "Breakout", """
                {"id":"c1","kind":"VALUE","subject":{"kind":"PRICE","field":"CLOSE"},"operator":"ABOVE","compare":{"kind":"VALUE","value":100},
                 "window":{"mode":"LATEST"}}""");
        String alertPage = mvc.perform(get("/custom-alerts/" + alert).with(as(owner))).andReturn().getResponse().getContentAsString();
        assertThat(alertPage).contains("href=\"/screener?alert=" + alert + "\"").contains("Find other stocks that match now");
        // A rule a screen can't read doesn't lead to the screener.
        long filings = alert(owner, "Insider buys", """
                {"id":"c1","kind":"INSIDER","transaction":"PURCHASE","days":30,"minCount":1,"roles":[]}""");
        String filingsPage = mvc.perform(get("/custom-alerts/" + filings).with(as(owner))).andReturn().getResponse().getContentAsString();
        assertThat(filingsPage).contains("Insider buys").doesNotContain("/screener?alert=");
    }

    private long alert(User owner, String name, String condition) {
        return jdbc.queryForObject("""
                insert into custom_alerts (user_id, name, description, intervals, definition, trigger_mode, quiet_candles, outcome_candles,
                                           email_enabled, active)
                values (?, ?, '', cast('{DAILY}' as varchar(16)[]), ?, 'BECOMES_TRUE', 0, 10, false, true) returning id
                """, Long.class, owner.getId(), name,
                "{\"version\":1,\"match\":\"ALL\",\"groups\":[{\"id\":\"g1\",\"match\":\"ALL\",\"conditions\":[" + condition.strip() + "]}]}");
    }
}
