package org.example.stockwatch247.service.screener;

import org.example.stockwatch247.service.chartindicator.ChartIndicatorCatalog;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.InputStream;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The screen-only presets parse as screen rules; a broken file stops the application instead of a screen. */
class ScreenPresetsTest {
    private static final ChartIndicatorCatalog CATALOG = new ChartIndicatorCatalog();
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void theShippedPresetsAreScreenRulesWithTheirKinds() throws Exception {
        JsonNode root;
        try (InputStream in = new ClassPathResource("screener/presets.json").getInputStream()) {
            root = JSON.readTree(in);
        }
        List<ScreenPresets.Preset> presets = ScreenPresets.parse(root, CATALOG, Set.of("oversold-bounce"));

        assertThat(presets).extracting(ScreenPresets.Preset::id)
                .containsExactly("bearish-rsi-divergence", "confirmed-bullish-candlestick", "strong-buy-outlook");
        assertThat(presets).allSatisfy(preset -> assertThat(preset.source()).isEqualTo("screener"));
        assertThat(presets.get(0).kinds()).containsExactly("DIVERGENCE");
        assertThat(presets.get(0).side()).isEqualTo("SHORT");
        assertThat(presets.get(1).kinds()).containsExactly("PATTERN");
        // Offered only once outlooks are prepared: the catalog reads this kind (PR C2b).
        assertThat(presets.get(2).kinds()).containsExactly("OUTLOOK");
        assertThat(presets.get(2).side()).isEqualTo("LONG");
    }

    @Test
    void anIdTakenByAnExampleOrARuleAScreenCannotReadIsRefused() {
        JsonNode taken = JSON.readTree("""
                [{"id":"oversold-bounce","side":null,"definition":{"version":1,"match":"ALL","groups":[]}}]""");
        assertThatThrownBy(() -> ScreenPresets.parse(taken, CATALOG, Set.of("oversold-bounce")))
                .hasMessageContaining("oversold-bounce");

        JsonNode filings = JSON.readTree("""
                [{"id":"insiders","side":"LONG","definition":{"version":1,"match":"ALL","groups":[{"id":"g1","match":"ALL","conditions":[
                  {"id":"c1","negate":false,"kind":"INSIDER","transaction":"PURCHASE","days":30,"minCount":2,"roles":[]}]}]}}]""");
        assertThatThrownBy(() -> ScreenPresets.parse(filings, CATALOG, Set.of()))
                .hasMessageContaining("insiders");
    }
}
