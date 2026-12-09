package org.example.stockwatch247.security;

import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.security.web.authentication.DelegatingAuthenticationEntryPoint;
import org.springframework.security.web.authentication.HttpStatusEntryPoint;
import org.springframework.security.web.authentication.LoginUrlAuthenticationEntryPoint;
import org.springframework.security.web.savedrequest.HttpSessionRequestCache;
import org.springframework.security.web.savedrequest.RequestCache;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.security.web.util.matcher.AndRequestMatcher;
import org.springframework.security.web.util.matcher.MediaTypeRequestMatcher;
import org.springframework.security.web.util.matcher.NegatedRequestMatcher;
import org.springframework.security.web.util.matcher.RequestHeaderRequestMatcher;
import org.springframework.security.web.util.matcher.RequestMatcher;
import org.springframework.web.accept.HeaderContentNegotiationStrategy;

import java.util.Set;

/**
 * What happens when a signed-out visitor asks for something that needs an account (plan §2.5, §7, N1).
 * <ul>
 *   <li>Pages: the request is remembered so sign-in returns to it ({@link PostLoginRedirect}), and the visitor is sent
 *       to the login form, as Spring Security does by default.</li>
 *   <li>API calls are never remembered. {@link PostLoginRedirect} would discard them anyway, and a remembered request
 *       keeps its headers in the session table, a shared chart's {@code X-Share-Token} among them.</li>
 *   <li>The shared-chart API answers 401 instead of redirecting to the login form, so the viewer page can tell a
 *       signed-out visitor from an unavailable link. Every other API call keeps the redirect, which scripts test with
 *       {@code response.redirected}.</li>
 * </ul>
 */
public final class SignInRequests {
    private static final PathPatternRequestMatcher.Builder PATHS = PathPatternRequestMatcher.withDefaults();

    private SignInRequests() {
    }

    /** Spring Security's default saved-request rules, minus every {@code /api/**} call. */
    public static RequestCache pageCache() {
        HttpSessionRequestCache cache = new HttpSessionRequestCache();
        cache.setRequestMatcher(new AndRequestMatcher(
                PATHS.matcher(HttpMethod.GET, "/**"),
                new NegatedRequestMatcher(PATHS.matcher("/api/**")),
                new NegatedRequestMatcher(PATHS.matcher("/favicon.*")),
                new NegatedRequestMatcher(new RequestHeaderRequestMatcher("X-Requested-With", "XMLHttpRequest")),
                notAccepting(MediaType.APPLICATION_JSON),
                notAccepting(MediaType.MULTIPART_FORM_DATA),
                notAccepting(MediaType.TEXT_EVENT_STREAM)));
        return cache;
    }

    /** 401 for the shared-chart API; the login form for everything else. */
    public static AuthenticationEntryPoint entryPoint() {
        return DelegatingAuthenticationEntryPoint.builder()
                .addEntryPointFor(new HttpStatusEntryPoint(HttpStatus.UNAUTHORIZED), sharedChartApi())
                .defaultEntryPoint(new LoginUrlAuthenticationEntryPoint("/login"))
                .build();
    }

    static RequestMatcher sharedChartApi() {
        return PATHS.matcher("/api/shared-chart/**");
    }

    private static RequestMatcher notAccepting(MediaType type) {
        MediaTypeRequestMatcher accepts = new MediaTypeRequestMatcher(new HeaderContentNegotiationStrategy(), type);
        accepts.setIgnoredMediaTypes(Set.of(MediaType.ALL));
        return new NegatedRequestMatcher(accepts);
    }
}
