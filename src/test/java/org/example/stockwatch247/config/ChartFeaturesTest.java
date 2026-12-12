package org.example.stockwatch247.config;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static org.assertj.core.api.Assertions.assertThat;

class ChartFeaturesTest {
    private final ApplicationContextRunner runner = new ApplicationContextRunner().withUserConfiguration(ChartFeatures.class);

    @Test
    void sharedLinksAndMultiChartAreOn() {
        runner.run(context -> {
            ChartFeatures features = context.getBean(ChartFeatures.class);
            assertThat(features.multiChart()).isTrue();
            assertThat(features.sharing()).isTrue();
        });
    }

    @Test
    void eachPropertySwitchesOnlyItsOwnFeature() {
        runner.withPropertyValues("charts.multi.enabled=false").run(context -> {
            ChartFeatures features = context.getBean(ChartFeatures.class);
            assertThat(features.multiChart()).isFalse();
            assertThat(features.sharing()).isTrue();
        });
        runner.withPropertyValues("charts.sharing.enabled=false").run(context -> {
            assertThat(context.getBean(ChartFeatures.class).sharing()).isFalse();
            assertThat(context.getBean(ChartFeatures.class).multiChart()).isTrue();
        });
    }
}
