package org.example.stockwatch247.controller;

import org.example.stockwatch247.config.ChartFeatures;
import org.example.stockwatch247.model.User;
import org.example.stockwatch247.repository.UserRepository;
import org.example.stockwatch247.service.TwelveDataService;
import org.example.stockwatch247.service.UserInputException;
import org.example.stockwatch247.service.YahooFinanceService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpStatus;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The server side of multi-chart (docs/charting-multichart-replay-sharing-plan.md §4.2): the layouts read and
 * {@code refresh=background} answer 404 while {@code charts.multi.enabled} is off (it is on by default; this test turns
 * it off); with it on, {@code refresh} takes only {@code background}.
 */
@SpringBootTest(properties = {"alerts.schedule.enabled=false", "alerts.email.enabled=false", "charts.sharing.enabled=true",
        "charts.multi.enabled=false"})
@AutoConfigureMockMvc
@Transactional
class MultiChartServerTest {
    private static final ChartFeatures MULTI_ON = new ChartFeatures(true, true);
    private static final ChartFeatures MULTI_OFF = new ChartFeatures(false, true);

    @MockitoBean
    private TwelveDataService twelveData;
    @MockitoBean
    private YahooFinanceService yahoo;
    @Autowired
    private MockMvc mvc;
    @Autowired
    private UserRepository users;

    private RequestPostProcessor signedIn() {
        User user = new User();
        user.setEmail("multi-chart-" + UUID.randomUUID().toString().substring(0, 8) + "@example.com");
        user.setFirstName("Multi");
        user.setLastName("Chart");
        user.setPasswordHash("test-only-password-hash");
        user.setVerified(true);
        User account = users.saveAndFlush(user);
        return request -> {
            request.getSession().setAttribute(org.example.stockwatch247.security.AccountSession.SECURITY_VERSION, account.getSecurityVersion());
            return org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors
                    .user(account.getEmail()).postProcessRequest(request);
        };
    }

    @Test
    void whileMultiChartIsOffItsInputsAreNotFoundAndNothingIsLoaded() throws Exception {
        RequestPostProcessor user = signedIn();
        mvc.perform(get("/api/chart-state/layouts").param("scopes", "stock,stock.multi").with(user))
                .andExpect(status().isNotFound());
        mvc.perform(get("/api/stocks/AAPL/candles").param("refresh", "background").with(user))
                .andExpect(status().isNotFound());
        // Even a wrong value learns nothing more than 404.
        mvc.perform(get("/api/stocks/AAPL/candles").param("refresh", "now").with(user))
                .andExpect(status().isNotFound());
        verifyNoInteractions(twelveData, yahoo);
    }

    @Test
    void refreshTakesOnlyBackground() {
        assertThat(ChartController.backgroundRefresh(null, MULTI_OFF)).isFalse();
        assertThat(ChartController.backgroundRefresh(null, MULTI_ON)).isFalse();
        assertThat(ChartController.backgroundRefresh("background", MULTI_ON)).isTrue();
        assertThatThrownBy(() -> ChartController.backgroundRefresh("now", MULTI_ON)).isInstanceOf(UserInputException.class);
        assertThatThrownBy(() -> ChartController.backgroundRefresh("background", MULTI_OFF))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        error -> assertThat(error.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND));
        assertThatThrownBy(() -> ChartController.backgroundRefresh("background", null)).isInstanceOf(ResponseStatusException.class);
    }
}
