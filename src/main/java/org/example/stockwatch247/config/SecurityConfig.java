package org.example.stockwatch247.config;

import org.example.stockwatch247.security.RateLimitFilter;
import org.example.stockwatch247.security.RequestRateLimiter;
import org.example.stockwatch247.security.RequestBodySizeLimitFilter;
import org.example.stockwatch247.security.CspNonceFilter;
import org.example.stockwatch247.security.AbsoluteSessionTimeoutFilter;
import org.example.stockwatch247.security.AccountSessionValidationFilter;
import org.example.stockwatch247.security.MfaAuthenticationSuccessHandler;
import org.example.stockwatch247.security.SignInRequests;
import jakarta.servlet.DispatcherType;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.header.writers.ReferrerPolicyHeaderWriter;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.context.SecurityContextHolderFilter;

import java.time.Duration;

import static org.springframework.security.config.Customizer.withDefaults;

@Configuration
@EnableWebSecurity
public class SecurityConfig {
    private final boolean requireHttps;
    private final int serverPort;
    private final int httpsRedirectPort;
    private final long absoluteSessionTimeoutSeconds;
    private final long maximumJsonBodyBytes;
    private final RequestRateLimiter requestRateLimiter;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.example.stockwatch247.security.KnownDeviceCookies knownDevices;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.example.stockwatch247.service.LoginThrottleNotices loginThrottleNotices;

    public SecurityConfig(@Value("${security.require-https:false}") boolean requireHttps,
                           @Value("${server.port:8080}") int serverPort,
                           @Value("${security.https-redirect-port:443}") int httpsRedirectPort,
                           @Value("${security.session.absolute-timeout-seconds:43200}") long absoluteSessionTimeoutSeconds,
                           @Value("${security.request.max-json-body-bytes:65536}") long maximumJsonBodyBytes,
                           RequestRateLimiter requestRateLimiter) {
        this.requireHttps = requireHttps;
        this.serverPort = serverPort;
        this.httpsRedirectPort = httpsRedirectPort;
        this.absoluteSessionTimeoutSeconds = absoluteSessionTimeoutSeconds;
        this.maximumJsonBodyBytes = maximumJsonBodyBytes;
        this.requestRateLimiter = requestRateLimiter;
    }

    @Bean
    public SecurityFilterChain securityFilterChain(HttpSecurity http,
                                                   MfaAuthenticationSuccessHandler mfaSuccessHandler,
                                                   AccountSessionValidationFilter accountSessionFilter) throws Exception {
        http
                .authorizeHttpRequests(auth -> auth
                        // 0. Error pages render for everyone, so a signed-out visitor with a broken
                        // link sees what went wrong instead of being sent to the login form.
                        .dispatcherTypeMatchers(DispatcherType.ERROR).permitAll()
                        // 1. Public Routes (Added /login here explicitly)
                        .requestMatchers("/error", "/", "/index.html", "/css/**", "/js/**", "/i18n/**", "/webjars/**",
                                "/images/**", "/signup", "/login", "/login/2fa", "/login/2fa/cancel", "/verify-email", "/resend-verification",
                                "/forgot-password", "/reset-password", "/cancel-account-deletion", "/about",
                                "/email/unsubscribe",
                                // A shared chart's shell: no data, and its script calls the API only once signed in.
                                "/shared-chart",
                                // The installable app: browsers fetch the manifest without cookies.
                                "/manifest.webmanifest", "/sw.js", "/icons/**", "/offline").permitAll()

                        // 2. Protected Routes (Added /stock/** here for the new stock page)
                        .requestMatchers("/home", "/stock/**", "/api/**").authenticated()

                        // 3. Catch-all safety net
                        .anyRequest().authenticated()
                )
                // Mailbox providers send the one-click unsubscribe POST (RFC 8058) without a session or
                // token; the signed link itself authorizes it, so only that path skips CSRF.
                .csrf(csrf -> csrf.ignoringRequestMatchers("/email/unsubscribe"))
                .formLogin(form -> form
                        .loginPage("/login")
                        .usernameParameter("email")
                        .successHandler(mfaSuccessHandler)
                        .permitAll()
                )
                .logout(logout -> logout
                        .logoutUrl("/logout")
                        .logoutSuccessUrl("/")
                        .invalidateHttpSession(true)
                        .clearAuthentication(true)
                        .deleteCookies("JSESSIONID")
                        .permitAll()
                )
                // Remember pages, never API calls, for the return after sign-in; the shared-chart API answers 401
                // instead of redirecting to the login form (docs/charting-multichart-replay-sharing-plan.md §7, N1).
                .requestCache(cache -> cache.requestCache(SignInRequests.pageCache()))
                .exceptionHandling(errors -> errors.authenticationEntryPoint(SignInRequests.entryPoint()))
                .sessionManagement(session -> session
                        .sessionFixation(fixation -> fixation.migrateSession())
                )
                .headers(headers -> headers
                        .referrerPolicy(referrer -> referrer
                                .policy(ReferrerPolicyHeaderWriter.ReferrerPolicy.SAME_ORIGIN))
                        .permissionsPolicyHeader(permissions -> permissions.policy(
                                "camera=(), microphone=(), geolocation=(), payment=(), usb=()"))
                )
                .addFilterAfter(new AbsoluteSessionTimeoutFilter(
                        Duration.ofSeconds(Math.max(300L, absoluteSessionTimeoutSeconds))), SecurityContextHolderFilter.class)
                .addFilterAfter(accountSessionFilter, AbsoluteSessionTimeoutFilter.class)
                .addFilterAfter(new RateLimitFilter(requestRateLimiter, knownDevices,
                        account -> { if (loginThrottleNotices != null) loginThrottleNotices.accountLimitReached(account); }),
                        AccountSessionValidationFilter.class)
                .addFilterAfter(new RequestBodySizeLimitFilter(maximumJsonBodyBytes), RateLimitFilter.class)
                .addFilterAfter(new CspNonceFilter(), RequestBodySizeLimitFilter.class);

        if (requireHttps) {
            http.portMapper(portMapper -> {
                portMapper.http(80).mapsTo(httpsRedirectPort);
                if (serverPort != 80) {
                    portMapper.http(serverPort).mapsTo(httpsRedirectPort);
                }
            });
            http.redirectToHttps(withDefaults());
        }

        return http.build();
    }

    @Bean
    public org.springframework.boot.web.servlet.FilterRegistrationBean<AccountSessionValidationFilter> accountFilterRegistration(
            AccountSessionValidationFilter filter) {
        var registration = new org.springframework.boot.web.servlet.FilterRegistrationBean<>(filter);
        registration.setEnabled(false);
        return registration;
    }

    @Bean
    public PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }
}
