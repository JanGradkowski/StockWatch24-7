package org.example.stockwatch247.controller;

import org.example.stockwatch247.config.ChartFeatures;
import org.example.stockwatch247.repository.UserRepository;
import org.example.stockwatch247.security.RequestRateLimiter;
import org.example.stockwatch247.service.ChartShareService;
import org.example.stockwatch247.service.ChartShareViews;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.server.ResponseStatusException;

import java.security.Principal;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

/** While {@code charts.sharing.enabled} is off, every shared-chart endpoint answers 404 before reading anything. */
class SharingOffControllerTest {
    private final ChartFeatures off = new ChartFeatures(true, false, false);
    private final ChartShareService shares = mock(ChartShareService.class);
    private final UserRepository users = mock(UserRepository.class);
    private final RequestRateLimiter limiter = mock(RequestRateLimiter.class);
    private final Principal principal = () -> "someone@example.com";

    @Test
    void ownerEndpointsAnswerNotFound() {
        ChartShareController owner = new ChartShareController(off, shares, users, mock(org.example.stockwatch247.service.UsListings.class));
        assertNotFound(() -> owner.create(null, principal));
        assertNotFound(() -> owner.list(principal));
        assertNotFound(() -> owner.update("00000000-0000-0000-0000-000000000000", null, principal));
        assertNotFound(() -> owner.revoke("00000000-0000-0000-0000-000000000000", principal));
        assertNotFound(() -> owner.revokeAll(principal));
        assertNotFound(() -> owner.eligibility("AAPL", principal));
        verifyNoInteractions(shares, users);
    }

    @Test
    void thePageAndItsSignInStepAnswerNotFound() {
        SharedChartPageController page = new SharedChartPageController(off);
        MockHttpServletResponse response = new MockHttpServletResponse();
        assertNotFound(() -> page.shell(response));
        assertNotFound(() -> page.signIn(response));
    }

    @Test
    void viewerEndpointsAnswerNotFound() {
        SharedChartController viewer = new SharedChartController(off, shares, mock(ChartShareViews.class), users, limiter);
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader(SharedChartController.TOKEN_HEADER, "A".repeat(43));
        MockHttpServletResponse response = new MockHttpServletResponse();
        assertNotFound(() -> viewer.view(request, response, principal));
        assertNotFound(() -> viewer.candles(0, request, response, principal));
        assertNotFound(() -> viewer.indicators(0, request, response, principal));
        assertNotFound(() -> viewer.copy(request, response, principal));
        verifyNoInteractions(shares, users, limiter);
    }

    private static void assertNotFound(org.assertj.core.api.ThrowableAssert.ThrowingCallable call) {
        assertThatThrownBy(call).isInstanceOfSatisfying(ResponseStatusException.class,
                failure -> org.assertj.core.api.Assertions.assertThat(failure.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND));
    }
}
