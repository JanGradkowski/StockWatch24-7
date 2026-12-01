package org.example.stockwatch247.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Switches for the charting features in docs/charting-multichart-replay-sharing-plan.md: candle replay, multi-chart
 * layouts and shared chart links. Each stays off while its pull requests land and is turned on by the one that
 * completes it; a deployment can turn any of them off again without a release. Pages read them from the model
 * attribute {@code chartFeatures}; the feature's endpoints answer 404 while it is off.
 */
@Component
public class ChartFeatures {
    private final boolean replay;
    private final boolean multiChart;
    private final boolean sharing;

    public ChartFeatures(@Value("${charts.replay.enabled:false}") boolean replay,
                         @Value("${charts.multi.enabled:false}") boolean multiChart,
                         @Value("${charts.sharing.enabled:false}") boolean sharing) {
        this.replay = replay;
        this.multiChart = multiChart;
        this.sharing = sharing;
    }

    public boolean replay() {
        return replay;
    }

    public boolean multiChart() {
        return multiChart;
    }

    public boolean sharing() {
        return sharing;
    }
}
