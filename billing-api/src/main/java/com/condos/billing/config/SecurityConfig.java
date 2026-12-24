package com.condos.billing.config;

import com.condos.billing.api.internal.InternalFinancialMonthController;
import com.condos.shared.security.InternalSecretFilter;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.authentication.configuration.AuthenticationConfiguration;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.AnonymousAuthenticationFilter;
import org.springframework.security.web.authentication.HttpStatusEntryPoint;

@Configuration
@EnableMethodSecurity // S1-01: sin esto los @PreAuthorize se ignoraban
public class SecurityConfig {

    private final JwtAuthFilter jwtAuthFilter;

    public SecurityConfig(JwtAuthFilter jwtAuthFilter) {
        this.jwtAuthFilter = jwtAuthFilter;
    }

    @Bean
    public SecurityFilterChain securityFilterChain(HttpSecurity http,
                                                   @Value("${internal.billing-board.secret:}") String boardSecret,
                                                   com.condos.shared.security.JwtService jwt) throws Exception {
        // S11-06 (BE-11.6-1): primer endpoint interno de billing (board-api -> billing-api, reporte financiero). Falla al
        // arrancar si INTERNAL_BILLING_BOARD_SECRET falta o tiene < 24 bytes; comparación en tiempo constante.
        var internalFilter = InternalSecretFilter.ofPeers(java.util.Map.of(InternalFinancialMonthController.PEER, boardSecret));
        http
                .csrf(csrf -> csrf.disable())
                .cors(Customizer.withDefaults())
                .sessionManagement(sm -> sm.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .requestCache(rc -> rc.disable())
                .securityContext(sc -> sc.requireExplicitSave(false))
                .exceptionHandling(eh -> eh.authenticationEntryPoint(new HttpStatusEntryPoint(HttpStatus.UNAUTHORIZED)))

                .authorizeHttpRequests(auth -> auth
                        .requestMatchers(HttpMethod.OPTIONS, "/**").permitAll()
                        // S2-11 (S2-SEC-04): solo health; el resto de /actuator queda autenticado (y en prod no se expone)
                        .requestMatchers("/health", "/actuator/health", "/actuator/health/**").permitAll()
                        // S11-06: internos solo con el secreto del par board-api; Traefik no enruta /internal.
                        .requestMatchers(HttpMethod.GET, "/internal/billing/boards/*/financial-month")
                                .hasAuthority(InternalSecretFilter.peerAuthority(InternalFinancialMonthController.PEER))
                        .requestMatchers("/internal/**", "/internal").denyAll()
                        .requestMatchers("/condos/api/*/internal/**").denyAll()
                        .anyRequest().authenticated()
                )

                .addFilterBefore(internalFilter, AnonymousAuthenticationFilter.class)
                .addFilterBefore(jwtAuthFilter, AnonymousAuthenticationFilter.class)
                // S12-06 (S12-REV-02): sin aceptar el aviso de privacidad vigente -> 403 PRIVACY_NOT_ACCEPTED.
                .addFilterAfter(com.condos.shared.security.PrivacyAcceptanceFilter.forBusinessApis(jwt), JwtAuthFilter.class);

        return http.build();
    }

    @Bean
    public AuthenticationManager authenticationManager(AuthenticationConfiguration cfg) throws Exception {
        return cfg.getAuthenticationManager();
    }
}
