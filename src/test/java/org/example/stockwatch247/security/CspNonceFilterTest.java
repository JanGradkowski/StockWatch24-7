package org.example.stockwatch247.security;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.assertj.core.api.Assertions.assertThat;

class CspNonceFilterTest {

    @Test
    void technicalOutlookChangeAllowsChartGeneratedStyleAttributes() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest(
                "GET", "/technical-outlook/changes/1");
        MockHttpServletResponse response = new MockHttpServletResponse();

        new CspNonceFilter().doFilter(request, response, new MockFilterChain());

        assertThat(response.getHeader("Content-Security-Policy"))
                .contains("style-src-attr 'unsafe-inline'");
        assertThat(request.getAttribute("cspNonce")).isNotNull();
    }

    @Test
    void theSharedChartShellAllowsChartStyleAttributesAndNothingElseChanges() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/shared-chart");
        MockHttpServletResponse response = new MockHttpServletResponse();

        new CspNonceFilter().doFilter(request, response, new MockFilterChain());

        assertThat(response.getHeader("Content-Security-Policy"))
                .contains("style-src-attr 'unsafe-inline'")
                .contains("connect-src 'self'")
                .contains("frame-ancestors 'none'")
                .contains("img-src 'self' data:");
        // Only the shell: its sign-in step and anything below it keep the strict policy.
        MockHttpServletRequest signIn = new MockHttpServletRequest("GET", "/shared-chart/sign-in");
        MockHttpServletResponse signInResponse = new MockHttpServletResponse();
        new CspNonceFilter().doFilter(signIn, signInResponse, new MockFilterChain());
        assertThat(signInResponse.getHeader("Content-Security-Policy")).contains("style-src-attr 'none'");
    }

    @Test
    void unrelatedRoutesKeepStrictStyleAttributePolicy() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/");
        MockHttpServletResponse response = new MockHttpServletResponse();

        new CspNonceFilter().doFilter(request, response, new MockFilterChain());

        assertThat(response.getHeader("Content-Security-Policy"))
                .contains("style-src-attr 'none'");
    }
}
