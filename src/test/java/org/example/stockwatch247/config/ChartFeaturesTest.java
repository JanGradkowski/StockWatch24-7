package org.example.stockwatch247.config;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static org.assertj.core.api.Assertions.assertThat;

class ChartFeaturesTest {
    private final ApplicationContextRunner runner = new ApplicationContextRunner().withUserConfiguration(ChartFeatures.class);

    @Test
    void candleReplayAndSharedLinksAreOnAndMultiChartIsOff() {
        runner.run(context -> {
            ChartFeatures features = context.getBean(ChartFeatures.class);
            assertThat(features.replay()).isTrue();
            assertThat(features.multiChart()).isFalse();
            assertThat(features.sharing()).isTrue();
        });
    }

    @Test
    void eachPropertySwitchesOnlyItsOwnFeature() {
        runner.withPropertyValues("charts.replay.enabled=true", "charts.sharing.enabled=true").run(context -> {
            ChartFeatures features = context.getBean(ChartFeatures.class);
            assertThat(features.replay()).isTrue();
            assertThat(features.multiChart()).isFalse();
            assertThat(features.sharing()).isTrue();
        });
        runner.withPropertyValues("charts.multi.enabled=true").run(context ->
                assertThat(context.getBean(ChartFeatures.class).multiChart()).isTrue());
        runner.withPropertyValues("charts.replay.enabled=false").run(context ->
                assertThat(context.getBean(ChartFeatures.class).replay()).isFalse());
        runner.withPropertyValues("charts.sharing.enabled=false").run(context -> {
            assertThat(context.getBean(ChartFeatures.class).sharing()).isFalse();
            assertThat(context.getBean(ChartFeatures.class).replay()).isTrue();
        });
    }
}
