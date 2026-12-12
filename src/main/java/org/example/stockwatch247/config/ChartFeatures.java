package org.example.stockwatch247.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Switches for the charting features in docs/charting-multichart-replay-sharing-plan.md: multi-chart layouts and shared
 * chart links (candle replay was removed on 2026-12-12). Each stays off while its pull requests land and is turned on by the one that
 * completes it; a deployment can turn any of them off again without a release. Pages read them from the model
 * attribute {@code chartFeatures}; the feature's endpoints answer 404 while it is off.
 */
@Component
public class ChartFeatures {
    private final boolean multiChart;
    private final boolean sharing;

    public ChartFeatures(@Value("${charts.multi.enabled:true}") boolean multiChart,
                         @Value("${charts.sharing.enabled:true}") boolean sharing) {
        this.multiChart = multiChart;
        this.sharing = sharing;
    }

    public boolean multiChart() {
        return multiChart;
    }

    public boolean sharing() {
        return sharing;
    }
}
