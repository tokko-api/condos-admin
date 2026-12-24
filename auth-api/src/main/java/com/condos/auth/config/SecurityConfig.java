package com.condos.auth.config;

import com.condos.shared.security.InternalSecretFilter;
import com.condos.shared.security.PasswordPolicy;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;

import java.util.List;
import java.util.Map;

@Configuration
@EnableMethodSecurity
public class SecurityConfig {

    static final String USER_PEER = "INTERNAL_AUTH_USER_SECRET";

    @Bean
    SecurityFilterChain api(HttpSecurity http,
                            @Value("${internal.auth-user.secret:}") String internalSecret,
                            @Value("${internal.auth-tenant.secret:}") String tenantSecret,
                            @Value("${internal.auth-board.secret:}") String boardSecret,
                            @Value("${internal.auth-billing.secret:}") String billingSecret,
                            @Value("${springdoc.api-docs.enabled:true}") boolean apiDocsEnabled,
                            com.condos.shared.security.JwtService jwt) throws Exception {
        // S2-02 / A5: falla al arrancar si INTERNAL_AUTH_USER_SECRET falta o tiene < 24 bytes.
        // S4-02: un secreto por par (user, tenant, board, billing → auth-api), todos obligatorios.
        var internalFilter = InternalSecretFilter.ofPeers(Map.of(
                USER_PEER, internalSecret,
                "INTERNAL_AUTH_TENANT_SECRET", tenantSecret,
                "INTERNAL_AUTH_BOARD_SECRET", boardSecret,
                "INTERNAL_AUTH_BILLING_SECRET", billingSecret));
        http
                .csrf(csrf -> csrf.disable())
                .cors(Customizer.withDefaults())
                .sessionManagement(sm -> sm.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .exceptionHandling(ex -> ex
                        .authenticationEntryPoint((req, res, e) -> res.sendError(HttpServletResponse.SC_UNAUTHORIZED))
                        .accessDeniedHandler((req, res, e) -> res.sendError(HttpServletResponse.SC_FORBIDDEN))
                )
                .authorizeHttpRequests(reg -> reg
                        .requestMatchers(HttpMethod.OPTIONS, "/**").permitAll()
                        .requestMatchers(HttpMethod.POST, "/condos/api/auth/login").permitAll()
                        .requestMatchers(HttpMethod.GET, "/condos/api/auth/ping").permitAll()
                        .requestMatchers(HttpMethod.GET,  "/condos/api/auth/me").permitAll()
                        // S2-02 / A5: internos solo con X-Internal-Secret válido (lo valida el filtro);
                        // un interno bajo el prefijo público queda denegado por defensa en profundidad.
                        // S4-02: la versión de cuenta la consulta cualquier par; el resto de /internal/** solo user-api.
                        .requestMatchers(HttpMethod.GET, "/internal/accounts/*/version").hasAuthority(InternalSecretFilter.AUTHORITY)
                        .requestMatchers("/internal/**").hasAuthority(InternalSecretFilter.peerAuthority(USER_PEER))
                        .requestMatchers("/condos/api/*/internal/**").denyAll()
                        .requestMatchers("/actuator/health").permitAll()
                        // S2-11 (S2-SEC-04): Swagger solo si springdoc está activo; en prod
                        // (application-prod.yml lo apaga) queda denegado también en Spring, no solo en Traefik.
                        .requestMatchers(
                                "/swagger-ui.html",
                                "/swagger-ui/**",
                                "/v3/api-docs",
                                "/v3/api-docs/**"
                        ).access((authn, ctx) -> new org.springframework.security.authorization.AuthorizationDecision(apiDocsEnabled))
                        // El controller valida el JWT y la regla de SEC-06 (S3-12) en AccountManagementService.
                        .requestMatchers(HttpMethod.PATCH, "/condos/api/auth/users/**").permitAll()
                        .requestMatchers(HttpMethod.PATCH, "/condos/api/auth/me/password").permitAll()
                        // S12-02/03: públicos (sin sesión); el servicio limita por IP/correo y valida el token.
                        .requestMatchers(HttpMethod.POST, "/condos/api/auth/password/forgot",
                                "/condos/api/auth/password/token/check", "/condos/api/auth/password/reset",
                                "/condos/api/auth/password/invite/accept").permitAll()
                        // S12-04: el controller valida el JWT (como /me).
                        .requestMatchers(HttpMethod.POST, "/condos/api/auth/me/privacy-acceptance").permitAll()
                        .anyRequest().authenticated()
                )
                .addFilterBefore(internalFilter, UsernamePasswordAuthenticationFilter.class)
                // S12-06 (S12-REV-02): en auth-api solo es "de negocio" la administración de cuentas de otros; /me,
                // aceptar el aviso, cambiar la propia contraseña, login, recuperación e invitación quedan fuera.
                .addFilterAfter(com.condos.shared.security.PrivacyAcceptanceFilter.forPaths(jwt, "/condos/api/auth/users/"),
                        UsernamePasswordAuthenticationFilter.class);
        // Nota: auth-api no necesita validar JWT de terceros; /auth/me sí parsea JWT con JwtService.
        return http.build();
    }

    /**
     * S4-01 (ARQ-28): desde Spring Security 6.5 BCrypt lanza {@code IllegalArgumentException} con contraseñas de
     * más de 72 bytes. Al cifrar, {@code PasswordPolicy} ya las rechazó con 400; al comparar (login, contraseña
     * actual) una contraseña así nunca puede coincidir, así que responde {@code false} (401) en vez de un 500.
     */
    @Bean
    PasswordEncoder passwordEncoder() {
        var bcrypt = new BCryptPasswordEncoder();
        return new PasswordEncoder() {
            @Override
            public String encode(CharSequence raw) {
                return bcrypt.encode(raw);
            }

            @Override
            public boolean matches(CharSequence raw, String encoded) {
                if (raw != null && PasswordPolicy.exceedsMaxBytes(raw.toString())) return false;
                return bcrypt.matches(raw, encoded);
            }

            @Override
            public boolean upgradeEncoding(String encoded) {
                return bcrypt.upgradeEncoding(encoded);
            }
        };
    }
}