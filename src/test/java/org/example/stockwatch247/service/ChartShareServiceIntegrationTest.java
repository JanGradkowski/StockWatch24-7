package org.example.stockwatch247.service;

import org.example.stockwatch247.i18n.AppLanguage;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.i18n.LocaleContextHolder;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * Shared charts on the server (plan §3, §4.3, §4.4, §7, §11): links, their limits, the snapshot built from the
 * owner's stored layout and drawings, US-only symbols, the frozen candle window, copying and clean-up. The market-data
 * providers are mocks that must never be called.
 */
@SpringBootTest(properties = {"alerts.schedule.enabled=false", "alerts.email.enabled=false"})
@Transactional
class ChartShareServiceIntegrationTest {
    private static final double CANARY = 999_999;

    @MockitoBean
    private TwelveDataService twelveData;
    @MockitoBean
    private YahooFinanceService yahoo;
    @Autowired
    private ChartShareService shares;
    @Autowired
    private ChartShareViews views;
    @Autowired
    private ChartStateService state;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private ObjectMapper json;
    @Autowired
    private jakarta.persistence.EntityManager entities;

    @AfterEach
    void englishAgain() {
        LocaleContextHolder.resetLocaleContext();
    }

    private long user(String firstName) {
        return jdbc.queryForObject("""
                insert into users (email, password_hash, first_name, last_name, is_verified)
                values (?, 'test-hash', ?, 'Owner', true) returning id
                """, Long.class, "share-" + UUID.randomUUID().toString().substring(0, 8) + "@example.com", firstName);
    }

    private String asset(String mic, String currency, String type) {
        StringBuilder symbol = new StringBuilder("ZQ");
        for (int index = 0; index < 5; index++) symbol.append((char) ('A' + ThreadLocalRandom.current().nextInt(26)));
        jdbc.update("""
                insert into stock_assets (ticker_symbol, company_name, exchange, mic_code, currency, instrument_type)
                values (?, 'Share test', 'NASDAQ', ?, ?, ?)
                """, symbol.toString(), mic, currency, type);
        return symbol.toString();
    }

    private String listed() {
        return asset("XNGS", "USD", "EQUITY");
    }

    private LocalDate asOf() {
        return shares.asOf();
    }

    /** Daily bars up to two days after today; every bar after the share day closes at the canary price. */
    private void daily(String symbol, int days) {
        LocalDate last = asOf().plusDays(3);
        List<Object[]> rows = new ArrayList<>();
        for (int index = days; index >= 0; index--) {
            LocalDate date = last.minusDays(index);
            double close = date.isAfter(asOf()) ? CANARY : 100 + (days - index) * 0.05;
            rows.add(new Object[]{symbol, "1d", date.atStartOfDay(ZoneOffset.UTC).toEpochSecond(), close, close + 1, close - 1, close, 1_000L});
        }
        jdbc.batchUpdate("insert into candles (symbol, time_interval, timestamp, open_price, high_price, low_price, close_price, volume) "
                + "values (?, ?, ?, ?, ?, ?, ?, ?)", rows);
    }

    private static long day(LocalDate date) {
        return date.atStartOfDay(ZoneOffset.UTC).toEpochSecond();
    }

    private void layout(long owner, String scope, String payload) {
        state.saveLayout(owner, scope, payload);
    }

    private ChartShareService.CreateRequest request(String symbol, List<String> drawings) {
        return new ChartShareService.CreateRequest(30, "Breakout", "Watch the neckline.\nThen the volume.", "Jan's charts",
                "1", Map.of("crosshair", true), List.of(new ChartShareService.SlotRequest("stock", symbol, "1d",
                new ChartShareService.VisibleRange(day(asOf().minusDays(120)), day(asOf())), drawings)));
    }

    private static String token(ChartShareService.Created created) {
        assertThat(created.url()).startsWith("/shared-chart#");
        return created.url().substring("/shared-chart#".length());
    }

