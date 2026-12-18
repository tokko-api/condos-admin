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

    /** Un secreto aceptado: su valor, el principal y las autoridades que otorga. */
    private record Peer(byte[] expected, String principal, List<SimpleGrantedAuthority> authorities) {}

    private final List<Peer> peers;

    private InternalSecretFilter(List<Peer> peers) {
        this.peers = peers;
    }

    /**
     * @param propertyName nombre de la variable/propiedad (solo para el mensaje de error; nunca el valor)
     * @param secret       valor configurado
     */
    public static InternalSecretFilter of(String propertyName, String secret) {
        requireSecret(propertyName, secret, MIN_SECRET_BYTES);
        return new InternalSecretFilter(List.of(new Peer(secret.getBytes(StandardCharsets.UTF_8), "internal:" + propertyName,
                List.of(new SimpleGrantedAuthority(AUTHORITY)))));
    }

    /**
     * S4-02: varios pares (un secreto por servicio llamador). Cada secreto otorga {@link #AUTHORITY} y además
     * {@link #peerAuthority(String)} con el nombre de su variable, para que el {@code SecurityConfig} limite qué
     * rutas internas puede usar cada par. Todos los secretos son obligatorios (≥ {@value #MIN_SECRET_BYTES} bytes).
     */
    public static InternalSecretFilter ofPeers(java.util.Map<String, String> secretsByProperty) {
        if (secretsByProperty == null || secretsByProperty.isEmpty()) {
            throw new IllegalStateException("Se requiere al menos un secreto interno");
        }
        List<Peer> peers = new java.util.ArrayList<>();
        new java.util.TreeMap<>(secretsByProperty).forEach((name, secret) -> {
            requireSecret(name, secret, MIN_SECRET_BYTES);
            peers.add(new Peer(secret.getBytes(StandardCharsets.UTF_8), "internal:" + name,
                    List.of(new SimpleGrantedAuthority(AUTHORITY), new SimpleGrantedAuthority(peerAuthority(name)))));
        });
        return new InternalSecretFilter(List.copyOf(peers));
    }

    /** Autoridad propia del par cuyo secreto es la variable {@code propertyName}. */
    public static String peerAuthority(String propertyName) {
        return "INTERNAL_PEER:" + propertyName;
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

    /** true si el header recibido coincide con alguno de los esperados (tiempo constante). */
    boolean matches(String header) {
        return match(header) != null;
    }

    /**
     * Par cuyo secreto coincide, o {@code null}. Compara contra TODOS los secretos sin cortar en el primero
     * para no cambiar el perfil de tiempo según cuál coincide.
     */
    private Peer match(String header) {
        byte[] got = header == null ? new byte[0] : header.getBytes(StandardCharsets.UTF_8);
        Peer found = null;
        for (Peer p : peers) {
            boolean eq = MessageDigest.isEqual(p.expected(), got);
            if (eq && found == null && got.length > 0) found = p;
        }
        return found;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getRequestURI().substring(request.getContextPath().length());
        return !(path.startsWith(PATH_PREFIX) || path.equals("/internal"));
    }

    @Override
    protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain)
            throws ServletException, IOException {
        Peer peer = match(req.getHeader(HEADER));
        if (peer == null) {
            SecurityContextHolder.clearContext();
            res.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
            res.setContentType("application/json");
            res.getWriter().write(BODY);
            return;
        }
        var auth = new UsernamePasswordAuthenticationToken(peer.principal(), null, peer.authorities());
        SecurityContextHolder.getContext().setAuthentication(auth);
        chain.doFilter(req, res);
    }
}
