package org.example.stockwatch247.service;

import org.example.stockwatch247.controller.ChartController;
import org.example.stockwatch247.controller.ReplayController;
import org.example.stockwatch247.service.ChartTechnicalIndicatorService.IndicatorBatchRequest;
import org.example.stockwatch247.service.ChartTechnicalIndicatorService.IndicatorConfiguration;
import org.example.stockwatch247.service.chartindicator.ChartIndicatorCatalog;
import org.example.stockwatch247.service.chartindicator.IndicatorDefinition;
import org.example.stockwatch247.service.chartindicator.IndicatorDefinition.InputKind;
import org.example.stockwatch247.service.chartindicator.MarketCalendar;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Plan R2: a chart standing on replay day D answers exactly what the live chart answered at the start of D+1. Every
 * response with {@code asOf=D} on the full history must equal the live response (no {@code asOf}) on a twin history
 * that ends at D, with the twin's completion clock at D+1:
 * <ul>
 *     <li>the twin keeps daily bars up to D; the chart's own interval keeps only its periods complete by then
 *     ({@code timestamp < cutoff(interval, D)}); a higher timeframe also has the period in progress, built from the daily
 *     bars up to D, as a provider would have returned it at D+1;</li>
 *     <li>a split is in the twin only once its first post-split bar is (R25);</li>
 *     <li>no provider is called, by either side (R13);</li>
 *     <li>each bar a {@code reveal} returns carries the values the twin standing on that bar's last day shows.</li>
 * </ul>
 * Bars after D carry a 999,999 canary close, which no as-of response may show. With
 * {@code -Dreplay.fixtures.record=true} the test rewrites {@code replay-fixtures/as-of-twins.json}, the recorded replay
 * responses the replay client's node tests serve; otherwise it checks that file still matches.
 */
@SpringBootTest(properties = {"alerts.schedule.enabled=false", "alerts.email.enabled=false", "charts.replay.enabled=true",
        "charts.replay.job-starts-per-minute=1000"})
@AutoConfigureMockMvc
@Import(AsOfTwinIntegrationTest.TwinClock.class)
class AsOfTwinIntegrationTest {
    private static final String CHART = "RPLA";
    private static final String OTHER = "RPLB";
    private static final List<String> SYMBOLS = List.of(CHART, OTHER);
    private static final List<String> INTERVALS = List.of("1d", "1wk", "1mo");
    /** A Wednesday (week and month forming), a Friday (week complete) and a leap-day month end on a Thursday. */
    private static final List<LocalDate> DAYS = List.of(
            LocalDate.of(2024, 3, 13), LocalDate.of(2024, 3, 15), LocalDate.of(2024, 2, 29));
    private static final LocalDate FIRST = LocalDate.of(2018, 7, 2);
    private static final LocalDate LAST = LocalDate.of(2024, 6, 28);
    private static final double CANARY = 999_999;
    private static final ZoneId COMPLETION_ZONE = ZoneId.of("Europe/Brussels");
    private static final boolean RECORD = Boolean.getBoolean("replay.fixtures.record");
    private static final Path RECORDING = Path.of("src", "test", "resources", "replay-fixtures", "as-of-twins.json");
    private static final SettableClock CLOCK = new SettableClock();
    private static final Map<String, List<Bar>> DAILY = Map.of(
            CHART, daily(0x5EED_0001L, 100), OTHER, daily(0x5EED_0002L, 250));

    @TestConfiguration
    static class TwinClock {
        /** The live side's completion rule reads this clock: the twin stands at the start of D+1. */
        @Bean
        @Primary
        CandleCompletionService twinCandleCompletion() {
            return new CandleCompletionService(COMPLETION_ZONE.getId(), CLOCK);
        }
    }

    @MockitoBean
    private TwelveDataService twelveData;
    @MockitoBean
    private YahooFinanceService yahoo;
    @Autowired
    private ChartController charts;
    @Autowired
    private ReplayController replay;
    @Autowired
    private org.example.stockwatch247.controller.HistoricalCandlestickController candlesticks;
    @Autowired
    private org.example.stockwatch247.controller.ElliottWaveHierarchyController hierarchy;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private JsonMapper json;
    @Autowired
    private MockMvc mvc;
    @Autowired
    private org.example.stockwatch247.repository.UserRepository users;

    record Bar(long timestamp, double open, double high, double low, double close, long volume) { }

    record Split(String interval, LocalDate lastOldBar, int numerator, int denominator) { }

    /** One split long before the replay days and one whose first post-split bar lands right after the first of them. */
    private static final List<Split> SPLITS = List.of(
            new Split("1d", LocalDate.of(2022, 6, 3), 4, 1), new Split("1d", LocalDate.of(2024, 3, 13), 2, 1),
            new Split("1wk", LocalDate.of(2022, 5, 30), 4, 1), new Split("1wk", LocalDate.of(2024, 3, 4), 2, 1),
            new Split("1mo", LocalDate.of(2022, 5, 1), 4, 1), new Split("1mo", LocalDate.of(2024, 2, 1), 2, 1));