    @Test
    void theSnapshotHoldsTheStoredLayoutAndOnlyThePickedDrawingsUnderNewIds() {
        long owner = user("Ownerfirst");
        String symbol = listed();
        String compared = listed();
        layout(owner, "stock", """
                {"version":1,"indicators":[
                  {"id":"sma-1","type":"SMA","inputs":{"period":20},"styles":{"color":"#ff0000"}},
                  {"id":"cmp-1","type":"CORRELATION_COEFFICIENT","inputs":{"symbol":"%s","period":20}},
                  {"id":"gone","type":"NO_SUCH_INDICATOR"}],
                 "paneHeights":{"cmp-1":120},"typeDefaults":{"SMA":{"inputs":{"period":50}}},
                 "extras":{"chartType":"candles","scale":{"mode":"log"},"volume":true,"sidePanelWidth":420,"dataWindow":true}}
                """.formatted(compared));
        state.saveDrawing(owner, symbol, "keep-1", "{\"id\":\"keep-1\",\"type\":\"trendLine\",\"points\":[]}", null);
        state.saveDrawing(owner, symbol, "keep-2", "{\"id\":\"keep-2\",\"type\":\"horizontalLine\",\"pane\":\"cmp-1\"}", null);
        state.saveDrawing(owner, symbol, "private", "{\"id\":\"private\",\"type\":\"text\",\"text\":\"my secret plan\"}", null);

        ChartShareService.Created created = shares.create(owner, request(symbol, List.of("keep-1", "keep-2", "missing")));
        assertThat(created.asOf()).isEqualTo(asOf());
        assertThat(token(created)).matches("[A-Za-z0-9_-]{43}");

        ChartShareService.Shared share = shares.find(token(created)).orElseThrow();
        JsonNode slot = share.snapshot().path("slots").get(0);
        assertThat(slot.path("symbol").asString()).isEqualTo(symbol);
        assertThat(slot.path("currency").asString()).isEqualTo("USD");
        assertThat(slot.path("chartType").asString()).isEqualTo("candles");
        assertThat(slot.path("scale").path("mode").asString()).isEqualTo("log");
        assertThat(slot.has("sidePanelWidth")).isFalse();
        assertThat(slot.has("dataWindow")).isFalse();
        assertThat(slot.path("indicators")).extracting(node -> node.path("id").asString()).containsExactly("sma-1", "cmp-1");
        assertThat(slot.path("paneHeights").path("cmp-1").asInt()).isEqualTo(120);
        assertThat(share.snapshot().toString()).doesNotContain("typeDefaults").doesNotContain("my secret plan")
                .doesNotContain("keep-1").doesNotContain("keep-2").doesNotContain("private");
        assertThat(slot.path("drawings")).hasSize(2).allSatisfy(drawing ->
                assertThat(UUID.fromString(drawing.path("id").asString())).isNotNull());
        // A drawing on an indicator pane keeps its pane: panes are named after indicator ids.
        assertThat(slot.path("drawings")).anySatisfy(drawing -> assertThat(drawing.path("pane").asString()).isEqualTo("cmp-1"));

        ChartShareService.SharedView view = shares.view(share);
        assertThat(view.title()).isEqualTo("Breakout");
        assertThat(view.note()).isEqualTo("Watch the neckline.\nThen the volume.");
        assertThat(view.byline()).isEqualTo("Jan's charts");
        assertThat(view.links().path("crosshair").asBoolean()).isTrue();
        assertThat(view.asOf()).isEqualTo(asOf());
    }

    @Test
    void theTokenIsShownOnceAndOnlyItsHashIsStored() {
        long owner = user("Hashed");
        String symbol = listed();
        ChartShareService.Created created = shares.create(owner, request(symbol, List.of()));
        String token = token(created);

        List<Map<String, Object>> rows = jdbc.queryForList("select * from chart_shares where id = ?", created.id());
        assertThat(rows).singleElement().satisfies(row -> {
            row.values().forEach(value -> assertThat(String.valueOf(value)).doesNotContain(token));
            assertThat(row.get("token_hash")).isEqualTo(ChartShareService.hash(token));
        });
        assertThat(shares.list(owner)).singleElement().satisfies(listed -> {
            assertThat(listed.id()).isEqualTo(created.id());
            assertThat(listed.symbol()).isEqualTo(symbol);
            assertThat(listed.title()).isEqualTo("Breakout");
            assertThat(listed.asOf()).isEqualTo(asOf());
            assertThat(listed.toString()).doesNotContain(token);
        });
        assertThat(shares.find(token.substring(1) + "A")).isEmpty();
        assertThat(shares.find("not a token")).isEmpty();
        assertThat(shares.find(null)).isEmpty();
    }

