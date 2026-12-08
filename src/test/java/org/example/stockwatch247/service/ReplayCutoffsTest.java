package org.example.stockwatch247.service;

import org.example.stockwatch247.model.enums.TimeInterval;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.io.InputStream;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The candle replay cut table (plan §11): every case in {@code replay-fixtures/replay-cutoffs.json}, which the replay
 * client's node test reads too, must agree with {@link CandleCompletionService}.
 */
class ReplayCutoffsTest {
    private static final ObjectMapper JSON = JsonMapper.builder().build();
    private static final ZoneId COMPLETION_ZONE = ZoneId.of("Europe/Brussels");

    @Test
    void sharedCutTableAgreesWithCandleCompletion() throws Exception {
        JsonNode table;
        try (InputStream in = getClass().getClassLoader().getResourceAsStream("replay-fixtures/replay-cutoffs.json")) {
            table = JSON.readTree(in);
        }
        int cases = 0;
        for (JsonNode row : table.path("cases")) {
            LocalDate asOf = LocalDate.parse(row.path("asOf").asString());
            for (String interval : List.of("1d", "1wk", "1mo")) {
                long expected = LocalDate.parse(row.path("cutoffs").path(interval).asString())
                        .atStartOfDay(ZoneOffset.UTC).toEpochSecond();
                String label = row.path("asOf").asString() + " (" + row.path("note").asString() + ") " + interval;
                assertThat(CandleCompletionService.asOfCutoff(interval, asOf)).as(label).isEqualTo(expected);
                TimeInterval timeInterval = CandleCompletionService.chartInterval(interval);
                // What the live completion rule said at the first instant of the next day in the completion zone...
                var nextDay = asOf.plusDays(1).atStartOfDay(COMPLETION_ZONE).toInstant();
                var atMidnight = new CandleCompletionService(COMPLETION_ZONE.getId(), Clock.fixed(nextDay, COMPLETION_ZONE));
                assertThat(atMidnight.firstIncompleteCandleTimestamp(timeInterval)).as(label + " at midnight").isEqualTo(expected);
                // ...and until the last instant of that day, whatever the zone of the instant passed in.
                var lastInstant = asOf.plusDays(2).atStartOfDay(COMPLETION_ZONE).toInstant().minusSeconds(1);
                assertThat(atMidnight.firstIncompleteCandleTimestamp(timeInterval, lastInstant)).as(label + " all day").isEqualTo(expected);
                // One second before that day began, day D itself was still forming.
                var lastInstantOfD = nextDay.minusSeconds(1);
                if (interval.equals("1d")) {
                    assertThat(atMidnight.firstIncompleteCandleTimestamp(timeInterval, lastInstantOfD)).as(label + " during D")
                            .isEqualTo(asOf.atStartOfDay(ZoneOffset.UTC).toEpochSecond());
                }
                cases++;
            }
        }
        assertThat(cases).isGreaterThanOrEqualTo(14 * 3);
    }

    @Test
    void todayIsTheCompletionZonesDate() {
        // 23:30 UTC on 2024-03-15 is already 2024-03-16 in Brussels.
        var instant = LocalDate.of(2024, 3, 15).atTime(23, 30).toInstant(ZoneOffset.UTC);
        assertThat(new CandleCompletionService("Europe/Brussels", Clock.fixed(instant, ZoneOffset.UTC)).today())
                .isEqualTo(LocalDate.of(2024, 3, 16));
    }
}
