package ru.trafficmarkering.config;

import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.security.web.util.matcher.AntPathRequestMatcher;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;

import java.util.Arrays;
import java.util.List;

@Configuration
@EnableWebSecurity
public class WebSecurityConfig {

    private final JwtAuthFilter jwtAuthFilter;
    @Value("${allowed.origins}")
    private List<String> allowedOrigins;

    public WebSecurityConfig(JwtAuthFilter jwtAuthFilter) {
        this.jwtAuthFilter = jwtAuthFilter;
    }

    @Bean
    public SecurityFilterChain securityFilterChain(HttpSecurity http, ModerationTrialAccess trials) throws Exception {
        String trialRole = trials.requiredRole().name();
        http
            .csrf(csrf -> csrf.disable())
            .cors(cors -> cors.configurationSource(corsConfigurationSource()))
            .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
            .authorizeHttpRequests(auth -> auth
                    .requestMatchers(HttpMethod.OPTIONS, "/**").permitAll()
                    // ── Доска объявлений и карточки: видны всем, даже неавторизованным ──
                    .requestMatchers("/api/public/**").permitAll()
                    .requestMatchers(HttpMethod.POST, "/api/auth/register", "/api/auth/request-code", "/api/auth/verify",
                            "/api/auth/telegram/start", "/api/auth/telegram/poll",
                            "/api/auth/telegram/webapp").permitAll()
                    // ── Межсервисные ручки: общий секрет SERVICE_JWT_TOKEN ──
                    .requestMatchers("/api/actuator/**").hasRole("SERVICE")
                    .requestMatchers("/api/tech/**").hasAnyRole("SERVICE", "ADMIN")
                    .requestMatchers("/api/social/callback/**").permitAll()
                    .requestMatchers(HttpMethod.GET, ModerationTrialAccess.PATH).hasRole(trialRole)
                    .requestMatchers(HttpMethod.POST, ModerationTrialAccess.PATH).hasRole(trialRole)
                    .requestMatchers(HttpMethod.DELETE, ModerationTrialAccess.PATH + "/{id}").hasRole(trialRole)
                    .requestMatchers("/api/superadmin/**").hasRole("SUPER_ADMIN")
                    .requestMatchers("/api/admin/promos", "/api/admin/promos/**").hasRole("SUPER_ADMIN")
                    .requestMatchers("/api/promos/**").hasAnyRole("CREATOR", "CUSTOMER")
                    .requestMatchers("/api/admin/**").hasRole("ADMIN")
                    // ADMIN управляет только выплатами креаторов. Остальные операции доступны финансистам.
                    .requestMatchers(HttpMethod.GET, "/api/finance/payouts", "/api/finance/payouts/{publicId}",
                            "/api/finance/payout-bot").hasAnyRole("ADMIN", "FINANCE_MANAGER")
                    .requestMatchers(HttpMethod.POST, "/api/finance/payout-bot/link",
                            "/api/finance/payout-bot/confirm").hasAnyRole("ADMIN", "FINANCE_MANAGER")
                    .requestMatchers(HttpMethod.DELETE, "/api/finance/payout-bot/link")
                            .hasAnyRole("ADMIN", "FINANCE_MANAGER")
                    .requestMatchers(HttpMethod.POST, "/api/finance/payouts/{publicId}/claim",
                            "/api/finance/payouts/{publicId}/release", "/api/finance/payouts/{publicId}/sent",
                            "/api/finance/payouts/{publicId}/reject", "/api/finance/payouts/trial",
                            "/api/finance/payouts/{publicId}/trial-sent", "/api/finance/payouts/{publicId}/trial-confirm")
                            .hasAnyRole("ADMIN", "FINANCE_MANAGER")
                    .requestMatchers("/api/finance/**").hasRole("FINANCE_MANAGER")
                    .requestMatchers("/api/files/transfer-proof/**").hasAnyRole("FINANCE_MANAGER", "CUSTOMER", "ADMIN")
                    .requestMatchers("/api/files/placement-proof/**").hasRole("CREATOR")
                    .requestMatchers("/api/files/stats-recording/**").hasRole("CREATOR")
                    .requestMatchers("/api/wallet/**").hasRole("CUSTOMER")
                    .requestMatchers("/api/earnings/**").hasRole("CREATOR")
                    .requestMatchers("/api/rating/**").authenticated()
                    .requestMatchers("/api/partner/**").hasAnyRole("CREATOR", "CUSTOMER")
                    // ── Пользовательские роли ──
                    .requestMatchers("/api/campaigns/**").hasAnyRole("CUSTOMER", "ADMIN")
                    .requestMatchers("/api/files/**").hasAnyRole("CUSTOMER", "ADMIN")
                    .requestMatchers("/api/applications/**").hasAnyRole("CREATOR", "CUSTOMER", "ADMIN")
                    .requestMatchers("/api/profile/**").hasAnyRole("CREATOR", "CUSTOMER", "ADMIN")
                    .requestMatchers("/api/social/**").hasAnyRole("CREATOR", "ADMIN")
                    .requestMatchers("/api/auth/me", "/api/auth/telegram/attach", "/api/auth/email").authenticated()
                    // ── Видео-студия: любой вошедший пользователь; вебхук Telegram проверяет свой секрет сам ──
                    .requestMatchers("/api/studio/**").authenticated()
                    .requestMatchers(HttpMethod.POST, "/api/telegram/webhook", "/api/telegram/moderation/webhook").permitAll()
                    .anyRequest().permitAll()
            )
            // Точка входа заведена ради актуатора: ему нужен 401 с JSON-телом, а не пустой 403.
            // Правило одно, поэтому Spring Security делает его точкой входа всей цепочки —
            // любой неавторизованный запрос получает 401 {"error":"invalid auth token"}.
            // Фронту это подходит: в приватной зоне он одинаково уводит на логин и с 401, и с 403
            .exceptionHandling(e -> e
                    .defaultAuthenticationEntryPointFor(unauthorizedEntryPoint(),
                            new AntPathRequestMatcher("/api/actuator/**")))
            .addFilterBefore(jwtAuthFilter, UsernamePasswordAuthenticationFilter.class);

        return http.build();
    }

    private AuthenticationEntryPoint unauthorizedEntryPoint() {
        return (request, response, exception) -> {
            response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
            response.setContentType(MediaType.APPLICATION_JSON_VALUE);
            response.getWriter().write("{\"error\":\"invalid auth token\"}");
        };
    }

    @Bean
    public CorsConfigurationSource corsConfigurationSource() {
        CorsConfiguration configuration = new CorsConfiguration();
        configuration.setAllowedOrigins(allowedOrigins);
        configuration.setAllowedMethods(Arrays.asList("GET", "POST", "PUT", "DELETE", "OPTIONS", "PATCH"));
        configuration.setAllowedHeaders(List.of("*"));
        configuration.setExposedHeaders(List.of("*"));
        configuration.setAllowCredentials(false); // Не требуется: токен ходит заголовком, не кукой

        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        source.registerCorsConfiguration("/**", configuration);
        return source;
    }
}