    @BeforeEach
    void freshProviderState() {
        CLOCK.at(null);
        for (String symbol : SYMBOLS) {
            for (String interval : INTERVALS) {
                // A provider refresh just succeeded and the history is complete: the live side reads storage only.
                jdbc.update("""
                        insert into market_data_sync_state (symbol, time_interval, last_success_at)
                        values (?, ?, current_timestamp + interval '1 day')
                        on conflict (symbol, time_interval) do update set last_success_at = excluded.last_success_at,
                            lease_owner = null, lease_until = null
                        """, symbol, interval);
                jdbc.update("""
                        insert into market_data_history_state (symbol, time_interval, oldest_timestamp, end_reached)
                        values (?, ?, 0, true) on conflict (symbol, time_interval) do update set end_reached = true
                        """, symbol, interval);
            }
        }
    }

    @AfterEach
    void noProviderWasCalled() {
        CLOCK.at(null);
        verifyNoInteractions(twelveData, yahoo);
    }

    @Test
    void asOfResponsesEqualTheLiveResponsesOfTheirTwins() {
        List<String> differences = new ArrayList<>();
        for (LocalDate day : DAYS) {
            load(full(day), SPLITS);
            Map<String, Map<String, JsonNode>> asOf = new LinkedHashMap<>();
            for (String interval : INTERVALS) {
                Map<String, JsonNode> responses = responses(interval, day, day.toString());
                assertNoCanary(responses, day + " " + interval);
                if (interval.equals("1d")) {
                    // The comparison means something only if the catalog really computed: most types draw values.
                    long drawn = responses.entrySet().stream().filter(entry -> entry.getKey().startsWith("indicators:"))
                            .flatMap(entry -> entry.getValue().path("indicators").valueStream())
                            .filter(indicator -> indicator.path("error").isMissingNode()
                                    && (indicator.path("series").valueStream().anyMatch(series -> !series.path("points").isEmpty())
                                    || !indicator.path("markers").isEmpty() || !indicator.path("shapes").isEmpty()))
                            .count();
                    assertThat(drawn).as(day + " indicators with values").isGreaterThanOrEqualTo(100);
                }
                asOf.put(interval, responses);
                // The batched replay recalculation answers what chart-indicators does as of the same day.
                var batch = indicatorBatch(interval);
                var slots = replay.indicators(new ReplayController.IndicatorsRequest(day.toString(), List.of(
                        new ReplayController.IndicatorSlotRequest(CHART, interval, null, null, null, null, batch))));
                assertThat(tree(slots.slots().getFirst())).as(day + " " + interval + " replay/indicators")
                        .isEqualTo(responses.get("indicators:extra"));
            }
            for (String interval : INTERVALS) {
                load(twin(day, interval), twinSplits(day, interval));
                CLOCK.at(day.plusDays(1).atStartOfDay(COMPLETION_ZONE).toInstant());
                Map<String, JsonNode> live = responses(interval, day, null);
                CLOCK.at(null);
                asOf.get(interval).forEach((call, response) -> {
                    String difference = difference(response, live.get(call), "", 0);
                    if (difference != null) differences.add(day + " " + interval + " " + call + ": " + difference);
                });
            }
        }
        assertThat(differences).as("as-of responses that differ from their twins").isEmpty();
    }

    /**
     * The signal overlays (plan §8 rows 11, 12, 14 and 15): each pattern range as of D, once its replay job has stored
     * it, equals the live range on the twin, for the two chunks the chart shows last; the Elliott hierarchy too.
     */
    @Test
    void patternRangesAndTheHierarchyEqualTheirTwins() throws Exception {
        java.security.Principal principal = patternAccount();
        List<String> differences = new ArrayList<>();
        Map<String, Integer> found = new TreeMap<>();
        for (LocalDate day : DAYS) {
            load(full(day), SPLITS);
            Map<String, Map<String, JsonNode>> asOf = new LinkedHashMap<>();
            for (String interval : INTERVALS) {
                Map<String, JsonNode> responses = patternResponses(interval, day, day.toString(), principal);
                assertNoCanaryPrice(responses, day + " " + interval);
                responses.values().forEach(response -> List.of("signals", "structures", "candidates", "formations")
                        .forEach(field -> found.merge(field, response.path(field).size(), Integer::sum)));
                asOf.put(interval, responses);
            }
            JsonNode hierarchyAsOf = settled(() -> hierarchy.hierarchyAsOf(CHART, day.toString(), principal));
            for (String interval : INTERVALS) {
                load(twin(day, interval), twinSplits(day, interval));
                CLOCK.at(day.plusDays(1).atStartOfDay(COMPLETION_ZONE).toInstant());
                Map<String, JsonNode> live = patternResponses(interval, day, null, principal);
                if (interval.equals("1d")) {
                    String difference = difference(hierarchyAsOf, tree(hierarchy.hierarchy(CHART, null, principal)), "", 0);
                    if (difference != null) differences.add(day + " hierarchy: " + difference);
                }
                CLOCK.at(null);
                asOf.get(interval).forEach((call, response) -> {
                    String difference = difference(response, live.get(call), "", 0);
                    if (difference != null) differences.add(day + " " + interval + " " + call + ": " + difference);
                });
            }
        }
        // The comparison means something only if the scans found patterns as of the days.
        assertThat(found.get("signals")).as("candlestick signals " + found).isPositive();
        assertThat(found.get("structures") + found.get("candidates")).as("Elliott structures and candidates " + found).isPositive();
        assertThat(differences).as("as-of pattern ranges that differ from their twins").isEmpty();
    }

