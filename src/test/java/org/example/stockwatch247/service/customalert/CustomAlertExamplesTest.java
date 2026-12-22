package org.example.stockwatch247.service.customalert;

import org.example.stockwatch247.service.chartindicator.ChartIndicatorCatalog;
import org.example.stockwatch247.service.screener.ScreenRules;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Properties;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class CustomAlertExamplesTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final ChartIndicatorCatalog CATALOG = new ChartIndicatorCatalog();
    private static final CustomAlertExamples EXAMPLES = new CustomAlertExamples(JSON, CATALOG);

    private static Set<String> ids() {
        Set<String> ids = new TreeSet<>();
        EXAMPLES.all().forEach(example -> ids.add(example.id()));
        return ids;
    }

    /** Every match of {@code pattern}'s first group in a source file. */
    private static Set<String> named(String file, String pattern) throws IOException {
        Set<String> found = new TreeSet<>();
        Matcher matcher = Pattern.compile(pattern).matcher(Files.readString(Path.of(file)));
        while (matcher.find()) found.add(matcher.group(1));
        return found;
    }

    private static Properties messages(String file) throws IOException {
        Properties properties = new Properties();
        try (InputStream in = Files.newInputStream(Path.of("src/main/resources", file))) {
            properties.load(new java.io.InputStreamReader(in, StandardCharsets.UTF_8));
        }
        return properties;
    }

    @Test
    void everyExampleIsAValidRuleOnEachOfItsIntervals() {
        assertThat(EXAMPLES.all()).hasSize(12);
        assertThat(EXAMPLES.find("oversold-bounce")).hasValueSatisfying(example -> {
            assertThat(example.side()).isEqualTo("LONG");
            assertThat(example.kinds()).containsExactly("PATTERN", "VALUE");
        });
        assertThat(EXAMPLES.find("golden-cross")).hasValueSatisfying(example -> assertThat(example.side()).isNull());
    }

    @Test
    void theIdsThePagesAndTheAssistantNameExist() throws IOException {
        Set<String> referenced = new TreeSet<>();
        referenced.addAll(named("src/main/resources/templates/home.html", "template='([a-z0-9-]+)'"));
        for (String file : List.of("src/main/resources/assistant/custom-alerts/reference.md", "src/main/resources/assistant/custom-alerts/recipes.md")) {
            referenced.addAll(named(file, "js\\.ca\\.template\\.([a-z0-9-]+)\\.name"));
        }

        assertThat(referenced).hasSizeGreaterThanOrEqualTo(10);
        assertThat(ids()).containsAll(referenced);
    }

    @Test
    void everyExampleHasANameAndDescriptionInEnglishAndPolish() throws IOException {
        for (String file : List.of("messages.properties", "messages_pl.properties")) {
            Properties messages = messages(file);
            for (String id : ids()) {
                assertThat(messages.getProperty("js.ca.template." + id + ".name")).as(file + " " + id + " name").isNotBlank();
                assertThat(messages.getProperty("js.ca.template." + id + ".text")).as(file + " " + id + " text").isNotBlank();
            }
        }
    }

    @Test
    void screenableExamplesAreTheOnesAScreenCanRun() {
        // Plan §7: all but the activity examples and the one on weekly candles.
        assertThat(EXAMPLES.all().stream().filter(example -> !example.screenable()).map(CustomAlertExamples.Example::id))
                .containsExactlyInAnyOrder("insider-cluster", "congress-trend", "uptrend-pullback", "weekly-wave-three-daily-wave-five");
        for (CustomAlertExamples.Example example : EXAMPLES.screenable()) {
            assertThat(example.intervals()).as(example.id()).contains("DAILY");
            ScreenRules.parse(example.definition(), CATALOG);
        }
        assertThatThrownBy(() -> ScreenRules.parse(EXAMPLES.find("insider-cluster").orElseThrow().definition(), CATALOG))
                .isInstanceOf(ScreenRules.UnsupportedConditionsException.class);
    }

    @Test
    void aBrokenExampleIsRefusedAtStartup() {
        assertThatThrownBy(() -> CustomAlertExamples.parse(JSON.readTree("""
                [{"id":"broken","intervals":["DAILY"],"triggerMode":"BECOMES_TRUE","definition":{"version":1,"groups":[]}}]"""), CATALOG))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("broken");
        assertThatThrownBy(() -> CustomAlertExamples.parse(JSON.readTree("""
                [{"id":"twice","intervals":["DAILY"],"triggerMode":"BECOMES_TRUE","definition":{}},
                 {"id":"twice","intervals":["DAILY"],"triggerMode":"BECOMES_TRUE","definition":{}}]"""), CATALOG))
                .isInstanceOf(IllegalStateException.class);
    }
}
