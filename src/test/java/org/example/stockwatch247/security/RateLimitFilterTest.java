package org.example.stockwatch247.security;

import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RateLimitFilterTest {

    @Test
    void loginUsesBothIpAndNormalizedAccountBuckets() throws Exception {
        RequestRateLimiter limiter = mock(RequestRateLimiter.class);
        when(limiter.tryAcquire(org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.anyInt(), org.mockito.ArgumentMatchers.any()))
                .thenReturn(true);
        RateLimitFilter filter = new RateLimitFilter(limiter);
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setMethod("POST");
        request.setRequestURI("/login");
        request.setRemoteAddr("203.0.113.8");
        request.addParameter("email", " User@Example.COM ");

        filter.doFilter(request, new MockHttpServletResponse(), new MockFilterChain());

        verify(limiter).tryAcquire(eq("login:ip:203.0.113.8"), eq(10), eq(java.time.Duration.ofMinutes(1)));
        verify(limiter).tryAcquire(eq("login-account-client:account:user@example.com:ip:203.0.113.8"), eq(10),
                eq(java.time.Duration.ofMinutes(15)));
        verify(limiter).tryAcquire(eq("login-account:account:user@example.com"), eq(200),
                eq(java.time.Duration.ofHours(1)));
    }

    @Test
    void everyWriteHasALimitAndReadsWithoutOneStayFree() throws Exception {
        RequestRateLimiter limiter = mock(RequestRateLimiter.class);
        RateLimitFilter filter = new RateLimitFilter(limiter);
        assertThat(acceptedOf(filter, "POST", "/api/virtual-trades/AAPL", 40)).isEqualTo(30);
        assertThat(acceptedOf(filter, "DELETE", "/api/watchlists/4/members/AAPL", 70)).isEqualTo(60);
        assertThat(acceptedOf(filter, "PUT", "/api/chart-state/drawings/d1", 610)).isEqualTo(600);
        assertThat(acceptedOf(filter, "PATCH", "/api/chart-alerts/7", 130)).isEqualTo(120);
        assertThat(acceptedOf(filter, "GET", "/api/watchlists", 300)).isEqualTo(300);
        assertThat(acceptedOf(filter, "GET", "/api/virtual-trades", 300)).isEqualTo(300);
    }

    private static int acceptedOf(RateLimitFilter filter, String method, String path, int requests) throws Exception {
        int accepted = 0;
        for (int index = 0; index < requests; index++) {
            MockHttpServletRequest request = new MockHttpServletRequest(method, path);
            request.setRemoteAddr("203.0.113.20");
            MockHttpServletResponse response = new MockHttpServletResponse();
            filter.doFilter(request, response, new MockFilterChain());
            if (response.getStatus() == 200) accepted++;
            else assertThat(response.getStatus()).isEqualTo(429);
        }
        return accepted;
    }

    @Test
    void floodFromOtherAddressesCannotLockOutABrowserThatSignedInBefore() throws Exception {
        RequestRateLimiter limiter = mock(RequestRateLimiter.class);
        when(limiter.tryAcquire(org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.anyInt(), org.mockito.ArgumentMatchers.any()))
                .thenReturn(true);
        when(limiter.tryAcquire(eq("login-account:account:user@example.com"), eq(200),
                eq(java.time.Duration.ofHours(1)))).thenReturn(false);
        var crypto = new org.example.stockwatch247.service.SecurityCryptoService(
                "a-test-key-that-is-long-and-unique-for-tests");
        KnownDeviceCookies devices = new KnownDeviceCookies(crypto);
        java.util.List<String> notified = new java.util.ArrayList<>();
        RateLimitFilter filter = new RateLimitFilter(limiter, devices, notified::add);

        MockHttpServletResponse signedIn = new MockHttpServletResponse();
        devices.remember(new MockHttpServletRequest(), signedIn, "User@Example.com");
        String cookie = signedIn.getHeader("Set-Cookie").split(";")[0].split("=", 2)[1];

        MockHttpServletRequest owner = login("user@example.com");
        owner.setCookies(new jakarta.servlet.http.Cookie("sw_known_device", cookie));
        MockFilterChain ownerChain = new MockFilterChain();
        filter.doFilter(owner, new MockHttpServletResponse(), ownerChain);
        assertThat(ownerChain.getRequest()).isNotNull();

        MockHttpServletRequest stranger = login("user@example.com");
        stranger.addHeader("Accept", "text/html");
        MockHttpServletResponse rejected = new MockHttpServletResponse();
        filter.doFilter(stranger, rejected, new MockFilterChain());
        assertThat(rejected.getStatus()).isEqualTo(303);
        assertThat(rejected.getHeader("Location")).isEqualTo("/login?locked=true");
        assertThat(notified).containsExactly("user@example.com");

        MockHttpServletRequest otherAccount = login("someone@example.com");
        otherAccount.setCookies(new jakarta.servlet.http.Cookie("sw_known_device", cookie));
        when(limiter.tryAcquire(eq("login-account:account:someone@example.com"), eq(200),
                eq(java.time.Duration.ofHours(1)))).thenReturn(false);
        MockHttpServletResponse notThisAccount = new MockHttpServletResponse();
        filter.doFilter(otherAccount, notThisAccount, new MockFilterChain());
        assertThat(notThisAccount.getStatus()).isEqualTo(429);
    }

    private static MockHttpServletRequest login(String email) {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setMethod("POST");
        request.setRequestURI("/login");
        request.setRemoteAddr("198.51.100.20");
        request.addParameter("email", email);
        return request;
    }

    @Test
    void blockedAccountBucketReturnsGeneric429() throws Exception {
        RequestRateLimiter limiter = mock(RequestRateLimiter.class);
        when(limiter.tryAcquire(eq("login:ip:203.0.113.8"), eq(10), eq(java.time.Duration.ofMinutes(1))))
                .thenReturn(true);
        when(limiter.tryAcquire(eq("login-account-client:account:user@example.com:ip:203.0.113.8"), eq(10),
                eq(java.time.Duration.ofMinutes(15))))
                .thenReturn(false);
        RateLimitFilter filter = new RateLimitFilter(limiter);
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setMethod("POST");
        request.setRequestURI("/login");
        request.setRemoteAddr("203.0.113.8");
        request.addParameter("email", "user@example.com");
        MockHttpServletResponse response = new MockHttpServletResponse();

        filter.doFilter(request, response, new MockFilterChain());

        assertThat(response.getStatus()).isEqualTo(429);
        assertThat(response.getHeader("Retry-After")).isEqualTo("900");
        assertThat(response.getContentAsString()).doesNotContain("user@example.com");
    }

    @Test
    void localRadixSearchUsesItsOwnHigherCapacityBucketInMemory() throws Exception {
        RequestRateLimiter limiter = mock(RequestRateLimiter.class);
        RateLimitFilter filter = new RateLimitFilter(limiter);

        assertThat(statusAfter(filter, "/api/stocks/search/local", 120)).isEqualTo(200);
        assertThat(statusAfter(filter, "/api/stocks/search/local", 1)).isEqualTo(429);
        // Capacity-only limits never cost a database write.
        org.mockito.Mockito.verifyNoInteractions(limiter);
    }

    @Test
    void congressionalRoutesRetainTheGeneralThirtyPerMinuteGuard() throws Exception {
        RequestRateLimiter limiter = mock(RequestRateLimiter.class);
        RateLimitFilter filter = new RateLimitFilter(limiter);

        assertThat(statusAfter(filter, "/api/congressional-activity/AAPL/history", 30)).isEqualTo(200);
        assertThat(statusAfter(filter, "/api/congressional-activity/AAPL/history", 1)).isEqualTo(429);
        org.mockito.Mockito.verifyNoInteractions(limiter);
    }

    @Test
    void sharedChartsCountLinkCreationPerAccountAndReadsLocally() throws Exception {
        RequestRateLimiter limiter = mock(RequestRateLimiter.class);
        when(limiter.tryAcquire(org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyInt(),
                org.mockito.ArgumentMatchers.any())).thenReturn(true);
        RateLimitFilter filter = new RateLimitFilter(limiter);
        SecurityContextHolder.getContext().setAuthentication(
                UsernamePasswordAuthenticationToken.authenticated("Owner@Example.com", null, java.util.List.of()));
        try {
            MockHttpServletRequest create = new MockHttpServletRequest("POST", "/api/chart-shares");
            MockHttpServletResponse created = new MockHttpServletResponse();
            filter.doFilter(create, created, new MockFilterChain());
            assertThat(created.getStatus()).isEqualTo(200);
            verify(limiter).tryAcquire(eq("chart-share-create:user:owner@example.com"), eq(20), eq(java.time.Duration.ofHours(1)));
            // Listing and turning links off are not creation.
            MockHttpServletRequest list = new MockHttpServletRequest("GET", "/api/chart-shares");
            filter.doFilter(list, new MockHttpServletResponse(), new MockFilterChain());
            org.mockito.Mockito.verifyNoMoreInteractions(limiter);

            assertThat(statusAfter(filter, "/api/shared-chart", 60)).isEqualTo(200);
            assertThat(statusAfter(filter, "/api/shared-chart/candles", 60)).isEqualTo(200);
            assertThat(statusAfter(filter, "/api/shared-chart/indicators", 1)).isEqualTo(429);
            org.mockito.Mockito.verifyNoMoreInteractions(limiter);
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    /**
     * Market screener buckets (docs/market-screener-plan.md §9.3): starting a screen is counted per account in the
     * database; polling, paging, re-sorting and cancelling locally, 120 a minute; the rule preview locally, 60 a minute.
     */
    @Test
    void screensCountStartsPerAccountAndReadsAndRuleProbesLocally() throws Exception {
        RequestRateLimiter limiter = mock(RequestRateLimiter.class);
        when(limiter.tryAcquire(org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyInt(),
                org.mockito.ArgumentMatchers.any())).thenReturn(true);
        RateLimitFilter filter = new RateLimitFilter(limiter);
        SecurityContextHolder.getContext().setAuthentication(
                UsernamePasswordAuthenticationToken.authenticated("Screens@Example.com", null, java.util.List.of()));
        try {
            MockHttpServletRequest start = new MockHttpServletRequest("POST", "/api/screens/runs");
            filter.doFilter(start, new MockHttpServletResponse(), new MockFilterChain());
            verify(limiter).tryAcquire(eq("screen-run:user:screens@example.com"), eq(10), eq(java.time.Duration.ofMinutes(1)));

            assertThat(statusAfter(filter, "/api/screens/runs/6f0c", 60)).isEqualTo(200);
            assertThat(statusAfter(filter, "POST", "/api/screens/runs/6f0c/sort", 40)).isEqualTo(200);
            assertThat(statusAfter(filter, "/api/screens/catalog", 20)).isEqualTo(200);
            assertThat(statusAfter(filter, "/api/screens/runs", 1)).as("the 121st read in a minute").isEqualTo(429);
            assertThat(statusAfter(filter, "POST", "/api/custom-alerts/preview", 60)).isEqualTo(200);
            assertThat(statusAfter(filter, "POST", "/api/custom-alerts/preview", 1)).isEqualTo(429);
            org.mockito.Mockito.verifyNoMoreInteractions(limiter);
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    /** The status of the last of {@code count} GET requests from one address. */
    private static int statusAfter(RateLimitFilter filter, String path, int count) throws Exception {
        return statusAfter(filter, "GET", path, count);
    }

    private static int statusAfter(RateLimitFilter filter, String method, String path, int count) throws Exception {
        int status = 0;
        for (int index = 0; index < count; index++) {
            MockHttpServletRequest request = new MockHttpServletRequest(method, path);
            request.setRemoteAddr("203.0.113.8");
            MockHttpServletResponse response = new MockHttpServletResponse();
            filter.doFilter(request, response, new MockFilterChain());
            status = response.getStatus();
        }
        return status;
    }

    @Test
    void insiderRefreshUsesPerUserMinuteAndHourlyGuards() throws Exception {
        RequestRateLimiter limiter = mock(RequestRateLimiter.class);
        when(limiter.tryAcquire(org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.anyInt(), org.mockito.ArgumentMatchers.any()))
                .thenReturn(true);
        RateLimitFilter filter = new RateLimitFilter(limiter);
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setMethod("POST");
        request.setRequestURI("/api/insider-activity/AAPL/history/refresh");
        request.setRemoteAddr("203.0.113.8");
        SecurityContextHolder.getContext().setAuthentication(
                UsernamePasswordAuthenticationToken.authenticated(
                        "User@Example.com", "unused", java.util.List.of()));

        try {
            filter.doFilter(request, new MockHttpServletResponse(), new MockFilterChain());

            verify(limiter).tryAcquire(
                    eq("insider-activity-minute:user:user@example.com"),
                    eq(5),
                    eq(java.time.Duration.ofMinutes(1)));
            verify(limiter).tryAcquire(
                    eq("insider-activity-hour:user:user@example.com"),
                    eq(100),
                    eq(java.time.Duration.ofHours(1)));
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    @Test
    void insiderRefreshHourlyGuardReturns429AfterMinuteGuardPasses() throws Exception {
        RequestRateLimiter limiter = mock(RequestRateLimiter.class);
        when(limiter.tryAcquire(
                eq("insider-activity-minute:ip:203.0.113.8"),
                eq(5),
                eq(java.time.Duration.ofMinutes(1)))).thenReturn(true);
        when(limiter.tryAcquire(
                eq("insider-activity-hour:ip:203.0.113.8"),
                eq(100),
                eq(java.time.Duration.ofHours(1)))).thenReturn(false);
        RateLimitFilter filter = new RateLimitFilter(limiter);
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setMethod("POST");
        request.setRequestURI("/api/insider-activity/AAPL/history/refresh");
        request.setRemoteAddr("203.0.113.8");
        MockHttpServletResponse response = new MockHttpServletResponse();

        filter.doFilter(request, response, new MockFilterChain());

        assertThat(response.getStatus()).isEqualTo(429);
        assertThat(response.getHeader("Retry-After")).isEqualTo("3600");
    }

    @Test
    void insiderCacheReadDoesNotConsumeProviderBuckets() throws Exception {
        RequestRateLimiter limiter = mock(RequestRateLimiter.class);
        RateLimitFilter filter = new RateLimitFilter(limiter);
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setMethod("GET");
        request.setRequestURI("/api/insider-activity/AAPL/history");
        request.setRemoteAddr("203.0.113.8");

        filter.doFilter(request, new MockHttpServletResponse(), new MockFilterChain());

        org.mockito.Mockito.verifyNoInteractions(limiter);
    }
}