    @Test
    void turnedOffExpiredAndDeletingOwnersLinksAreUnavailableAndOthersCannotTouchThem() {
        long owner = user("Revoker");
        long other = user("Intruder");
        String symbol = listed();
        String first = token(shares.create(owner, request(symbol, List.of())));
        ChartShareService.Created second = shares.create(owner, request(symbol, List.of()));
        String third = token(shares.create(owner, request(symbol, List.of())));

        assertThatThrownBy(() -> shares.revoke(other, second.id())).isInstanceOf(ChartShareService.NotFoundException.class);
        assertThatThrownBy(() -> shares.update(other, second.id(), new ChartShareService.UpdateRequest("Mine", null, null)))
                .isInstanceOf(ChartShareService.NotFoundException.class);
        assertThat(shares.find(token(second))).isPresent();

        shares.revoke(owner, second.id());
        shares.revoke(owner, second.id());
        assertThat(shares.find(token(second))).isEmpty();
        assertThatThrownBy(() -> shares.update(owner, second.id(), new ChartShareService.UpdateRequest("Again", null, null)))
                .isInstanceOf(ChartShareService.NotFoundException.class);

        jdbc.update("update chart_shares set expires_at = current_timestamp - interval '1 minute' where token_hash = ?",
                ChartShareService.hash(first));
        assertThat(shares.find(first)).isEmpty();

        jdbc.update("update users set deletion_requested_at = current_timestamp where id = ?", owner);
        assertThat(shares.find(third)).isEmpty();
        jdbc.update("update users set deletion_requested_at = null where id = ?", owner);
        assertThat(shares.find(third)).isPresent();
        assertThat(shares.revokeAll(owner)).isEqualTo(2);
        assertThat(shares.find(third)).isEmpty();

        jdbc.update("delete from users where id = ?", owner);
        assertThat(jdbc.queryForObject("select count(*) from chart_shares where owner_id = ?", Integer.class, owner)).isZero();
    }

