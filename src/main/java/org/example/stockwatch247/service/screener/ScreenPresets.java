package org.example.stockwatch247.service.screener;

import org.example.stockwatch247.service.chartindicator.ChartIndicatorCatalog;
import org.example.stockwatch247.service.customalert.CustomAlertExamples;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

/**
 * The screener's presets (docs/market-screener-plan.md §7): the screenable examples of the shared custom alert
 * catalog, then a few screen-only ones from {@code screener/presets.json}. Every preset is parsed as a screen rule at
 * startup, so a broken one stops the application rather than a person's screen.
 */
@Component
public class ScreenPresets {
    private static final String RESOURCE = "screener/presets.json";

    /** {@code source}: "example" (named by the builder's example texts) or "screener" (named by the screener's). */
    public record Preset(String id, String source, List<String> kinds, String side, JsonNode definition) { }

    private final List<Preset> presets;

    public ScreenPresets(CustomAlertExamples examples, ObjectMapper json, ChartIndicatorCatalog catalog) {
        JsonNode root;
        try (InputStream in = new ClassPathResource(RESOURCE).getInputStream()) {
            root = json.readTree(in);
        } catch (IOException missing) {
            throw new UncheckedIOException("Cannot read " + RESOURCE, missing);
        }
        List<Preset> all = new ArrayList<>();
        Set<String> ids = new HashSet<>();
        for (CustomAlertExamples.Example example : examples.screenable()) {
            ids.add(example.id());
            all.add(new Preset(example.id(), "example", example.kinds(), example.side(), example.definition()));
        }
        all.addAll(parse(root, catalog, ids));
        this.presets = List.copyOf(all);
    }

    static List<Preset> parse(JsonNode root, ChartIndicatorCatalog catalog, Set<String> taken) {
        if (!root.isArray()) throw new IllegalStateException(RESOURCE + " must be an array");
        List<Preset> parsed = new ArrayList<>();
        Set<String> ids = new HashSet<>(taken);
        for (JsonNode node : root) {
            String id = node.path("id").asString("");
            if (!id.matches("[a-z0-9]+(-[a-z0-9]+)*") || !ids.add(id)) throw new IllegalStateException("Bad or repeated example id '" + id + "'");
            String side = node.path("side").isNull() || node.path("side").isMissingNode() ? null : node.path("side").asString();
            if (side != null && !Set.of("LONG", "SHORT").contains(side)) throw new IllegalStateException("Example " + id + " has side " + side);
            JsonNode definition = node.path("definition");
            try {
                ScreenRules.parse(definition, catalog);
            } catch (RuntimeException invalid) {
                throw new IllegalStateException("Example " + id + " is not a valid " + "DAILY" + " rule: " + invalid.getMessage(), invalid);
            }
            Set<String> kinds = new TreeSet<>();
            for (JsonNode group : definition.path("groups")) {
                for (JsonNode condition : group.path("conditions")) kinds.add(condition.path("kind").asString());
            }
            parsed.add(new Preset(id, "screener", List.copyOf(kinds), side, definition.deepCopy()));
        }
        return parsed;
    }

    public List<Preset> all() {
        return presets;
    }

    public Optional<Preset> find(String id) {
        return presets.stream().filter(preset -> preset.id().equals(id)).findFirst();
    }
}
