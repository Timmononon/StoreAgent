package storeagent.identity;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.*;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.AnonymousAuthenticationFilter;
import org.springframework.web.cors.*;

@Configuration
class SecurityConfig {
  @Bean
  SecurityFilterChain web(
      HttpSecurity http,
      Sessions sessions,
      AbuseLimits limits,
      ObjectMapper json,
      @Value("${DIRECTORY_PORT}") int port,
      @Value("${DIRECTORY_KEY}") String directoryKey,
      @Value("${METRICS_READ_KEY:}") String metricsKey,
      @Value("${CORS_ORIGINS:}") String configured,
      @Value("${CORS_ALLOW_CREDENTIALS:false}") boolean credentials)
      throws Exception {
    Set<String> origins = new HashSet<>();
    for (String s : configured.split(",")) {
      if (!s.isBlank()) {
        if (s.contains("*")
            || (credentials
                && !s.strip()
                    .matches("https://[^/?#]+|http://(localhost|127\\.0\\.0\\.1)(:[0-9]+)?")))
          throw new IllegalStateException("Origin must be explicit");
        origins.add(s.strip());
      }
    }
    CorsConfiguration cors = new CorsConfiguration();
    cors.setAllowedOrigins(List.copyOf(origins));
    cors.setAllowCredentials(credentials);
    cors.setAllowedMethods(List.of("GET", "HEAD", "POST", "PUT", "PATCH", "DELETE", "OPTIONS"));
    cors.setAllowedHeaders(
        List.of("Content-Type", "Authorization", "Last-Event-ID", "X-Request-ID"));
    cors.setExposedHeaders(
        List.of(
            "X-Request-ID",
            "X-Run-ID",
            "X-Thread-Version",
            "RateLimit-Limit",
            "RateLimit-Remaining",
            "RateLimit-Reset",
            "Retry-After"));
    UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
    source.registerCorsConfiguration("/**", cors);
    http.cors(c -> c.configurationSource(source))
        .csrf(c -> c.disable())
        .requestCache(c -> c.disable())
        .formLogin(c -> c.disable())
        .httpBasic(c -> c.disable())
        .logout(c -> c.disable())
        .sessionManagement(c -> c.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
        .headers(
            h ->
                h.addHeaderWriter(
                    (rq, rs) -> {
                      rs.setHeader("Referrer-Policy", "no-referrer");
                      rs.setHeader(
                          "Permissions-Policy",
                          "camera=(), geolocation=(), microphone=(), payment=(), usb=()");
                      if (rq.getRequestURI().equals("/")
                          || rq.getRequestURI().equals("/index.html"))
                        rs.setHeader(
                            "Content-Security-Policy",
                            "default-src 'self'; base-uri 'self'; object-src 'none';"
                                + " frame-ancestors 'none'; form-action 'self'; script-src 'self';"
                                + " style-src 'self' 'unsafe-inline'; img-src 'self' data: blob:;"
                                + " font-src 'self' data:; connect-src 'self'");
                    }))
        .authorizeHttpRequests(
            a ->
                a.dispatcherTypeMatchers(
                        jakarta.servlet.DispatcherType.ERROR,
                        jakarta.servlet.DispatcherType.FORWARD)
                    .permitAll()
                    .requestMatchers(
                        "/internal/**",
                        "/",
                        "/index.html",
                        "/assets/**",
                        "/favicon.ico",
                        "/health/live",
                        "/health/ready",
                        "/docs",
                        "/redoc",
                        "/openapi.json",
                        "/auth/register",
                        "/auth/login",
                        "/auth/logout",
                        "/auth/refresh")
                    .permitAll()
                    .requestMatchers(
                        "/v1/admin/users",
                        "/v1/admin/users/**",
                        "/v1/admin/operations/**",
                        "/v1/rag-evaluations",
                        "/v1/rag-evaluations/**",
                        "/v1/models/evaluation/connection")
                    .hasRole("admin")
                    .requestMatchers(
                        "/auth/me", "/auth/logout-all", "/v1/**", "/documents", "/documents/**")
                    .authenticated()
                    .anyRequest()
                    .denyAll())
        .exceptionHandling(
            e ->
                e.authenticationEntryPoint(
                        (rq, rs, ex) -> EdgeGuard.error(rs, json, PublicFailure.unauthorized()))
                    .accessDeniedHandler(
                        (rq, rs, ex) -> EdgeGuard.error(rs, json, PublicFailure.forbidden())))
        .addFilterBefore(
            new EdgeGuard(
                sessions,
                limits,
                json,
                port,
                directoryKey,
                metricsKey,
                credentials ? origins : Set.of()),
            AnonymousAuthenticationFilter.class);
    return http.build();
  }
}