    @Test
    void ownersChangeTheTitleNoteAndExpiry() {
        long owner = user("Editor");
        ChartShareService.Created created = shares.create(owner, request(listed(), List.of()));
        ChartShareService.Listed updated = shares.update(owner, created.id(), new ChartShareService.UpdateRequest("New title", "", 365));
        assertThat(updated.title()).isEqualTo("New title");
        assertThat(updated.expiresAt()).isAfter(java.time.Instant.now().plus(java.time.Duration.ofDays(364)));
        ChartShareService.Shared share = shares.find(token(created)).orElseThrow();
        assertThat(shares.view(share).note()).isNull();
        assertThat(shares.view(share).byline()).isEqualTo("Jan's charts");
        assertThatThrownBy(() -> shares.update(owner, created.id(), new ChartShareService.UpdateRequest(null, null, 14)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void onlyUsListedStocksAndEtfsCanBeShared() {
        long owner = user("Markets");
        String adr = asset("XNAS", "USD", "EQUITY");
        String otc = asset("OTCM", "USD", "EQUITY");
        String euro = asset("XNYS", "EUR", "EQUITY");
        String index = asset("XNYS", "USD", "INDEX");
        assertThat(shares.create(owner, request(adr, List.of())).id()).isNotNull();
        for (String symbol : List.of(otc, euro, index, "ZZNOTSTORED", "BHP.AX", "VOD.L", "^GSPC", "GC=F", "EURUSD=X")) {
            assertThatThrownBy(() -> shares.create(owner, request(symbol, List.of()))).as(symbol)
                    .isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> shares.create(owner, request(otc, List.of())))
                .hasMessage("Only US-listed stocks and ETFs can be shared for now.");

        // A Compare input counts as a symbol the chart shows.
        String symbol = listed();
        layout(owner, "stock", "{\"indicators\":[{\"id\":\"c\",\"type\":\"CORRELATION_COEFFICIENT\",\"inputs\":{\"symbol\":\"VOD.L\"}}]}");
        assertThatThrownBy(() -> shares.create(owner, request(symbol, List.of())))
                .hasMessage("Only US-listed stocks and ETFs can be shared for now.");

        // A symbol that stops being US-listed takes the link down with it.
        layout(owner, "stock", "{\"indicators\":[]}");
        String token = token(shares.create(owner, request(symbol, List.of())));
        assertThat(shares.find(token)).isPresent();
        jdbc.update("update stock_assets set mic_code = 'OTCM' where ticker_symbol = ?", symbol);
        entities.clear(); // a request reads the asset afresh; this test's one transaction would keep it cached
        assertThat(shares.find(token)).isEmpty();
    }

    @Test
    void gridLayoutsAreShared() {
        long owner = user("Grids");
        String symbol = listed();
        // The 2x2 grid holds four charts and the 1 + 2 grid three; any other count is refused.
        assertThatThrownBy(() -> shares.create(owner, new ChartShareService.CreateRequest(30, null, null, null, "2x2", null,
                List.of(new ChartShareService.SlotRequest("stock", symbol, "1d", null, List.of()),
                        new ChartShareService.SlotRequest("stock.slot2", symbol, "1wk", null, List.of()),
                        new ChartShareService.SlotRequest("stock.slot3", symbol, "1mo", null, List.of())))))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(shares.create(owner, new ChartShareService.CreateRequest(30, null, null, null, "2x2", null,
                List.of(new ChartShareService.SlotRequest("stock", symbol, "1d", null, List.of()),
                        new ChartShareService.SlotRequest("stock.slot2", symbol, "1wk", null, List.of()),
                        new ChartShareService.SlotRequest("stock.slot3", symbol, "1mo", null, List.of()),
                        new ChartShareService.SlotRequest("stock.slot4", symbol, "1d", null, List.of())))).id()).isNotNull();
        assertThat(shares.create(owner, new ChartShareService.CreateRequest(30, null, null, null, "1+2", null,
                List.of(new ChartShareService.SlotRequest("stock", symbol, "1d", null, List.of()),
                        new ChartShareService.SlotRequest("stock.slot2", symbol, "1wk", null, List.of()),
                        new ChartShareService.SlotRequest("stock.slot3", symbol, "1mo", null, List.of())))).id()).isNotNull();
    }

    @Test
    void linksHaveLimits() {
        long owner = user("Limits");
        String symbol = listed();
        List<String> tooMany = new ArrayList<>();
        for (int index = 0; index < 201; index++) tooMany.add("d" + index);
        assertThatThrownBy(() -> shares.create(owner, request(symbol, tooMany)))
                .hasMessage("A shared chart can have at most 200 drawings.");
        assertThatThrownBy(() -> shares.create(owner, new ChartShareService.CreateRequest(30, null, null, null, "2h", null,
                List.of(new ChartShareService.SlotRequest("stock", symbol, "1d", null, List.of())))))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> shares.create(owner, new ChartShareService.CreateRequest(14, null, null, null, "1", null,
                List.of(new ChartShareService.SlotRequest("stock", symbol, "1d", null, List.of())))))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> shares.create(owner, new ChartShareService.CreateRequest(30, null, null, null, "1", null,
                List.of(new ChartShareService.SlotRequest("stock", symbol, "15min", null, List.of())))))
                .hasMessage("Daily, weekly or monthly candles only.");
        assertThatThrownBy(() -> shares.create(owner, new ChartShareService.CreateRequest(30, null, null, null, "1",
                Map.of("everything", true), List.of(new ChartShareService.SlotRequest("stock", symbol, "1d", null, List.of())))))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> shares.create(owner, new ChartShareService.CreateRequest(30, "x".repeat(121), null, null, "1",
                null, List.of(new ChartShareService.SlotRequest("stock", symbol, "1d", null, List.of())))))
                .hasMessage("This text is too long.");
        for (String byline : List.of("StockWatch team", "Support desk", "the admin", "Pomoc techniczna", "WSPARCIE")) {
            assertThatThrownBy(() -> ChartShareService.byline(byline)).as(byline)
                    .hasMessage("This signature can't be used. Choose another.");
        }
        assertThatThrownBy(() -> ChartShareService.plainText("line\u0007bell", 60, true)).isInstanceOf(IllegalArgumentException.class);
        assertThat(ChartShareService.plainText("  \r\n ", 60, true)).isNull();

        // A snapshot over 256 KB is refused.
        String big = "{\"id\":\"%s\",\"type\":\"text\",\"text\":\"" + "y".repeat(1_900) + "\"}";
        List<String> heavy = new ArrayList<>();
        for (int index = 0; index < 150; index++) {
            state.saveDrawing(owner, symbol, "big-" + index, big.formatted("big-" + index), null);
            heavy.add("big-" + index);
        }
        assertThatThrownBy(() -> shares.create(owner, request(symbol, heavy))).hasMessage("This chart is too large to share.");

        // 100 active links per account; links turned off or expired do not count.
        for (int index = 0; index < ChartShareService.MAX_ACTIVE_SHARES; index++) {
            jdbc.update("insert into chart_shares (id, token_hash, owner_id, symbol, snapshot, as_of, expires_at) "
                    + "values (?, ?, ?, ?, '{}', current_date, current_timestamp + interval '1 day')",
                    UUID.randomUUID(), ChartShareService.hash("t" + index + symbol), owner, symbol);
        }
        assertThatThrownBy(() -> shares.create(owner, request(symbol, List.of())))
                .isInstanceOf(ConflictException.class).hasMessage("You have too many active links. Turn one off first.");
        jdbc.update("update chart_shares set revoked_at = current_timestamp where id = (select id from chart_shares where owner_id = ? limit 1)", owner);
        assertThat(shares.create(owner, request(symbol, List.of())).id()).isNotNull();
    }

