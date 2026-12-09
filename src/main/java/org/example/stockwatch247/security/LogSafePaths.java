package org.example.stockwatch247.security;

import jakarta.servlet.http.HttpServletRequest;

import java.util.Set;

/**
 * A request path that is safe to log. Shared-chart tokens travel in a header and a URL fragment, never in a path,
 * but a hand-typed or old-style link ({@code /shared-chart/<token>}) would put one there: any path segment after
 * {@code /shared-chart/} or {@code /api/shared-chart/} that is not one of the app's own endpoints is masked.
 */
public final class LogSafePaths {
    static final String MASK = "[redacted]";
    private static final Set<String> SHARED_CHART_ENDPOINTS = Set.of("sign-in", "candles", "indicators", "copy");
    private static final String[] SHARED_PREFIXES = {"/api/shared-chart/", "/shared-chart/"};

    private LogSafePaths() {
    }

    public static String of(HttpServletRequest request) {
        return request == null ? "" : of(request.getRequestURI());
    }

    public static String of(String path) {
        if (path == null) return "";
        for (String prefix : SHARED_PREFIXES) {
            int at = path.indexOf(prefix);
            if (at < 0) continue;
            int start = at + prefix.length();
            StringBuilder safe = new StringBuilder(path.substring(0, start));
            String[] segments = path.substring(start).split("/", -1);
            for (int index = 0; index < segments.length; index++) {
                if (index > 0) safe.append('/');
                String segment = segments[index];
                safe.append(segment.isEmpty() || SHARED_CHART_ENDPOINTS.contains(segment) ? segment : MASK);
            }
            return safe.toString();
        }
        return path;
    }
}
