package org.example.stockwatch247.controller;

import org.example.stockwatch247.model.User;
import org.example.stockwatch247.repository.UserRepository;
import org.example.stockwatch247.service.ChartStateService;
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
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The shared-chart owner and viewer APIs over HTTP (plan §4.3, §4.4, §7, §11): the token only in a header, one 404
 * body for every unavailable link, nothing of the owner's identity in what a viewer reads, CSRF, other accounts'
 * links, the miss limit, and no provider requests.
 */
@SpringBootTest(properties = {"alerts.schedule.enabled=false", "alerts.email.enabled=false", "charts.sharing.enabled=true"})
@AutoConfigureMockMvc
@Transactional
class SharedChartControllerTest {
    @MockitoBean
    private TwelveDataService twelveData;
    @MockitoBean
    private YahooFinanceService yahoo;
    @Autowired
    private MockMvc mvc;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private UserRepository users;
    @Autowired
    private ChartStateService state;
    @Autowired
    private ObjectMapper json;

    private User account(String firstName) {
        User user = new User();
        user.setEmail("shared-" + UUID.randomUUID().toString().substring(0, 8) + "@example.com");
        user.setFirstName(firstName);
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

    private String listed() {
        StringBuilder symbol = new StringBuilder("ZR");
        for (int index = 0; index < 5; index++) symbol.append((char) ('A' + ThreadLocalRandom.current().nextInt(26)));
        jdbc.update("""
                insert into stock_assets (ticker_symbol, company_name, exchange, mic_code, currency, instrument_type)
                values (?, 'Shared chart test', 'NYSE', 'XNYS', 'USD', 'EQUITY')
                """, symbol.toString());
        long day = java.time.LocalDate.now(java.time.ZoneOffset.UTC).minusDays(400).atStartOfDay(java.time.ZoneOffset.UTC).toEpochSecond();
        List<Object[]> rows = new ArrayList<>();
        for (int index = 0; index < 400; index++) {
            rows.add(new Object[]{symbol.toString(), day + index * 86_400L, 50 + index * 0.1});
        }
        jdbc.batchUpdate("insert into candles (symbol, time_interval, timestamp, open_price, high_price, low_price, close_price, volume) "
                + "values (?, '1d', ?, ?, ?, ?, ?, 1000)", rows.stream()
                .map(row -> new Object[]{row[0], row[1], row[2], row[2], row[2], row[2]}).toList());
        return symbol.toString();
    }

    private JsonNode create(User owner, String symbol, String drawingId) throws Exception {
        String body = """
                {"expiresInDays":7,"title":"Range break","note":"Plain <b>text</b>","kind":"1",
                 "slots":[{"scope":"stock","symbol":"%s","interval":"1d","drawingIds":["%s"]}]}
                """.formatted(symbol, drawingId);
        MvcResult result = mvc.perform(post("/api/chart-shares").with(as(owner)).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isCreated()).andReturn();
        return json.readTree(result.getResponse().getContentAsString());
    }

    private static String token(JsonNode created) {
        return created.path("url").asString().substring("/shared-chart#".length());
    }

    @Test
    void aViewerReadsTheShareWithTheHeaderTokenAndNothingOfTheOwner() throws Exception {
        User owner = account("Ownerly");
        User viewer = account("Viewerly");
        String symbol = listed();
        state.saveLayout(owner.getId(), "stock", "{\"indicators\":[{\"id\":\"sma\",\"type\":\"SMA\",\"inputs\":{\"period\":10}}]}");
        state.saveDrawing(owner.getId(), symbol, "owner-line", "{\"id\":\"owner-line\",\"type\":\"trendLine\"}", null);
        JsonNode created = create(owner, symbol, "owner-line");
        String token = token(created);

        String view = mvc.perform(get("/api/shared-chart").header("X-Share-Token", token).with(as(viewer)))
                .andExpect(status().isOk())
                .andExpect(header().string("X-Robots-Tag", "noindex, nofollow, noarchive"))
                .andExpect(header().string("Referrer-Policy", "no-referrer"))
                .andExpect(header().string("Cache-Control", "no-store"))
                .andReturn().getResponse().getContentAsString();
        JsonNode shared = json.readTree(view);
        assertThat(shared.path("title").asString()).isEqualTo("Range break");
        assertThat(shared.path("note").asString()).isEqualTo("Plain <b>text</b>");
        assertThat(shared.path("slots").get(0).path("symbol").asString()).isEqualTo(symbol);
        assertThat(view).doesNotContain(owner.getEmail()).doesNotContain("Ownerly").doesNotContain("owner-line")
                .doesNotContain(token).doesNotContain(created.path("id").asString())
                .doesNotContainPattern("\"(?:ownerId|owner_id|userId|email)\"\\s*:")
                .doesNotContainPattern("[:\\[,]\\s*" + owner.getId() + "\\s*[,\\]}]");

        String candles = mvc.perform(get("/api/shared-chart/candles").param("slot", "0").header("X-Share-Token", token).with(as(viewer)))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(json.readTree(candles).path("candles").size()).isBetween(300, 400);
        mvc.perform(get("/api/shared-chart/indicators").header("X-Share-Token", token).with(as(viewer)))
                .andExpect(status().isOk());
        mvc.perform(get("/api/shared-chart/candles").param("slot", "3").header("X-Share-Token", token).with(as(viewer)))
                .andExpect(status().isBadRequest());

        // The owner's list has no token or link.
        String list = mvc.perform(get("/api/chart-shares").with(as(owner))).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(list).contains(created.path("id").asString()).doesNotContain(token).doesNotContain("shared-chart#");
        verifyNoInteractions(twelveData, yahoo);
    }

    @Test
    void everyUnavailableLinkLooksTheSameAndTheTokenIsReadOnlyFromTheHeader() throws Exception {
        User owner = account("Gone");
        User viewer = account("Looker");
        String symbol = listed();
        String revoked = token(create(owner, symbol, "none"));
        JsonNode expiring = create(owner, symbol, "none");
        mvc.perform(delete("/api/chart-shares/" + jdbc.queryForObject(
                        "select id from chart_shares where token_hash = encode(sha256(convert_to(?, 'UTF8')), 'hex')", UUID.class, revoked))
                        .with(as(owner)).with(csrf()))
                .andExpect(status().isNoContent());
        jdbc.update("update chart_shares set expires_at = current_timestamp - interval '1 second' where id = ?",
                UUID.fromString(expiring.path("id").asString()));

        List<String> bodies = new ArrayList<>();
        for (String token : List.of(revoked, token(expiring), "A".repeat(43), "short")) {
            bodies.add(mvc.perform(get("/api/shared-chart").header("X-Share-Token", token).with(as(viewer)))
                    .andExpect(status().isNotFound()).andReturn().getResponse().getContentAsString());
        }
        bodies.add(mvc.perform(get("/api/shared-chart").with(as(viewer)))
                .andExpect(status().isNotFound()).andReturn().getResponse().getContentAsString());
        assertThat(bodies).containsOnly("{\"error\":\"This chart link isn't available. It may have expired or been turned off.\"}");

        String live = token(create(owner, symbol, "none"));
        mvc.perform(get("/api/shared-chart").param("token", live).with(as(viewer))).andExpect(status().isNotFound());
        mvc.perform(get("/api/shared-chart/" + live).with(as(viewer))).andExpect(status().isNotFound());
        mvc.perform(get("/api/shared-chart").header("X-Share-Token", live).with(as(viewer))).andExpect(status().isOk());
    }

    @Test
    void manyUnavailableLinksFromOneAccountAreSlowedDown() throws Exception {
        User viewer = account("Guesser");
        for (int index = 0; index < 20; index++) {
            mvc.perform(get("/api/shared-chart").header("X-Share-Token", "B".repeat(43)).with(as(viewer)))
                    .andExpect(status().isNotFound());
        }
        mvc.perform(get("/api/shared-chart").header("X-Share-Token", "C".repeat(43)).with(as(viewer)))
                .andExpect(status().isTooManyRequests()).andExpect(header().exists("Retry-After"));
        // Another account is not affected.
        mvc.perform(get("/api/shared-chart").header("X-Share-Token", "C".repeat(43)).with(as(account("Other"))))
                .andExpect(status().isNotFound());
    }

    @Test
    void copyNeedsCsrfAndGivesNewIds() throws Exception {
        User owner = account("Giver");
        User viewer = account("Taker");
        String symbol = listed();
        state.saveDrawing(owner.getId(), symbol, "given", "{\"id\":\"given\",\"type\":\"trendLine\"}", null);
        String token = token(create(owner, symbol, "given"));

        mvc.perform(post("/api/shared-chart/copy").header("X-Share-Token", token).with(as(viewer)))
                .andExpect(status().isForbidden());
        String copied = mvc.perform(post("/api/shared-chart/copy").header("X-Share-Token", token).with(as(viewer)).with(csrf()))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(json.readTree(copied).path("drawings").asInt()).isEqualTo(1);
        assertThat(state.drawings(viewer.getId(), symbol)).singleElement()
                .satisfies(drawing -> assertThat(drawing.id()).isNotEqualTo("given"));
    }

    @Test
    void ownersManageOnlyTheirOwnLinks() throws Exception {
        User owner = account("Keeper");
        User other = account("Stranger");
        String symbol = listed();
        String id = create(owner, symbol, "none").path("id").asString();

        mvc.perform(post("/api/chart-shares").with(as(owner)).contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isForbidden());
        mvc.perform(delete("/api/chart-shares/" + id).with(as(other)).with(csrf())).andExpect(status().isNotFound());
        mvc.perform(patch("/api/chart-shares/" + id).with(as(other)).with(csrf())
                .contentType(MediaType.APPLICATION_JSON).content("{\"title\":\"Taken\"}")).andExpect(status().isNotFound());
        mvc.perform(delete("/api/chart-shares/not-a-uuid").with(as(owner)).with(csrf())).andExpect(status().isNotFound());
        mvc.perform(patch("/api/chart-shares/" + id).with(as(owner)).with(csrf())
                .contentType(MediaType.APPLICATION_JSON).content("{\"title\":\"Renamed\"}")).andExpect(status().isOk());
        String body = mvc.perform(post("/api/chart-shares/revoke-all").with(as(owner)).with(csrf()))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(json.readTree(body).path("revoked").asInt()).isEqualTo(1);

        String refused = mvc.perform(post("/api/chart-shares").with(as(owner)).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON).content("""
                                {"expiresInDays":7,"kind":"1","slots":[{"scope":"stock","symbol":"VOD.L","interval":"1d"}]}
                                """))
                .andExpect(status().isBadRequest()).andReturn().getResponse().getContentAsString();
        assertThat(refused).contains("Only US-listed stocks and ETFs can be shared for now.");

        // The stock page asks first, so the share item can say why it is off before anyone fills in the dialog.
        mvc.perform(get("/api/chart-shares/eligibility").param("symbol", symbol).with(as(owner)))
                .andExpect(status().isOk()).andExpect(content().json("{\"eligible\":true}"));
        mvc.perform(get("/api/chart-shares/eligibility").param("symbol", "VOD.L").with(as(owner)))
                .andExpect(status().isOk()).andExpect(content().json("{\"eligible\":false}"));
    }
}
