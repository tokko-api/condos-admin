package com.condos.tenant.config;

import com.condos.shared.security.JwtService;
import io.jsonwebtoken.JwtException;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Lee el formato NUEVO de JWT emitido por auth-api:
 * claims { email, orgs: [{orgId, role}], ver }.
 * Deja en auth.getDetails() un Map con clave "orgs" (lista de {orgId, role}),
 * que es lo que espera {@link com.condos.tenant.security.JwtAuth}.
 * Mismo patrón que board-api/config/JwtAuthFilter (S1-01).
 */
@Component
public class JwtAuthFilter extends OncePerRequestFilter {

    private final JwtService jwt;

    public JwtAuthFilter(JwtService jwt) {
        this.jwt = jwt;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain)
            throws ServletException, IOException {

        var header = req.getHeader("Authorization");
        if (header != null && header.startsWith("Bearer ")) {
            try {
                var jws = jwt.parse(header.substring(7));
                var userId = jws.getPayload().getSubject();

                List<JwtService.OrgRole> orgRoles = jwt.extractOrgRoles(jws);

                List<Map<String, Object>> orgsForDetails = new ArrayList<>();
                List<String> rolesRoot = new ArrayList<>();
                List<GrantedAuthority> auths = new ArrayList<>();
                auths.add(new SimpleGrantedAuthority("ROLE_USER"));

                for (var o : orgRoles) {
                    Map<String, Object> m = new HashMap<>();
                    m.put("orgId", o.orgId());
                    m.put("role", o.role());
                    orgsForDetails.add(m);
                    rolesRoot.add(o.role());

                    auths.add(new SimpleGrantedAuthority(
                            "SUPERADMIN".equals(o.role()) ? o.role() : o.role() + "@" + o.orgId()));
                    if ("SUPERADMIN".equals(o.role())) {
                        auths.add(new SimpleGrantedAuthority("ROLE_SUPERADMIN"));
                    }
                }

                var auth = new UsernamePasswordAuthenticationToken(userId, null, auths);
                Map<String, Object> details = new HashMap<>();
                details.put("orgs", orgsForDetails);
                details.put("roles", rolesRoot);
                auth.setDetails(details);
                SecurityContextHolder.getContext().setAuthentication(auth);
            } catch (JwtException ignored) {
                // token inválido: lo ignoramos y dejamos que el chain siga (caerá en 401 si el endpoint requiere auth)
            }
        }

        chain.doFilter(req, res);
    }
}
