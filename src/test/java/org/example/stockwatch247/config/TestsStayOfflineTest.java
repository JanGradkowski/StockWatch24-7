package org.example.stockwatch247.config;

import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.support.PropertiesLoaderUtils;

import java.io.IOException;
import java.util.List;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Tests must never call an outside service: locally the main configuration imports .env with the real keys. The
 * test-only overrides (src/test/resources/config/application.properties) blank every key and point every service at
 * a reserved .invalid host; this keeps a newly added service from being left out of them.
 */
class TestsStayOfflineTest {
    /** Set in code with an outside default rather than in application.properties. */
    private static final List<String> URLS_DEFAULTED_IN_CODE = List.of(
            "assistant.gemini.base-url", "alert-channels.discord.api-base-url", "alert-channels.telegram.api-base-url");

    /** The app's own address, not an outside service. */
    private static final String OWN_ADDRESS = "app.public-base-url";

    @Test
    void everyOutsideServiceIsUnreachableAndHasNoKeyInTests() throws IOException {
        Properties main = PropertiesLoaderUtils.loadProperties(new FileSystemResource("src/main/resources/application.properties"));
        Properties tests = PropertiesLoaderUtils.loadProperties(new ClassPathResource("config/application.properties"));

        List<String> urls = main.stringPropertyNames().stream()
                .filter(key -> key.endsWith("base-url") && !key.equals(OWN_ADDRESS)).toList();
        assertThat(urls).contains("twelve-data.base-url", "yahoo-finance.base-url");
        for (String key : concat(urls, URLS_DEFAULTED_IN_CODE)) {
            assertThat(tests.getProperty(key)).as(key).isNotNull().matches("https://[a-z0-9-]+\\.invalid");
        }

        List<String> keys = main.stringPropertyNames().stream().filter(key -> key.endsWith("api-key")).toList();
        assertThat(keys).contains("twelve-data.api-key");
        for (String key : keys) {
            assertThat(tests.getProperty(key)).as(key).isEmpty();
        }

        assertThat(tests.getProperty("alerts.email.enabled")).isEqualTo("false");
        assertThat(tests.getProperty("spring.mail.host")).endsWith(".invalid");
        assertThat(tests.getProperty("spring.mail.password")).isEmpty();
    }

    private static List<String> concat(List<String> first, List<String> second) {
        return java.util.stream.Stream.concat(first.stream(), second.stream()).toList();
    }
}