    /** The four pattern ranges of one interval, over the two aligned chunks that end at the replay day. */
    private Map<String, JsonNode> patternResponses(String interval, LocalDate day, String asOf,
                                                   java.security.Principal principal) throws Exception {
        long span = switch (interval) { case "1wk" -> 448L; case "1mo" -> 992L; default -> 128L; } * 86_400L;
        long last = barsBefore(interval, day, 1);
        Map<String, JsonNode> responses = new LinkedHashMap<>();
        for (long start = Math.floorDiv(last, span) * span - span; start <= last; start += span) {
            long from = Math.max(1, start);
            long to = start + span - 1;
            String chunk = ":" + from;
            if (asOf == null) {
                responses.put("candles" + chunk, tree(candlesticks.historicalCandlestickRange(CHART, interval, from, to, principal).getBody()));
                responses.put("waves" + chunk, tree(charts.getElliottRange(CHART, interval, from, to, principal)));
                responses.put("candidates" + chunk, tree(charts.getElliottCandidateRange(CHART, interval, from, to, principal)));
                responses.put("harmonics" + chunk, tree(charts.getHarmonicRange(CHART, interval, from, to, principal)));
            } else {
                responses.put("candles" + chunk, settled(() -> candlesticks.historicalCandlestickRangeAsOf(CHART, interval, from, to, asOf, principal)));
                responses.put("waves" + chunk, settled(() -> charts.getElliottRangeAsOf(CHART, interval, from, to, asOf, principal)));
                responses.put("candidates" + chunk, settled(() -> charts.getElliottCandidateRangeAsOf(CHART, interval, from, to, asOf, principal)));
                responses.put("harmonics" + chunk, settled(() -> charts.getHarmonicRangeAsOf(CHART, interval, from, to, asOf, principal)));
            }
        }
        return responses;
    }

    /** Asks again, as the client does every 2 s, until the replay job has stored its result. */
    private JsonNode settled(java.util.function.Supplier<org.springframework.http.ResponseEntity<Object>> call) throws Exception {
        long deadline = System.nanoTime() + java.time.Duration.ofMinutes(3).toNanos();
        while (true) {
            var response = call.get();
            if (response.getStatusCode().value() == 200) return tree(response.getBody());
            assertThat(response.getStatusCode().value()).isEqualTo(202);
            assertThat(tree(response.getBody()).path("status").asString()).isEqualTo("ANALYSING");
            if (System.nanoTime() > deadline) throw new AssertionError("The replay job never finished.");
            Thread.sleep(50);
        }
    }

    private java.security.Principal patternAccount() {
        var account = new org.example.stockwatch247.model.User();
        account.setEmail("replay-patterns-" + java.util.UUID.randomUUID().toString().substring(0, 8) + "@example.com");
        account.setFirstName("Replay");
        account.setLastName("Patterns");
        account.setPasswordHash("test-only-password-hash");
        account.setVerified(true);
        String email = users.saveAndFlush(account).getEmail();
        return () -> email;
    }

    /** No price in a pattern (entries, targets, stops, pivots, levels) comes from the canary bar after the cut. */
    private static void assertNoCanaryPrice(Map<String, JsonNode> responses, String label) {
        responses.forEach((call, response) -> assertPricesBelowCanary(response, label + " " + call, ""));
    }

    private static void assertPricesBelowCanary(JsonNode node, String label, String name) {
        if (node.isObject()) {
            for (var entry : node.properties()) assertPricesBelowCanary(entry.getValue(), label, entry.getKey());
        } else if (node.isArray()) {
            for (JsonNode item : node) assertPricesBelowCanary(item, label, name);
        } else if (node.isNumber() && java.util.regex.Pattern.compile("(?i).*(price|target|stop|entry|level).*")
                .matcher(name).matches()) {
            assertThat(node.asDouble()).as(label + " " + name).isLessThan(CANARY / 10);
        }
    }

    @Test
    void splitsShowOnlyOnceTheirFirstPostSplitBarIsBeforeTheCut() {
        load(full(null), SPLITS);
        long oldSplit = timestamp(LocalDate.of(2022, 6, 3));
        long newSplit = timestamp(LocalDate.of(2024, 3, 13));
        // On the day of its last old-basis bar the split is not knowable yet; the next trading day it is.
        assertThat(charts.getSplits(CHART, "1d", "2024-03-13")).extracting(CorporateActionService.SplitView::lastTimestamp)
                .containsExactly(oldSplit);
        assertThat(charts.getSplits(CHART, "1d", "2024-03-14")).extracting(CorporateActionService.SplitView::lastTimestamp)
                .containsExactly(oldSplit, newSplit);
        assertThat(charts.getSplits(CHART, "1wk", "2024-03-15")).hasSize(2);
        assertThat(charts.getSplits(CHART, "1wk", "2024-03-14")).hasSize(1);
    }