    @Test
    void viewersGetStoredCandlesUpToTheShareDayOnlyAndNoProviderIsAsked() {
        long owner = user("Window");
        String symbol = listed();
        String compared = listed();
        daily(symbol, 3_000);
        daily(compared, 3_000);
        layout(owner, "stock", """
                {"indicators":[{"id":"sma","type":"SMA","inputs":{"period":5}},
                               {"id":"cmp","type":"CORRELATION_COEFFICIENT","inputs":{"symbol":"%s","period":20}}]}
                """.formatted(compared));
        ChartShareService.Shared share = shares.find(token(shares.create(owner, request(symbol, List.of())))).orElseThrow();
        long cutoff = CandleCompletionService.asOfCutoff("1d", asOf());

        ChartShareService.CandleWindow window = shares.candles(share, 0);
        assertThat(window.asOf()).isEqualTo(asOf());
        // 120 visible days plus 500 bars before them; nothing on or after the cut.
        assertThat(window.candles()).hasSize(121 + ChartShareService.CONTEXT_BARS);
        assertThat(window.candles().getLast().timestamp()).isEqualTo(day(asOf()));
        assertThat(window.candles()).allSatisfy(candle -> {
            assertThat(candle.timestamp()).isLessThan(cutoff);
            assertThat(candle.closePrice()).isNotEqualTo(CANARY);
        });

        ChartTechnicalIndicatorService.IndicatorBatchView indicators = shares.indicators(share, 0);
        assertThat(indicators.indicators()).extracting(ChartTechnicalIndicatorService.IndicatorConfigurationView::id)
                .containsExactly("sma", "cmp");
        assertThat(indicators.indicators()).allSatisfy(view -> {
            assertThat(view.error()).isNull();
            assertThat(view.series()).isNotEmpty().allSatisfy(series -> assertThat(series.points()).isNotEmpty()
                    .allSatisfy(point -> assertThat(point.timestamp()).isLessThan(cutoff)));
        });
        assertThatThrownBy(() -> shares.candles(share, 1)).isInstanceOf(IllegalArgumentException.class);
        verifyNoInteractions(twelveData, yahoo);
    }

    @Test
    void aWindowIsAtMostTwoThousandBars() {
        long owner = user("Wide");
        String symbol = listed();
        daily(symbol, 3_000);
        ChartShareService.Shared wide = shares.find(token(shares.create(owner, new ChartShareService.CreateRequest(30, null,
                null, null, "1", null, List.of(new ChartShareService.SlotRequest("stock", symbol, "1d",
                new ChartShareService.VisibleRange(day(asOf().minusDays(2_500)), day(asOf())), List.of())))))).orElseThrow();
        assertThat(shares.candles(wide, 0).candles()).hasSize(ChartShareService.MAX_WINDOW_BARS)
                .last().satisfies(candle -> assertThat(candle.timestamp()).isEqualTo(day(asOf())));

        ChartShareService.Shared unknownRange = shares.find(token(shares.create(owner, new ChartShareService.CreateRequest(30,
                null, null, null, "1", null, List.of(new ChartShareService.SlotRequest("stock", symbol, "1d", null, List.of()))))))
                .orElseThrow();
        assertThat(shares.candles(unknownRange, 0).candles()).hasSize(ChartShareService.DEFAULT_WINDOW_BARS);
    }

