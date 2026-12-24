package com.condos.board.config;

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
                                                   @Value("${internal.board.secret:}") String internalSecret,
                                                   com.condos.shared.security.JwtService jwt) throws Exception {
        // S2-06 / A5: falla al arrancar si INTERNAL_BOARD_SECRET falta o tiene < 24 bytes (fail-closed).
        var internalFilter = InternalSecretFilter.of("INTERNAL_BOARD_SECRET", internalSecret);
        http
                .csrf(csrf -> csrf.disable())
                .cors(Customizer.withDefaults())

                // 🔐 API stateless y sin request cache (adiós “Saved request … to session”)
                .sessionManagement(sm -> sm.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .requestCache(rc -> rc.disable())
                .securityContext(sc -> sc.requireExplicitSave(false))
                .exceptionHandling(eh -> eh.authenticationEntryPoint(new HttpStatusEntryPoint(HttpStatus.UNAUTHORIZED)))

                .authorizeHttpRequests(auth -> auth
                        .requestMatchers(HttpMethod.OPTIONS, "/**").permitAll()   // ⬅️ preflight CORS
                        // S2-11 (S2-SEC-04): solo health; el resto de /actuator queda autenticado (y en prod no se expone)
                        .requestMatchers("/health", "/actuator/health", "/actuator/health/**").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/health").permitAll()

                        // S2-06 / A5: internos solo con X-Internal-Secret válido (regla explícita, sin permitAll)
                        .requestMatchers("/internal/**").hasAuthority(InternalSecretFilter.AUTHORITY)
                        .requestMatchers("/condos/api/*/internal/**").denyAll()

                        // --- FILES (S2-04: subida multipart con key del servidor; GET con autorización por key) ---
                        .requestMatchers(HttpMethod.GET,  "/condos/api/files/**").authenticated()
                        .requestMatchers(HttpMethod.POST, "/condos/api/files").authenticated()

                        .requestMatchers(HttpMethod.GET, "/condos/api/board/reports/**").authenticated()
                        .requestMatchers(HttpMethod.GET, "/condos/api/board/reports").authenticated()
                        .requestMatchers(HttpMethod.GET, "/condos/api/board/tasks/stats/**").authenticated()

                        // ⚠️ con boardId en la ruta
                        .requestMatchers(HttpMethod.POST,
                                "/condos/api/board/*/tasks/*/attachments/complete"
                        ).authenticated()

                        .requestMatchers(HttpMethod.POST, "/condos/api/board/boards/**").authenticated()
                        .requestMatchers("/condos/api/board/**").authenticated()
                        .anyRequest().authenticated()
                )

                // ⬅️ MUY IMPORTANTE: tu filtro antes del AnonymousAuthenticationFilter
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