    @Test
    void revealedBarsCarryTheValuesOfTheTwinStandingOnEachBar() {
        LocalDate day = DAYS.getFirst();
        Map<String, LocalDate> until = Map.of("1d", day.plusDays(14), "1wk", day.plusDays(28));
        List<String> differences = new ArrayList<>();
        for (String interval : List.of("1d", "1wk")) {
            load(full(null), SPLITS);
            List<IndicatorConfiguration> batch = indicatorBatch(interval);
            var response = replay.reveal(new ReplayController.RevealRequest(day.toString(), until.get(interval).toString(),
                    List.of(new ReplayController.RevealSlotRequest(CHART, interval, batch))));
            var slot = response.slots().getFirst();
            assertThat(slot.truncated()).isFalse();
            assertThat(slot.bars()).hasSizeGreaterThanOrEqualTo(interval.equals("1d") ? 10 : 4);
            // The reveal reaches the last day whose bar is complete: a Wednesday for daily bars, the Sunday before for weekly.
            assertThat(slot.through()).isEqualTo(interval.equals("1d") ? "2024-03-27" : "2024-04-07");
            assertThat(slot.nonCausal()).contains("fractals").doesNotContain("rsi", "rsiSmooth", "ratio", "higher");
            assertThat(slot.indicators()).extracting(ReplayService.RevealedIndicator::id).contains("rsi", "rsiSmooth", "ratio", "higher");
            for (var bar : slot.bars()) {
                LocalDate standing = ReplayService.periodEnd(bar.timestamp(), interval);
                load(twin(standing, interval), twinSplits(standing, interval));
                CLOCK.at(standing.plusDays(1).atStartOfDay(COMPLETION_ZONE).toInstant());
                var twinCandles = charts.getHistoricalCandles(CHART, interval, null, 1, null, null);
                var twinIndicators = charts.getChartIndicators(CHART, interval, new IndicatorBatchRequest(null, null, batch));
                CLOCK.at(null);
                String label = interval + " bar " + MarketCalendar.date(bar.timestamp());
                assertThat(tree(bar)).as(label).isEqualTo(tree(twinCandles.candles().getLast()));
                for (var revealed : slot.indicators()) {
                    var twin = twinIndicators.indicators().stream().filter(view -> view.id().equals(revealed.id())).findFirst().orElseThrow();
                    for (var series : revealed.series()) {
                        JsonNode atBar = tree(series.points().stream().filter(point -> point.timestamp() == bar.timestamp()).toList());
                        JsonNode twinAtBar = tree(twin.series().stream().filter(other -> other.key().equals(series.key()))
                                .flatMap(other -> other.points().stream()).filter(point -> point.timestamp() == bar.timestamp()).toList());
                        String difference = difference(atBar, twinAtBar, "", 0);
                        if (difference != null) differences.add(label + " " + revealed.id() + "." + series.key() + ": " + difference);
                    }
                    JsonNode markers = tree(revealed.markers().stream().filter(marker -> marker.timestamp() == bar.timestamp()).toList());
                    JsonNode twinMarkers = tree(twin.markers().stream().filter(marker -> marker.timestamp() == bar.timestamp()).toList());
                    String difference = difference(markers, twinMarkers, "", 0);
                    if (difference != null) differences.add(label + " " + revealed.id() + " markers: " + difference);
                }
            }
        }
        assertThat(differences).as("revealed values that differ from their twins").isEmpty();
    }

    @Test
    void aLongRevealStopsAtSixtyBarsAndSaysHowFarItReached() {
        load(full(null), SPLITS);
        var slot = replay.reveal(new ReplayController.RevealRequest("2023-06-01", "2024-03-13",
                List.of(new ReplayController.RevealSlotRequest(CHART, "1d", List.of(rsi()))))).slots().getFirst();
        assertThat(slot.bars()).hasSize(ReplayService.MAX_REVEAL_BARS);
        assertThat(slot.truncated()).isTrue();
        assertThat(slot.through()).isEqualTo(MarketCalendar.date(slot.bars().getLast().timestamp()).toString());
        assertThat(slot.indicators().getFirst().series().getFirst().points()).hasSize(ReplayService.MAX_REVEAL_BARS);
    }