    @Test
    void copyingGivesTheViewerNewDrawingIdsAndANamedIndicatorSet() {
        long owner = user("Copied");
        long viewer = user("Viewer");
        String symbol = listed();
        layout(owner, "stock", "{\"indicators\":[{\"id\":\"rsi-1\",\"type\":\"RSI\",\"inputs\":{\"period\":14}}]}");
        state.saveDrawing(owner, symbol, "line", "{\"id\":\"line\",\"type\":\"horizontalLine\",\"pane\":\"rsi-1\"}", null);
        ChartShareService.Shared share = shares.find(token(shares.create(owner, request(symbol, List.of("line"))))).orElseThrow();
        String sharedId = share.snapshot().path("slots").get(0).path("drawings").get(0).path("id").asString();

        ChartShareService.Copied first = shares.copy(share, viewer);
        assertThat(first.drawings()).isEqualTo(1);
        assertThat(first.templates()).containsExactly("Breakout (shared)");
        ChartShareService.Copied second = shares.copy(share, viewer);
        assertThat(second.templates()).containsExactly("Breakout (shared) 2");

        List<ChartStateService.StoredDrawing> copied = state.drawings(viewer, symbol);
        assertThat(copied).hasSize(2).allSatisfy(drawing -> {
            assertThat(drawing.id()).isNotIn("line", sharedId);
            assertThat(drawing.payload().path("id").asString()).isEqualTo(drawing.id());
            assertThat(drawing.payload().path("pane").asString()).isEqualTo("rsi-1");
        });
        assertThat(state.drawings(owner, symbol)).extracting(ChartStateService.StoredDrawing::id).containsExactly("line");
        assertThat(state.templates(viewer, "INDICATOR_SET", "stock")).extracting(ChartStateService.StoredTemplate::name)
                .containsExactlyInAnyOrder("Breakout (shared)", "Breakout (shared) 2")
                .allSatisfy(name -> assertThat(name.length()).isLessThanOrEqualTo(80));

        LocaleContextHolder.setLocale(AppLanguage.PL.locale());
        assertThat(ChartShareService.templateName("x".repeat(100), Set.of()))
                .endsWith(" (udostępniony)").hasSizeLessThanOrEqualTo(80 - 3);
        assertThat(ChartShareService.templateName("AAPL", Set.of("AAPL (udostępniony)", "AAPL (udostępniony) 2")))
                .isEqualTo("AAPL (udostępniony) 3");
    }

    @Test
    void anIndicatorSetOverTheTemplateLimitIsNotCopiedAtAll() {
        long owner = user("Heavy");
        long viewer = user("Light");
        String symbol = listed();
        StringBuilder configs = new StringBuilder();
        for (int index = 0; index < 30; index++) {
            if (index > 0) configs.append(',');
            configs.append("{\"id\":\"sma-").append(index).append("\",\"type\":\"SMA\",\"inputs\":{\"period\":")
                    .append(index + 2).append("},\"label\":\"").append("z".repeat(600)).append("\"}");
        }
        layout(owner, "stock", "{\"indicators\":[" + configs + "]}");
        state.saveDrawing(owner, symbol, "line", "{\"id\":\"line\",\"type\":\"horizontalLine\"}", null);
        ChartShareService.Shared share = shares.find(token(shares.create(owner, request(symbol, List.of("line"))))).orElseThrow();

        assertThatThrownBy(() -> shares.copy(share, viewer)).hasMessage("This indicator set is too large to copy.");
        assertThat(state.drawings(viewer, symbol)).isEmpty();
    }

    @Test
    void viewsAreCountedOncePerAccountAnHourAndAddedEveryMinute() {
        long owner = user("Counted");
        ChartShareService.Created created = shares.create(owner, request(listed(), List.of()));
        views.viewed(created.id(), 1L);
        views.viewed(created.id(), 1L);
        views.viewed(created.id(), 2L);
        views.flush();
        views.flush();
        Map<String, Object> row = jdbc.queryForMap("select view_count, last_viewed_at from chart_shares where id = ?", created.id());
        assertThat(row.get("view_count")).isEqualTo(2);
        assertThat(row.get("last_viewed_at")).isNotNull();
        assertThat(shares.list(owner).getFirst().viewCount()).isEqualTo(2);
    }

    @Test
    void linksThatEndedMoreThanNinetyDaysAgoAreDeleted() {
        long owner = user("Cleanup");
        String symbol = listed();
        UUID oldRevoked = shares.create(owner, request(symbol, List.of())).id();
        UUID recentRevoked = shares.create(owner, request(symbol, List.of())).id();
        UUID oldExpired = shares.create(owner, request(symbol, List.of())).id();
        UUID active = shares.create(owner, request(symbol, List.of())).id();
        jdbc.update("update chart_shares set revoked_at = current_timestamp - interval '91 days' where id = ?", oldRevoked);
        jdbc.update("update chart_shares set revoked_at = current_timestamp - interval '89 days' where id = ?", recentRevoked);
        jdbc.update("update chart_shares set expires_at = current_timestamp - interval '91 days' where id = ?", oldExpired);

        shares.removeOldShares();
        assertThat(shares.removeOldShares()).isZero();
        assertThat(shares.list(owner)).extracting(ChartShareService.Listed::id).containsExactlyInAnyOrder(recentRevoked, active);
    }
}
