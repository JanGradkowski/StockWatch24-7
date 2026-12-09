package org.example.stockwatch247.controller;

import org.example.stockwatch247.model.User;
import org.example.stockwatch247.repository.UserRepository;
import org.example.stockwatch247.security.PostLoginRedirect;
import org.example.stockwatch247.service.TwelveDataService;
import org.example.stockwatch247.service.YahooFinanceService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.web.savedrequest.SavedRequest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.SerializationUtils;

import java.io.Serializable;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The shared chart's page and how sign-in treats it (plan §2.5, §7, N1, N10, N11): the shell is open to everyone and
 * holds nothing; signed-out visitors get no session, no CSRF token and no chart scripts; the shared-chart API answers
 * 401 while every other API call keeps its redirect to the login form; no API request is remembered for after sign-in,
 * so a token sent in a header never reaches the session store.
 */
@SpringBootTest(properties = {"alerts.schedule.enabled=false", "alerts.email.enabled=false", "charts.sharing.enabled=true"})
@AutoConfigureMockMvc
@Transactional
class SharedChartPageTest {
    // A made-up token of the right shape (43 base64url characters), plain enough not to read as a secret.
    private static final String TOKEN = "sharedchartpagetest".repeat(3).substring(0, 43);

    @MockitoBean
    private TwelveDataService twelveData;
    @MockitoBean
    private YahooFinanceService yahoo;
    @Autowired
    private MockMvc mvc;
    @Autowired
    private UserRepository users;

    private User account() {
        User user = new User();
        user.setEmail("shared-page-" + UUID.randomUUID().toString().substring(0, 8) + "@example.com");
        user.setFirstName("Viewer");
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

    @Test
    void signedOutVisitorsGetAnEmptyShellWithoutSessionOrToken() throws Exception {
        MvcResult result = mvc.perform(get("/shared-chart"))
                .andExpect(status().isOk())
                .andExpect(header().string("X-Robots-Tag", "noindex, nofollow, noarchive"))
                .andExpect(header().string("Referrer-Policy", "no-referrer"))
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(header().doesNotExist("Set-Cookie"))
                .andReturn();
        String page = result.getResponse().getContentAsString();
        assertThat(page).contains("data-signed-in=\"false\"", "id=\"sharedChartSignIn\"", "href=\"/shared-chart/sign-in\"",
                        "<meta name=\"robots\" content=\"noindex, nofollow, noarchive\">", "/js/shared-chart")
                .doesNotContain("_csrf").doesNotContain("chart-instance").doesNotContain("lightweight-charts");
        assertThat(result.getRequest().getSession(false)).as("no session, so nothing reaches the session table").isNull();
    }

    @Test
    void signedInViewersGetTheChartScriptsAndTheCsrfToken() throws Exception {
        String page = mvc.perform(get("/shared-chart").with(as(account())))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(page).contains("data-signed-in=\"true\"", "name=\"_csrf\"", "/js/chart-instance", "/js/shared-chart",
                "/js/app-navigation");
    }

    @Test
    void theSharedChartApiAnswers401AndOtherApiCallsStillGoToTheLoginForm() throws Exception {
        MvcResult view = mvc.perform(get("/api/shared-chart").header("X-Share-Token", TOKEN))
                .andExpect(status().isUnauthorized())
                .andExpect(header().doesNotExist("Set-Cookie"))
                .andReturn();
        assertThat(view.getRequest().getSession(false)).as("an API call is never remembered for after sign-in").isNull();
        mvc.perform(get("/api/shared-chart/candles").param("slot", "0").header("X-Share-Token", TOKEN))
                .andExpect(status().isUnauthorized());

        // Scripts elsewhere test response.redirected: that stays as it was.
        mvc.perform(get("/api/chart-shares"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/login"));
        mvc.perform(get("/home")).andExpect(status().is3xxRedirection()).andExpect(redirectedUrl("/login"));
    }

    @Test
    void signingInFromTheShellRemembersOnlyTheSignInPathAndNeverATokenSentToTheApi() throws Exception {
        // A signed-out call to the API with a token, then the shell's sign-in link, in one browser session.
        MockHttpSession session = new MockHttpSession();
        mvc.perform(get("/api/shared-chart").session(session).header("X-Share-Token", TOKEN)).andExpect(status().isUnauthorized());
        mvc.perform(get("/shared-chart/sign-in").session(session))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/login"));
        SavedRequest saved = (SavedRequest) session.getAttribute("SPRING_SECURITY_SAVED_REQUEST");
        assertThat(saved).as("the sign-in step is remembered").isNotNull();
        assertThat(saved.getRedirectUrl()).contains("/shared-chart/sign-in");
        assertThat(saved.getHeaderValues("X-Share-Token")).as("the remembered page is not the API call").isEmpty();

        // Sign-in returns to /shared-chart/sign-in, which sends the viewer on to the shell.
        assertThat(PostLoginRedirect.safeTarget("http://localhost/shared-chart/sign-in?continue", "")).isEqualTo("/shared-chart/sign-in");
        mvc.perform(get("/shared-chart/sign-in").with(as(account())))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/shared-chart"));

        // The PostgreSQL session store writes each attribute Java-serialized (tests keep sessions in memory): look for
        // the token in exactly those bytes.
        byte[] token = TOKEN.getBytes(StandardCharsets.UTF_8);
        byte[] signInPath = "/shared-chart/sign-in".getBytes(StandardCharsets.UTF_8);
        List<byte[]> attributes = Collections.list(session.getAttributeNames()).stream()
                .map(name -> SerializationUtils.serialize((Serializable) session.getAttribute(name))).toList();
        assertThat(attributes).isNotEmpty().noneMatch(bytes -> indexOf(bytes, token) >= 0);
        assertThat(attributes).anyMatch(bytes -> indexOf(bytes, signInPath) >= 0);
    }

    @Test
    void theSettingsListIsATabOfItsOwn() throws Exception {
        String page = mvc.perform(get("/settings/shared-charts").with(as(account())))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(page).contains("<title>Shared charts · ", "id=\"sharedChartLinks\"", "id=\"revokeAllSharedCharts\"",
                "/js/shared-chart-settings-", "/css/shared-chart-", "name=\"_csrf\"", "href=\"/settings/shared-charts\"");
    }

    private static int indexOf(byte[] haystack, byte[] needle) {
        outer:
        for (int start = 0; start <= haystack.length - needle.length; start++) {
            for (int offset = 0; offset < needle.length; offset++) {
                if (haystack[start + offset] != needle[offset]) continue outer;
            }
            return start;
        }
        return -1;
    }
}