    @Test
    void theReplayApiAnswersOverHttp() throws Exception {
        load(full(DAYS.getFirst()), SPLITS);
        var account = new org.example.stockwatch247.model.User();
        account.setEmail("replay-http-" + java.util.UUID.randomUUID().toString().substring(0, 8) + "@example.com");
        account.setFirstName("Replay");
        account.setLastName("Http");
        account.setPasswordHash("test-only-password-hash");
        account.setVerified(true);
        var user = users.saveAndFlush(account);
        org.springframework.test.web.servlet.request.RequestPostProcessor signedIn = request -> {
            request.getSession().setAttribute(org.example.stockwatch247.security.AccountSession.SECURITY_VERSION, user.getSecurityVersion());
            return org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors
                    .user(user.getEmail()).postProcessRequest(request);
        };
        long lastBar = timestamp(DAYS.getFirst());
        mvc.perform(get("/api/stocks/" + CHART + "/candles").param("interval", "1d").param("limit", "3")
                        .param("asOf", "2024-03-13").with(signedIn))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.candles.length()").value(3))
                .andExpect(jsonPath("$.candles[2].timestamp").value(lastBar))
                .andExpect(jsonPath("$.source").value("CACHE"));
        mvc.perform(post("/api/stocks/" + CHART + "/chart-indicators").param("interval", "1d").with(signedIn).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON).content("""
                                {"indicators": [{"id": "rsi", "type": "RSI", "parameters": {}},
                                                {"id": "fractals", "type": "WILLIAMS_FRACTALS", "parameters": {}}],
                                 "asOf": "2024-03-13"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.indicators[0].causal").value(true))
                .andExpect(jsonPath("$.indicators[1].causal").value(false))
                .andExpect(jsonPath("$.indicators[0].series[0].points[-1].timestamp").value(lastBar));
        mvc.perform(post("/api/replay/reveal").with(signedIn).with(csrf()).contentType(MediaType.APPLICATION_JSON).content("""
                        {"asOf": "2024-03-13", "until": "2024-03-15",
                         "slots": [{"symbol": "%s", "interval": "1d", "indicators": [{"id": "rsi", "type": "RSI", "parameters": {}}]}]}
                        """.formatted(CHART)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.slots[0].bars.length()").value(2))
                .andExpect(jsonPath("$.slots[0].indicators[0].series[0].points.length()").value(2))
                .andExpect(jsonPath("$.slots[0].through").value("2024-03-15"));
        mvc.perform(post("/api/replay/indicators").with(signedIn).with(csrf()).contentType(MediaType.APPLICATION_JSON).content("""
                        {"asOf": "2024-03-13", "slots": [{"symbol": "%s", "interval": "1wk",
                          "indicators": [{"id": "rsi", "type": "RSI", "parameters": {}}]}]}
                        """.formatted(CHART)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.slots[0].indicators[0].series[0].points[-1].timestamp").value(timestamp(LocalDate.of(2024, 3, 4))));
        // A day outside the stored history names the range; other bad inputs are plain 400s.
        mvc.perform(get("/api/stocks/" + CHART + "/candles").param("interval", "1d").param("asOf", "2018-06-29").with(signedIn))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value(org.hamcrest.Matchers.startsWith("Choose a replay date between 2018-07-02 and ")));
        mvc.perform(get("/api/stocks/" + CHART + "/candles").param("interval", "15min").param("asOf", "2024-03-13").with(signedIn))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("Daily, weekly or monthly candles only."));
        mvc.perform(post("/api/replay/reveal").with(signedIn).with(csrf()).contentType(MediaType.APPLICATION_JSON).content("""
                        {"asOf": "2024-03-13", "until": "2024-03-15", "slots": [
                          {"symbol": "A", "interval": "1d"}, {"symbol": "B", "interval": "1d"},
                          {"symbol": "C", "interval": "1d"}, {"symbol": "D", "interval": "1d"}]}
                        """))
                .andExpect(status().isBadRequest());
        mvc.perform(post("/api/replay/reveal").contentType(MediaType.APPLICATION_JSON).content("{}").with(csrf()))
                .andExpect(status().is3xxRedirection());
        users.delete(user);
    }

    /** The recorded replay responses the replay client's node tests serve. */
    @Test
    void recordedReplayResponsesStillMatch() throws Exception {
        LocalDate day = DAYS.getFirst();
        ArrayNode exchanges = json.createArrayNode();
        load(full(day), SPLITS);
        for (String interval : List.of("1d", "1wk")) {
            String query = "?interval=" + interval + "&limit=50&asOf=" + day;
            exchange(exchanges, "GET", "/api/stocks/" + CHART + "/candles" + query, null,
                    charts.getHistoricalCandles(CHART, interval, null, 50, day.toString(), null));
            exchange(exchanges, "GET", "/api/stocks/" + CHART + "/splits?interval=" + interval + "&asOf=" + day, null,
                    charts.getSplits(CHART, interval, day.toString()));
            long from = barsBefore(interval, day, 40);
            var request = new IndicatorBatchRequest(from, null, null, null, recordedIndicators(interval), day.toString());
            exchange(exchanges, "POST", "/api/stocks/" + CHART + "/chart-indicators?interval=" + interval, request,
                    charts.getChartIndicators(CHART, interval, request));
            var batch = new ReplayController.IndicatorsRequest(day.toString(), List.of(new ReplayController.IndicatorSlotRequest(
                    CHART, interval, from, null, null, null, recordedIndicators(interval))));
            exchange(exchanges, "POST", "/api/replay/indicators", batch, replay.indicators(batch));
        }
        load(full(null), SPLITS);
        for (String interval : List.of("1d", "1wk")) {
            var reveal = new ReplayController.RevealRequest(day.toString(),
                    day.plusDays(interval.equals("1d") ? 14 : 28).toString(),
                    List.of(new ReplayController.RevealSlotRequest(CHART, interval, recordedIndicators(interval))));
            exchange(exchanges, "POST", "/api/replay/reveal", reveal, replay.reveal(reveal));
        }
        if (RECORD) {
            StringBuilder document = new StringBuilder("{\n  \"description\": ")
                    .append(json.writeValueAsString("Replay responses recorded by AsOfTwinIntegrationTest "
                            + "(-Dreplay.fixtures.record=true) on its synthetic " + CHART + " and " + OTHER
                            + " histories, for the replay client's node tests. Rerecord them after an intended change."))
                    .append(",\n  \"exchanges\": [\n");
            for (int index = 0; index < exchanges.size(); index++) {
                document.append("    ").append(json.writeValueAsString(exchanges.get(index)))
                        .append(index + 1 < exchanges.size() ? ",\n" : "\n");
            }
            document.append("  ]\n}\n");
            Files.writeString(RECORDING, document.toString(), StandardCharsets.UTF_8);
            return;
        }
        JsonNode committed = json.readTree(Files.readString(RECORDING, StandardCharsets.UTF_8)).path("exchanges");
        assertThat(committed.size()).as("recorded exchanges (rerecord with -Dreplay.fixtures.record=true)")
                .isEqualTo(exchanges.size());
        for (int index = 0; index < exchanges.size(); index++) {
            JsonNode expected = committed.get(index);
            JsonNode actual = exchanges.get(index);
            assertThat(difference(expected, actual, "", 1e-9))
                    .as(actual.path("method").asString() + " " + actual.path("url").asString()
                            + " no longer matches its recording (rerecord with -Dreplay.fixtures.record=true)")
                    .isNull();
        }
    }

    // ---- the calls compared ----

    /** Every as-of (or, with {@code asOf} null, live) response of one chart interval, keyed by call. */
    private Map<String, JsonNode> responses(String interval, LocalDate day, String asOf) {
        Map<String, JsonNode> responses = new LinkedHashMap<>();
        // Every page, newest first, as the chart pages back.
        Long before = null;
        for (int page = 0; page < 200; page++) {
            var response = charts.getHistoricalCandles(CHART, interval, before, 50, asOf, null);
            responses.put("candles:" + page, tree(response));
            if (!response.hasMore()) break;
            before = response.nextCursor();
        }
        responses.put("candles:1000", tree(charts.getHistoricalCandles(CHART, interval, null, 1000, asOf, null)));
        responses.put("splits", tree(charts.getSplits(CHART, interval, asOf)));
        // The whole catalog with defaults over a range, with a visible window for the range-dependent types...
        List<IndicatorConfiguration> catalog = catalogConfigurations();
        long from = barsBefore(interval, day, 150);
        long visibleFrom = barsBefore(interval, day, 60);
        long visibleTo = barsBefore(interval, day, 1);
        for (int start = 0; start < catalog.size(); start += 30) {
            var request = new IndicatorBatchRequest(from, null, visibleFrom, visibleTo,
                    catalog.subList(start, Math.min(catalog.size(), start + 30)), asOf);
            responses.put("indicators:catalog:" + start, tree(charts.getChartIndicators(CHART, interval, request)));
        }
        // ...and the higher-timeframe, compared-symbol and indicator-on-indicator configurations over all bars.
        responses.put("indicators:extra", tree(charts.getChartIndicators(CHART, interval,
                new IndicatorBatchRequest(null, null, null, null, indicatorBatch(interval), asOf))));
        return responses;
    }

    private static List<IndicatorConfiguration> catalogConfigurations() {
        List<IndicatorConfiguration> configurations = new ArrayList<>();
        for (IndicatorDefinition definition : new ChartIndicatorCatalog().all()) {
            Map<String, Object> parameters = new HashMap<>();
            for (var input : definition.inputs()) {
                if (input.kind() == InputKind.SYMBOL) parameters.put(input.key(), OTHER);
            }
            configurations.add(new IndicatorConfiguration(definition.type().toLowerCase(Locale.ROOT), definition.type(), parameters));
        }
        return configurations;
    }

    private static IndicatorConfiguration rsi() {
        return new IndicatorConfiguration("rsi", "RSI", Map.of());
    }

    /** Causal and non-causal configurations, each kind of input the replay treats specially. */
    private static List<IndicatorConfiguration> indicatorBatch(String interval) {
        List<IndicatorConfiguration> batch = new ArrayList<>(List.of(rsi(),
                new IndicatorConfiguration("rsiSmooth", "SMA", Map.of("period", 5, "source", "ind:rsi:value")),
                new IndicatorConfiguration("macd", "MACD", Map.of()),
                new IndicatorConfiguration("macdSignalEma", "EMA", Map.of("period", 3, "source", "ind:macd:signal")),
                new IndicatorConfiguration("ratio", "RATIO", Map.of("symbol", OTHER)),
                new IndicatorConfiguration("correlation", "CORRELATION_COEFFICIENT", Map.of("symbol", OTHER)),
                new IndicatorConfiguration("compare", "COMPARE", Map.of("symbol", OTHER)),
                new IndicatorConfiguration("fractals", "WILLIAMS_FRACTALS", Map.of()),
                new IndicatorConfiguration("pivots", "PIVOT_POINTS_HL", Map.of()),
                new IndicatorConfiguration("forward", "SMA", Map.of("period", 10, "offset", 5))));
        switch (interval) {
            case "1d" -> batch.addAll(List.of(
                    new IndicatorConfiguration("higher", "SMA", Map.of("period", 10, "timeframe", "1wk")),
                    new IndicatorConfiguration("higherRsi", "RSI", Map.of("timeframe", "1mo")),
                    new IndicatorConfiguration("higherMacd", "MACD", Map.of("timeframe", "1wk")),
                    new IndicatorConfiguration("higherBands", "BOLLINGER", Map.of("timeframe", "1mo"))));
            case "1wk" -> batch.addAll(List.of(
                    new IndicatorConfiguration("higher", "SMA", Map.of("period", 10, "timeframe", "1mo")),
                    new IndicatorConfiguration("higherRsi", "RSI", Map.of("timeframe", "1mo"))));
            default -> batch.add(new IndicatorConfiguration("higher", "SMA", Map.of("period", 10)));
        }
        return batch;
    }

    private static List<IndicatorConfiguration> recordedIndicators(String interval) {
        return indicatorBatch(interval).stream()
                .filter(configuration -> Set.of("rsi", "rsiSmooth", "ratio", "fractals", "higher").contains(configuration.id()))
                .toList();
    }

    private void exchange(ArrayNode exchanges, String method, String url, Object request, Object response) {
        ObjectNode exchange = exchanges.addObject();
        exchange.put("method", method);
        exchange.put("url", url);
        if (request != null) exchange.set("request", tree(request));
        exchange.set("response", tree(response));
    }

    private JsonNode tree(Object value) {
        return json.valueToTree(value);
    }

    /** No as-of response shows the canary: no candle past the cut, no price-scale value built from one. */
    private static void assertNoCanary(Map<String, JsonNode> responses, String label) {
        responses.forEach((call, response) -> {
            if (call.startsWith("candles:")) {
                for (JsonNode candle : response.path("candles")) {
                    assertThat(candle.path("closePrice").asDouble()).as(label + " " + call).isLessThan(CANARY);
                    assertThat(candle.path("highPrice").asDouble()).as(label + " " + call).isLessThan(CANARY);
                }
            } else if (call.startsWith("indicators:")) {
                for (JsonNode indicator : response.path("indicators")) {
                    if (!"PRICE".equals(indicator.path("placement").asString())) continue;
                    for (JsonNode series : indicator.path("series")) {
                        for (JsonNode point : series.path("points")) {
                            assertThat(point.path("value").asDouble()).as(label + " " + call + " " + indicator.path("id").asString())
                                    .isLessThan(CANARY / 10);
                        }
                    }
                }
            }
        });
    }

    /** The first difference between two JSON documents; numbers may differ by {@code tolerance} (relative). */
    private static String difference(JsonNode expected, JsonNode actual, String path, double tolerance) {
        if (expected == null || actual == null) return expected == actual ? null : path + ": " + expected + " vs " + actual;
        if (expected.isNumber() && actual.isNumber()) {
            if (expected.isIntegralNumber() && actual.isIntegralNumber()) {
                return expected.longValue() == actual.longValue() ? null : path + ": " + expected + " vs " + actual;
            }
            double left = expected.doubleValue();
            double right = actual.doubleValue();
            boolean same = tolerance == 0 ? Double.compare(left, right) == 0
                    : Math.abs(left - right) <= tolerance * Math.max(1, Math.max(Math.abs(left), Math.abs(right)));
            return same ? null : path + ": " + expected + " vs " + actual;
        }
        if (expected.getNodeType() != actual.getNodeType()) return path + ": " + expected + " vs " + actual;
        if (expected.isArray()) {
            if (expected.size() != actual.size()) {
                return path + ": " + expected.size() + " items vs " + actual.size() + " " + summary(expected, actual);
            }
            for (int index = 0; index < expected.size(); index++) {
                String difference = difference(expected.get(index), actual.get(index), path + "[" + index + "]", tolerance);
                if (difference != null) return difference;
            }
            return null;
        }
        if (expected.isObject()) {
            // Field order is not compared: parameter maps have no fixed order between runs.
            Set<String> names = names(expected);
            if (!names.equals(names(actual))) return path + ": fields " + names + " vs " + names(actual);
            for (String name : names) {
                String label = path + "." + name + (expected.has("id") ? "(" + expected.path("id").asString() + ")" : "");
                String difference = difference(expected.get(name), actual.get(name), label, tolerance);
                if (difference != null) return difference;
            }
            return null;
        }
        return expected.equals(actual) ? null : path + ": " + expected + " vs " + actual;
    }

    private static Set<String> names(JsonNode node) {
        Set<String> names = new java.util.TreeSet<>();
        node.properties().forEach(entry -> names.add(entry.getKey()));
        return names;
    }

    private static String summary(JsonNode expected, JsonNode actual) {
        return "(first " + (expected.isEmpty() ? "-" : abbreviated(expected.get(0))) + " vs "
                + (actual.isEmpty() ? "-" : abbreviated(actual.get(0))) + ", last "
                + (expected.isEmpty() ? "-" : abbreviated(expected.get(expected.size() - 1))) + " vs "
                + (actual.isEmpty() ? "-" : abbreviated(actual.get(actual.size() - 1))) + ")";
    }

    private static String abbreviated(JsonNode node) {
        String text = node.toString();
        return text.length() > 160 ? text.substring(0, 160) + "…" : text;
    }

    // ---- the histories ----

    /** The full history; with {@code canaryAfter}, the first trading day after it closes at the canary. */
    private static Map<String, List<Bar>> full(LocalDate canaryAfter) {
        Map<String, List<Bar>> series = new LinkedHashMap<>();
        for (String symbol : SYMBOLS) {
            List<Bar> daily = new ArrayList<>(DAILY.get(symbol));
            if (canaryAfter != null) {
                long after = timestamp(canaryAfter);
                for (int index = 0; index < daily.size(); index++) {
                    Bar bar = daily.get(index);
                    if (bar.timestamp() > after) {
                        daily.set(index, new Bar(bar.timestamp(), bar.open(), CANARY, bar.low(), CANARY, bar.volume()));
                        break;
                    }
                }
            }
            for (String interval : INTERVALS) series.put(symbol + "|" + interval, aggregate(daily, interval));
        }
        return series;
    }

    /** The history as the live chart had it at the start of {@code day + 1}, for a chart of {@code chartInterval}. */
    private static Map<String, List<Bar>> twin(LocalDate day, String chartInterval) {
        long last = timestamp(day);
        Map<String, List<Bar>> series = new LinkedHashMap<>();
        for (String symbol : SYMBOLS) {
            List<Bar> daily = DAILY.get(symbol).stream().filter(bar -> bar.timestamp() <= last).toList();
            for (String interval : INTERVALS) {
                List<Bar> bars = aggregate(daily, interval);
                if (interval.equals(chartInterval)) {
                    long cut = CandleCompletionService.asOfCutoff(interval, day);
                    bars = bars.stream().filter(bar -> bar.timestamp() < cut).toList();
                }
                series.put(symbol + "|" + interval, bars);
            }
        }
        return series;
    }

    /** The splits a twin knows: those with a post-split bar in its series. */
    private static List<Split> twinSplits(LocalDate day, String chartInterval) {
        Map<String, List<Bar>> twin = twin(day, chartInterval);
        return SPLITS.stream().filter(split -> twin.get(CHART + "|" + split.interval()).stream()
                .anyMatch(bar -> bar.timestamp() > timestamp(split.lastOldBar()))).toList();
    }

    private void load(Map<String, List<Bar>> series, List<Split> splits) {
        jdbc.update("delete from candles where symbol in (?, ?)", CHART, OTHER);
        jdbc.update("delete from corporate_actions where symbol in (?, ?)", CHART, OTHER);
        List<Object[]> rows = new ArrayList<>();
        series.forEach((key, bars) -> {
            String[] parts = key.split("\\|");
            for (Bar bar : bars) {
                rows.add(new Object[]{parts[0], parts[1], bar.timestamp(), bar.open(), bar.high(), bar.low(), bar.close(), bar.volume()});
            }
        });
        jdbc.batchUpdate("""
                insert into candles (symbol, time_interval, timestamp, open_price, high_price, low_price, close_price, volume)
                values (?, ?, ?, ?, ?, ?, ?, ?)
                """, rows);
        for (Split split : splits) {
            jdbc.update("""
                    insert into corporate_actions (symbol, time_interval, cutoff_timestamp, factor, numerator, denominator)
                    values (?, ?, ?, ?, ?, ?)
                    """, CHART, split.interval(), timestamp(split.lastOldBar()),
                    (double) split.denominator() / split.numerator(), split.numerator(), split.denominator());
        }
    }

    /** The timestamp of the bar {@code count} bars before the cut of {@code day} (1 = the last complete bar). */
    private static long barsBefore(String interval, LocalDate day, int count) {
        long cut = CandleCompletionService.asOfCutoff(interval, day);
        List<Bar> complete = aggregate(DAILY.get(CHART), interval).stream().filter(bar -> bar.timestamp() < cut).toList();
        return complete.get(Math.max(0, complete.size() - count)).timestamp();
    }

    private static List<Bar> aggregate(List<Bar> daily, String interval) {
        if (interval.equals("1d")) return List.copyOf(daily);
        TreeMap<LocalDate, List<Bar>> periods = new TreeMap<>();
        for (Bar bar : daily) {
            LocalDate date = MarketCalendar.date(bar.timestamp());
            LocalDate start = interval.equals("1wk") ? date.with(DayOfWeek.MONDAY) : date.withDayOfMonth(1);
            periods.computeIfAbsent(start, key -> new ArrayList<>()).add(bar);
        }
        List<Bar> result = new ArrayList<>();
        periods.forEach((start, bars) -> result.add(new Bar(timestamp(start), bars.getFirst().open(),
                bars.stream().mapToDouble(Bar::high).max().orElseThrow(),
                bars.stream().mapToDouble(Bar::low).min().orElseThrow(),
                bars.getLast().close(), bars.stream().mapToLong(Bar::volume).sum())));
        return List.copyOf(result);
    }

    /** A seeded random walk on US trading days (weekends and a few fixed holidays skipped), the same on every platform. */
    private static List<Bar> daily(long seed, double start) {
        long[] state = {seed};
        List<Bar> bars = new ArrayList<>();
        double close = start;
        for (LocalDate date = FIRST; !date.isAfter(LAST); date = date.plusDays(1)) {
            if (date.getDayOfWeek().getValue() > 5 || holiday(date)) continue;
            double gauss = StrictMath.sqrt(-2 * StrictMath.log(uniform(state))) * StrictMath.cos(2 * StrictMath.PI * uniform(state));
            double open = rounded(close * (1 + 0.004 * (uniform(state) - 0.5)));
            close = rounded(close * StrictMath.exp(0.0003 + 0.017 * gauss));
            double high = rounded(Math.max(open, close) * (1 + 0.012 * uniform(state)));
            double low = rounded(Math.min(open, close) * (1 - 0.012 * uniform(state)));
            long volume = 800_000 + (long) (uniform(state) * 1_200_000);
            bars.add(new Bar(timestamp(date), open, high, low, close, volume));
        }
        return List.copyOf(bars);
    }

    private static boolean holiday(LocalDate date) {
        return date.getMonthValue() == 1 && date.getDayOfMonth() == 1 || date.getMonthValue() == 7 && date.getDayOfMonth() == 4
                || date.getMonthValue() == 12 && date.getDayOfMonth() == 25;
    }

    private static double uniform(long[] state) {
        state[0] = state[0] * 6364136223846793005L + 1442695040888963407L;
        return ((state[0] >>> 11) + 0.5) / (1L << 53);
    }

    private static double rounded(double price) {
        return Math.round(price * 10_000) / 10_000.0;
    }

    private static long timestamp(LocalDate date) {
        return date.atStartOfDay(ZoneOffset.UTC).toEpochSecond();
    }

    /** The system clock, or a fixed instant while a twin is read. */
    static final class SettableClock extends Clock {
        private volatile Instant fixed;

        void at(Instant instant) {
            fixed = instant;
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            Instant instant = fixed;
            return instant == null ? Instant.now() : instant;
        }
    }
}
