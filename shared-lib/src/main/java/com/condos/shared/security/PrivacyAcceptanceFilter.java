package com.condos.shared.security;

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.JwtException;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.function.Predicate;

/**
 * S12-06 (S12-REV-02): el servidor EXIGE la aceptación del aviso de privacidad vigente. Con un JWT válido de una
 * cuenta que no es SUPERADMIN y cuyo claim {@value PrivacyNotice#CLAIM} no es {@link PrivacyNotice#CURRENT_VERSION},
 * las rutas a las que aplica responden 403 {@code {"code":"PRIVACY_NOT_ACCEPTED", ...}} (el frontend muestra la
 * PrivacyGate).
 * <ul>
 *   <li>Sin {@code Authorization: Bearer}, o con un token inválido/revocado, no hace nada: decide la cadena (401).</li>
 *   <li>No es un bean (para que Spring Boot no lo registre también como filtro del contenedor): cada
 *       {@code SecurityConfig} lo crea y lo agrega después de su filtro JWT.</li>
 *   <li>{@link #forBusinessApis(JwtService)}: todo salvo preflight, {@code /internal/**}, salud y actuator.
 *       {@link #forPaths(JwtService, String...)}: solo los prefijos dados (auth-api: lo de negocio; {@code /auth/me},
 *       aceptar el aviso, login, recuperación e invitación quedan fuera).</li>
 * </ul>
 */
public final class PrivacyAcceptanceFilter extends OncePerRequestFilter {

    private final JwtService jwt;
    private final Predicate<HttpServletRequest> applies;

    private PrivacyAcceptanceFilter(JwtService jwt, Predicate<HttpServletRequest> applies) {
        this.jwt = jwt;
        this.applies = applies;
    }

    /** Para board-api, billing-api, tenant-api y user-api: todas sus rutas con JWT son de negocio. */
    public static PrivacyAcceptanceFilter forBusinessApis(JwtService jwt) {
        return new PrivacyAcceptanceFilter(jwt, req -> !"OPTIONS".equalsIgnoreCase(req.getMethod()) && !notBusiness(path(req)));
    }

    static boolean notBusiness(String path) {
        return path.equals("/internal") || path.startsWith("/internal/") || path.equals("/actuator") || path.startsWith("/actuator/")
                || path.equals("/health") || path.equals("/api/health");
    }

    /** Solo las rutas que empiezan con alguno de {@code prefixes}. */
    public static PrivacyAcceptanceFilter forPaths(JwtService jwt, String... prefixes) {
        List<String> list = List.of(prefixes);
        return new PrivacyAcceptanceFilter(jwt, req -> !"OPTIONS".equalsIgnoreCase(req.getMethod())
                && list.stream().anyMatch(path(req)::startsWith));
    }

    @Override
    protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain)
            throws ServletException, IOException {
        String header = req.getHeader("Authorization");
        if (header != null && header.startsWith("Bearer ") && applies.test(req)) {
            Claims claims;
            try {
                // Misma validación que el filtro JWT (firma, emisor, vencimiento y versión de cuenta; esta última con
                // caché en los servicios remotos): un token revocado sigue siendo 401, no 403.
                claims = jwt.parse(header.substring(7)).getPayload();
            } catch (JwtException | IllegalArgumentException ex) {
                claims = null;
            }
            if (claims != null && !PrivacyNotice.isSatisfied(claims)) {
                res.setStatus(HttpServletResponse.SC_FORBIDDEN);
                res.setContentType("application/json");
                res.setCharacterEncoding(StandardCharsets.UTF_8.name());
                res.getWriter().write("{\"code\":\"" + PrivacyNotice.ERROR_CODE + "\",\"message\":\"" + PrivacyNotice.ERROR_CODE
                        + "\",\"status\":403,\"currentVersion\":\"" + PrivacyNotice.CURRENT_VERSION + "\"}");
                return;
            }
        }
        chain.doFilter(req, res);
    }

    /** Ruta sin el context path (los servicios no usan uno, pero así no depende de ello). */
    private static String path(HttpServletRequest req) {
        String uri = req.getRequestURI() == null ? "" : req.getRequestURI();
        String ctx = req.getContextPath() == null ? "" : req.getContextPath();
        return uri.startsWith(ctx) ? uri.substring(ctx.length()) : uri;
    }
}
