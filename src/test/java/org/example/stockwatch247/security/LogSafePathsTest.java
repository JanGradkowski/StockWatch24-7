package org.example.stockwatch247.security;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

import static org.assertj.core.api.Assertions.assertThat;

class LogSafePathsTest {
    private static final String TOKEN = "q3Zx8Lr1oT6vYc2N0mHk4sWbE9uJdA7fGpRiKlMnOpQ";

    @Test
    void aTokenTypedIntoASharedChartPathIsMasked() {
        assertThat(LogSafePaths.of("/shared-chart/" + TOKEN)).isEqualTo("/shared-chart/[redacted]").doesNotContain(TOKEN);
        assertThat(LogSafePaths.of("/api/shared-chart/" + TOKEN)).isEqualTo("/api/shared-chart/[redacted]");
        assertThat(LogSafePaths.of("/api/shared-chart/" + TOKEN + "/candles")).isEqualTo("/api/shared-chart/[redacted]/candles");
        assertThat(LogSafePaths.of("/app/shared-chart/" + TOKEN)).isEqualTo("/app/shared-chart/[redacted]");
    }

    @Test
    void theAppsOwnPathsStayReadable() {
        assertThat(LogSafePaths.of("/api/shared-chart/candles")).isEqualTo("/api/shared-chart/candles");
        assertThat(LogSafePaths.of("/api/shared-chart/copy")).isEqualTo("/api/shared-chart/copy");
        assertThat(LogSafePaths.of("/shared-chart/sign-in")).isEqualTo("/shared-chart/sign-in");
        assertThat(LogSafePaths.of("/api/shared-chart")).isEqualTo("/api/shared-chart");
        assertThat(LogSafePaths.of("/api/stocks/AAPL/candles")).isEqualTo("/api/stocks/AAPL/candles");
        assertThat(LogSafePaths.of((String) null)).isEmpty();
        assertThat(LogSafePaths.of(new MockHttpServletRequest("GET", "/shared-chart/" + TOKEN))).isEqualTo("/shared-chart/[redacted]");
    }
}
