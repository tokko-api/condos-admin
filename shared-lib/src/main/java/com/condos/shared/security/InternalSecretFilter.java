package com.condos.shared.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;

/**
 * S2-02 / A5: protege los endpoints internos ({@code /internal/**}, raíz del servicio) con el header
 * {@code X-Internal-Secret}.
 * <ul>
 *   <li>Compara bytes en tiempo constante ({@link MessageDigest#isEqual}).</li>
 *   <li>Header ausente, vacío o incorrecto → la MISMA respuesta 401 (no distingue cuál falló).</li>
 *   <li>Nunca loguea el valor del secreto ni el header recibido.</li>
 *   <li>Con el secreto correcto deja en el contexto una autenticación con la autoridad
 *       {@link #AUTHORITY}; el {@code SecurityConfig} exige esa autoridad en {@code /internal/**}
 *       (regla explícita, sin {@code permitAll}).</li>
 * </ul>
 * Se construye con {@link #of(String, String)}, que falla (y por lo tanto falla el arranque) si el secreto
 * falta o tiene menos de {@value #MIN_SECRET_BYTES} bytes.
 */
public class InternalSecretFilter extends OncePerRequestFilter {

    public static final String HEADER = "X-Internal-Secret";
    public static final String AUTHORITY = "INTERNAL_SERVICE";
    public static final String PATH_PREFIX = "/internal/";
    public static final int MIN_SECRET_BYTES = 24;

    private static final String BODY = "{\"error\":\"Unauthorized\",\"status\":401}";

    private final byte[] expected;
    private final String principal;

    private InternalSecretFilter(byte[] expected, String principal) {
        this.expected = expected;
        this.principal = principal;
    }

    /**
     * @param propertyName nombre de la variable/propiedad (solo para el mensaje de error; nunca el valor)
     * @param secret       valor configurado
     */
    public static InternalSecretFilter of(String propertyName, String secret) {
        requireSecret(propertyName, secret, MIN_SECRET_BYTES);
        return new InternalSecretFilter(secret.getBytes(StandardCharsets.UTF_8), "internal:" + propertyName);
    }

    /** Valida que un secreto exista y tenga un mínimo de bytes; el mensaje nunca incluye el valor. */
    public static void requireSecret(String propertyName, String secret, int minBytes) {
        if (secret == null || secret.isBlank()) {
            throw new IllegalStateException(propertyName + " no está configurado (obligatorio, sin valor por defecto)");
        }
        if (secret.getBytes(StandardCharsets.UTF_8).length < minBytes) {
            throw new IllegalStateException(propertyName + " debe tener al menos " + minBytes + " bytes");
        }
    }

    /** true si el header recibido coincide con el esperado (tiempo constante). */
    boolean matches(String header) {
        if (header == null || header.isEmpty()) {
            // Compara igual contra el esperado para no cambiar el perfil de tiempo.
            MessageDigest.isEqual(expected, new byte[0]);
            return false;
        }
        return MessageDigest.isEqual(expected, header.getBytes(StandardCharsets.UTF_8));
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getRequestURI().substring(request.getContextPath().length());
        return !(path.startsWith(PATH_PREFIX) || path.equals("/internal"));
    }

    @Override
    protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain)
            throws ServletException, IOException {
        if (!matches(req.getHeader(HEADER))) {
            SecurityContextHolder.clearContext();
            res.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
            res.setContentType("application/json");
            res.getWriter().write(BODY);
            return;
        }
        var auth = new UsernamePasswordAuthenticationToken(principal, null,
                List.of(new SimpleGrantedAuthority(AUTHORITY)));
        SecurityContextHolder.getContext().setAuthentication(auth);
        chain.doFilter(req, res);
    }
}
