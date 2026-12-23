package in.apnidukan.common.security;

import in.apnidukan.common.config.KiranaSwitch;
import in.apnidukan.common.web.KiranaSwitchFilter;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;
import org.springframework.web.filter.CorsFilter;

import java.io.IOException;
import java.util.Arrays;
import java.util.List;

/**
 * Who may call what:
 * - sign-in endpoints (OTP, refresh, logout, recovery) are open, and so is the support inbox (POST
 *   /api/v1/helpdesk/inbound), which checks the Email Worker's signature itself, and the support number's WhatsApp
 *   webhook (GET and POST /api/v1/helpdesk/whatsapp/webhook), which checks Meta's verify token and signature;
 * - the salon web page's data (GET /api/v1/web/salons/{id}) is for our website's server, which sends its secret
 *   (WebPageDoor);
 * - everything else needs a valid access token;
 * - /api/v1/admin/** additionally needs an admin (field team) account;
 * - while kirana is switched off, the kirana API answers 404 KIRANA_OFF to everyone, before the token is looked at
 *   (KiranaSwitchFilter).
 * No server sessions and no cookies: every request carries its token, so CSRF protection isn't needed.
 */
@Configuration
public class SecurityConfig {

    @Bean
    public SecurityFilterChain securityFilterChain(HttpSecurity http, JwtService jwt,
                                                   SessionRevocations revocations, KiranaSwitch kirana)
            throws Exception {
        http
                .csrf(csrf -> csrf.disable())
                .cors(Customizer.withDefaults())
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .formLogin(f -> f.disable())
                .httpBasic(b -> b.disable())
                .logout(l -> l.disable())
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers(HttpMethod.OPTIONS, "/**").permitAll()
                        .requestMatchers(HttpMethod.POST,
                                "/api/v1/auth/otp/send",
                                "/api/v1/auth/otp/verify",
                                "/api/v1/auth/refresh",
                                "/api/v1/auth/logout",
                                "/api/v1/auth/recover/start",
                                "/api/v1/auth/recover/complete",
                                // Signed by the Email Worker (HMAC), checked by InboundEmailController
                                "/api/v1/helpdesk/inbound",
                                // Signed by Meta (X-Hub-Signature-256) or the BSP's shared secret, checked by
                                // WhatsAppWebhook
                                "/api/v1/helpdesk/whatsapp/webhook",
                                // MSG91's WhatsApp webhook: our secret in X-Clozest-Webhook-Secret, checked by Msg91Webhook
                                "/api/v1/webhooks/msg91/whatsapp",
                                // Signed by Razorpay (HMAC), checked by SubscriptionService.webhook
                                "/api/v1/payments/razorpay/webhook",
                                // Signed by RazorpayX (HMAC), checked by KiranaPaymentEvents.payoutEvent
                                "/api/v1/payments/razorpayx/webhook",
                                // Google Play's notifications (Pub/Sub push): the address's secret, checked by
                                // PlaySubscriptions.notification
                                "/api/v1/payments/google-play/notifications",
                                // CI after a merge: the app's release token, checked by AppReleases
                                "/api/v1/app-releases/*",
                                "/api/v1/app-releases/*/*/publish").permitAll()
                        // Meta's subscription check (the verify token, checked by WhatsAppWebhook)
                        .requestMatchers(HttpMethod.GET, "/api/v1/helpdesk/whatsapp/webhook").permitAll()
                        .requestMatchers("/error").permitAll()
                        .requestMatchers(HttpMethod.GET, "/actuator/health").permitAll()
                        // The Play Store apps ask on every start, before anyone signs in (AppUpdatesController)
                        .requestMatchers(HttpMethod.GET, "/api/v1/app-updates/*").permitAll()
                        // The salon web page, read by our website's server only: its secret, checked by WebPageDoor
                        .requestMatchers(HttpMethod.GET, "/api/v1/web/salons/*").permitAll()
                        .requestMatchers("/api/v1/admin/**").hasRole("ADMIN")
                        .anyRequest().authenticated())
                .exceptionHandling(e -> e
                        .authenticationEntryPoint((request, response, ex) -> {
                            Object reason = request.getAttribute(JwtAuthFilter.AUTH_ERROR);
                            if ("TOKEN_EXPIRED".equals(reason)) {
                                writeError(response, 401, "TOKEN_EXPIRED", "Your session has expired. Refresh it.");
                            } else if ("SIGNED_OUT".equals(reason)) {
                                writeError(response, 401, "SIGNED_OUT", "You were signed out. Sign in again.");
                            } else if ("INVALID_TOKEN".equals(reason)) {
                                writeError(response, 401, "INVALID_TOKEN", "Sign in again.");
                            } else {
                                writeError(response, 401, "NOT_SIGNED_IN", "Sign in first.");
                            }
                        })
                        .accessDeniedHandler((request, response, ex) ->
                                writeError(response, 403, "FORBIDDEN", "You are not allowed to do this.")))
                // Right after CORS (the answer is readable in a browser), before the token is read: see the filter
                .addFilterAfter(new KiranaSwitchFilter(kirana), CorsFilter.class)
                .addFilterBefore(new JwtAuthFilter(jwt, revocations), UsernamePasswordAuthenticationFilter.class);
        return http.build();
    }

    /** Which browser addresses (the shop app) may call this API. From app.cors.allowed-origins, comma-separated. */
    @Bean
    public CorsConfigurationSource corsConfigurationSource(@Value("${app.cors.allowed-origins}") String origins) {
        CorsConfiguration cors = new CorsConfiguration();
        cors.setAllowedOrigins(Arrays.stream(origins.split(",")).map(String::trim).filter(o -> !o.isEmpty()).toList());
        cors.setAllowedMethods(List.of("GET", "POST", "PUT", "PATCH", "DELETE", "OPTIONS"));
        // If-None-Match / ETag: the apps ask "changed since?" when they refresh (EtagConfig)
        cors.setAllowedHeaders(List.of("Authorization", "Content-Type", "Idempotency-Key", "If-None-Match",
                "X-Clozest-Client"));
        cors.setExposedHeaders(List.of("Retry-After", "ETag"));
        cors.setAllowCredentials(false);
        cors.setMaxAge(3600L);
        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        source.registerCorsConfiguration("/**", cors);
        return source;
    }

    /** Stops Spring Boot from creating its default "user" with a generated password: we only use phone OTP. */
    @Bean
    public UserDetailsService noPasswordUsers() {
        return username -> {
            throw new UsernameNotFoundException(username);
        };
    }

    private static void writeError(HttpServletResponse response, int status, String code, String message)
            throws IOException {
        response.setStatus(status);
        response.setContentType("application/json");
        response.setCharacterEncoding("UTF-8");
        response.getWriter().write("{\"code\":\"" + code + "\",\"message\":\"" + message + "\",\"details\":{}}");
    }
}
