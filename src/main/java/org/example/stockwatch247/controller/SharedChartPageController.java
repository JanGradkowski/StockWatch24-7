package org.example.stockwatch247.controller;

import jakarta.servlet.http.HttpServletResponse;
import org.example.stockwatch247.config.ChartFeatures;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.server.ResponseStatusException;

/**
 * The shared chart's page (plan §2.5, §4.4). {@code /shared-chart} is a shell open to everyone that holds no chart
 * data: its script reads the link's token from the address fragment, which browsers never send, and asks the viewer
 * API with it only once the visitor is signed in. {@code /shared-chart/sign-in} needs an account, so a signed-out
 * visitor goes through the login form and comes back here; the token waits in the tab's session storage.
 */
@Controller
public class SharedChartPageController {
    private final ChartFeatures features;

    public SharedChartPageController(ChartFeatures features) {
        this.features = features;
    }

    @GetMapping("/shared-chart")
    public String shell(HttpServletResponse response) {
        prepare(response);
        return "shared-chart";
    }

    @GetMapping("/shared-chart/sign-in")
    public String signIn(HttpServletResponse response) {
        prepare(response);
        return "redirect:/shared-chart";
    }

    private void prepare(HttpServletResponse response) {
        if (!features.sharing()) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        response.setHeader("X-Robots-Tag", "noindex, nofollow, noarchive");
        response.setHeader("Referrer-Policy", "no-referrer");
        response.setHeader("Cache-Control", "no-store");
    }
}
