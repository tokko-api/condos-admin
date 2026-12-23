package com.condos.user.config;

import com.condos.shared.security.InternalSecretFilter;
import com.condos.shared.security.JwtService;
import org.springframework.beans.factory.annotation.Value;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.Jws;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.HttpStatusEntryPoint;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.web.filter.OncePerRequestFilter;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

@Configuration
@EnableMethodSecurity // S1-01: sin esto los @PreAuthorize se ignoraban
public class SecurityConfig {

    private final JwtService jwtService;

    static final String AUTH_PEER = "INTERNAL_AUTH_USER_SECRET";
    static final String BOARD_PEER = "INTERNAL_USER_BOARD_SECRET"; // S8 (BE-8.7)

    public SecurityConfig(JwtService jwtService) {
        this.jwtService = jwtService;
    }

    @Bean
    public SecurityFilterChain filterChain(HttpSecurity http, JwtService jwt,
                                           @Value("${internal.auth-user.secret:}") String internalSecret,
                                           @Value("${internal.user-board.secret:}") String boardSecret) throws Exception {
        // S2-02 / A5: falla al arrancar si INTERNAL_AUTH_USER_SECRET falta o tiene < 24 bytes.
        // S8 (BE-8.7): segundo par board-api -> user-api, SOLO para GET /internal/users/names.
        var internalFilter = InternalSecretFilter.ofPeers(java.util.Map.of(
                AUTH_PEER, internalSecret,
                BOARD_PEER, boardSecret));
        http.csrf(csrf -> csrf.disable());
        http.cors(Customizer.withDefaults());
        // S1-16 / S1-SEC-15: token ausente/expirado → 401 (como board y billing), no 403.
        http.exceptionHandling(eh -> eh.authenticationEntryPoint(new HttpStatusEntryPoint(HttpStatus.UNAUTHORIZED)));

        http.authorizeHttpRequests(auth -> auth
                .requestMatchers(HttpMethod.OPTIONS, "/**").permitAll()
                .requestMatchers("/actuator/health").permitAll()   // healthcheck de Docker (igual que las otras APIs)
                // S2-02 / A5 / SEC-07: internos solo con X-Internal-Secret válido (InternalSecretFilter)
                .requestMatchers(HttpMethod.GET, "/internal/users/names").hasAuthority(InternalSecretFilter.peerAuthority(BOARD_PEER))
                // S10-03 (ARQ-68): board-api valida que la cuenta a la que da acceso a una unidad sea CONDOMINO de la org
                .requestMatchers(HttpMethod.GET, "/internal/users/condominos").hasAuthority(InternalSecretFilter.peerAuthority(BOARD_PEER))
                .requestMatchers("/internal/**").hasAuthority(InternalSecretFilter.peerAuthority(AUTH_PEER))
                .requestMatchers("/condos/api/*/internal/**").denyAll()
                .anyRequest().authenticated()                  // el resto con JWT
        );

        // El filtro interno va primero; el de JWT solo actúa si hay "Authorization: Bearer".
        http.addFilterBefore(internalFilter, UsernamePasswordAuthenticationFilter.class);
        http.addFilterBefore(new OncePerRequestFilter() {
            @Override
            protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain fc)
                    throws IOException, ServletException {
                String h = req.getHeader("Authorization");
                if (h != null && h.startsWith("Bearer ")) {
                    try {
                        var jws   = jwt.parse(h.substring(7));
                        var body  = jws.getPayload();
                        var userId = body.getSubject();

                        // opcional: derivamos roles raíz por conveniencia
                        @SuppressWarnings("unchecked")
                        var orgsClaim = (List<Map<String, Object>>) body.get("orgs");
                        var rolesRoot = orgsClaim == null ? List.of() :
                                orgsClaim.stream().map(m -> String.valueOf(m.get("role"))).distinct().toList();

                        var auths = new ArrayList<GrantedAuthority>();
                        auths.add(new SimpleGrantedAuthority("ROLE_USER"));
                        if (rolesRoot.contains("SUPERADMIN")) {
                            auths.add(new SimpleGrantedAuthority("ROLE_SUPERADMIN"));
                        }

                        var auth = new UsernamePasswordAuthenticationToken(userId, null, auths);

                        // 👇 IMPORTANTE: copiar orgs a details para JwtAuth.orgs(...)
                        Map<String,Object> details = new HashMap<>();
                        details.put("email", body.get("email"));
                        details.put("orgs",  orgsClaim);        // <-- aquí
                        details.put("ver",   body.get("ver"));
                        details.put("roles", rolesRoot);        // opcional
                        auth.setDetails(details);

                        SecurityContextHolder.getContext().setAuthentication(auth);
                    } catch (Exception e) {
                        SecurityContextHolder.clearContext();
                    }
                }
                fc.doFilter(req, res);
            }
        }, UsernamePasswordAuthenticationFilter.class);
        // S12-06 (S12-REV-02): sin aceptar el aviso de privacidad vigente -> 403 PRIVACY_NOT_ACCEPTED (después del JWT).
        http.addFilterAfter(com.condos.shared.security.PrivacyAcceptanceFilter.forBusinessApis(jwt), UsernamePasswordAuthenticationFilter.class);

        return http.build();
    }

    /**
     * Filtro JWT simple: valida el token en Authorization: Bearer <token>
     */
    static class JwtAuthFilter extends OncePerRequestFilter {

        private final JwtService jwtService;

        JwtAuthFilter(JwtService jwtService) {
            this.jwtService = jwtService;
        }

        @Override
        protected void doFilterInternal(HttpServletRequest request,
                                        HttpServletResponse response,
                                        FilterChain filterChain)
                throws ServletException, IOException {

            String header = request.getHeader(HttpHeaders.AUTHORIZATION);
            if (header != null && header.startsWith("Bearer ")) {
                String token = header.substring(7);
                try {
                    Jws<Claims> jws = jwtService.parse(token);
                    Claims claims = jws.getPayload();

                    String userId = claims.getSubject();

                    // 1️⃣ Crea Authorities desde los roles del JWT
                    List<SimpleGrantedAuthority> authorities = new java.util.ArrayList<>();
                    authorities.add(new SimpleGrantedAuthority("ROLE_USER"));

                    Object rolesObj = claims.get("roles");
                    if (rolesObj instanceof java.util.Collection<?> col) {
                        for (Object r : col) {
                            String role = String.valueOf(r).toUpperCase();
                            authorities.add(new SimpleGrantedAuthority("ROLE_" + role));
                        }
                    } else if (rolesObj != null) {
                        authorities.add(new SimpleGrantedAuthority("ROLE_" + rolesObj.toString().toUpperCase()));
                    }

                    // 2️⃣ Construye la autenticación
                    var auth = new UsernamePasswordAuthenticationToken(userId, null, authorities);

                    // 3️⃣ Inserta los claims que usará JwtAuth
                    Map<String, Object> details = new java.util.HashMap<>();
                    details.put("orgs", claims.get("orgs"));
                    details.put("roles", claims.get("roles"));
                    details.put("email", claims.get("email"));
                    auth.setDetails(details);

                    // 4️⃣ Coloca la autenticación en el contexto
                    SecurityContextHolder.getContext().setAuthentication(auth);

                } catch (Exception ex) {
                    SecurityContextHolder.clearContext();
                }
            }

            filterChain.doFilter(request, response);
        }
    }
}