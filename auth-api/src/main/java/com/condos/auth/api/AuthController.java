package com.condos.auth.api;

import com.condos.auth.accounts.AuthAccountRepository;
import com.condos.auth.service.AccountManagementService;
import com.condos.shared.security.JwtService;
import com.condos.shared.security.PrivacyNotice;
import com.condos.shared.security.JwtService.OrgRole;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.time.Duration;
import java.util.*;
import java.util.stream.Collectors;

@RestController
@RequestMapping("/condos/api/auth")
@Tag(name = "Auth", description = "Endpoints de autenticación")
public class AuthController {

    private final AuthAccountRepository accounts;
    private final PasswordEncoder passwordEncoder;
    private final JwtService jwt;
    private final UserApiClient userApi;
    private final AccountManagementService management;
    private final com.condos.auth.service.PrivacyAcceptanceService privacy;

    public AuthController(AuthAccountRepository accounts,
                          PasswordEncoder passwordEncoder,
                          JwtService jwt,
                          UserApiClient userApi,
                          AccountManagementService management,
                          com.condos.auth.service.PrivacyAcceptanceService privacy) {
        this.privacy = privacy;
        this.accounts = accounts;
        this.passwordEncoder = passwordEncoder;
        this.jwt = jwt;
        this.userApi = userApi;
        this.management = management;
    }

    // ===== DTOs =====
    public record LoginReq(String email, String password, String orgId) {}
    public record PublicUser(String id, String email) {}
    public record AuthRes(String token, String orgId, List<String> roles, PublicUser user) {}

    // ===== Endpoints =====

    @Operation(summary = "Login", description = "Autentica y devuelve un JWT")
    @ApiResponses({
            @ApiResponse(responseCode = "200", description = "OK"),
            @ApiResponse(responseCode = "401", description = "Credenciales inválidas")
    })
    @PostMapping("/login")
    public AuthRes login(@RequestBody LoginReq r) {
        final String email = normEmail(r.email());
        final var acc = accounts.findByEmail(email).orElse(null);
        if (acc == null || acc.passwordHash == null || !passwordEncoder.matches(r.password(), acc.passwordHash)) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "invalid credentials");
        }

        // 1) Traer asignaciones por EMAIL (Opción A)
        final var assignments = userApi
                .getAssignmentsByEmail(email)         // <-- usa el nuevo cliente por email
                .block(Duration.ofSeconds(3));        // bloquea corto (si estás en MVC); si todo es WebFlux, vuelve el método Mono<AuthRes>

        if (assignments == null) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "user-api unavailable");
        }

        // 2) ¿Es superadmin?
        final boolean isSuper = assignments.stream()
                .anyMatch(a -> "SUPERADMIN".equalsIgnoreCase(a.role()));

        // 3) Filtrar sólo ORGs ACTIVAS y mapear a OrgRole(orgId, role)
        final var activeOrgs = assignments.stream()
                .filter(a -> "ACTIVE".equalsIgnoreCase(a.status()))
                .map(a -> new OrgRole(a.orgId(), a.role()))
                .collect(Collectors.toList());

        // 4) Resolver orgId destino
        final String requestedOrg = norm(r.orgId());
        final String orgId = resolveOrgId(requestedOrg, isSuper, activeOrgs);

        // 5) Roles efectivos para esa org (o SUPERADMIN)
        final var rolesForOrg = rolesForOrg(orgId, isSuper, activeOrgs);
        if (!isSuper && (orgId == null || rolesForOrg.isEmpty())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "user has no active roles in org " + orgId);
        }

        // 6) Construir JWT: subject = acc.id, claims = email + orgs (id/role), ver = accountVersion
        final long version = acc.accountVersion == null ? 1L : acc.accountVersion;
        // S12-06 (S12-REV-02): la versión del aviso aceptada viaja en el claim pv; las APIs de negocio exigen la vigente.
        final String token = jwt.generate(acc.id, acc.email, activeOrgs, version, acc.privacyAcceptedVersion);

        return new AuthRes(token, orgId, rolesForOrg, new PublicUser(acc.id, acc.email));
    }

    @GetMapping("/ping")
    public Map<String,String> ping() { return Map.of("ok","true"); }

    @Operation(summary = "Quién soy", security = { @SecurityRequirement(name = "bearerAuth") })
    @GetMapping("/me")
    public Map<String,Object> me(@RequestHeader(value = "Authorization", required = false) String authorization) {
        // SEC-25: sin token, token inválido o sin sub → 401 (antes, 500 por cabecera faltante o claims nulos).
        var claims = claims(authorization);
        String userId = claims.getSubject();
        if (userId == null || userId.isBlank()) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        String email  = claims.get("email") instanceof String e ? e : null;
        List<Map<String, String>> orgsFromToken = new ArrayList<>();
        if (claims.get("orgs") instanceof Collection<?> col) {
            for (Object o : col) {
                if (o instanceof Map<?, ?> m && m.get("orgId") != null && m.get("role") != null) {
                    orgsFromToken.add(Map.of("orgId", String.valueOf(m.get("orgId")), "role", String.valueOf(m.get("role"))));
                }
            }
        }
        long ver = claims.get("ver") instanceof Number n ? n.longValue() : 1L;

        // --- Enriquecer con nombres de colonia ---
        Map<String, String> nameByOrg = new HashMap<>();
        if (email != null) {
            try {
                var assignments = userApi.getAssignmentsByEmail(email).block(Duration.ofSeconds(3));
                if (assignments != null) {
                    assignments.forEach(a -> {
                        String id = a.orgId();
                        String nm = a.orgName() != null && !a.orgName().isBlank() ? a.orgName() : id;
                        if (id != null) nameByOrg.put(id, nm);
                    });
                }
            } catch (Exception ex) {
                // si falla el user-api, devolvemos los IDs como fallback
            }
        }

        List<Map<String, String>> orgs = orgsFromToken.stream()
                .map(o -> {
                    String id   = o.get("orgId");
                    String role = o.get("role");
                    String name = nameByOrg.getOrDefault(id, id);
                    return Map.of("orgId", id, "name", name, "role", role);
                })
                .toList();

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", userId);
        out.put("email", email);
        out.put("orgs", orgs);
        out.put("ver", ver);
        // S12-04: aceptación del aviso de privacidad (null si nunca lo aceptó). El FE bloquea con PrivacyGate.
        var acc = accounts.findById(userId).orElse(null);
        Map<String, Object> privacy = new LinkedHashMap<>();
        privacy.put("acceptedVersion", acc == null ? null : acc.privacyAcceptedVersion);
        privacy.put("acceptedAt", acc == null ? null : acc.privacyAcceptedAt);
        // S12-06 (S12-REV-02): la versión vigente vive en el servidor; el FE la usa para la PrivacyGate y al aceptar.
        privacy.put("currentVersion", PrivacyNotice.CURRENT_VERSION);
        privacy.put("required", PrivacyNotice.isRequired(PrivacyNotice.isExempt(claims),
                acc == null ? null : acc.privacyAcceptedVersion));
        out.put("privacy", privacy);
        return out;
    }

    public record PrivacyAcceptanceReq(String version) {}

    /**
     * S12-04: el usuario de la sesión acepta la versión {@code version} del aviso de privacidad (se guarda con la fecha).
     * S12-06 (S12-REV-02): solo la versión vigente ({@link PrivacyNotice#CURRENT_VERSION}; otra bien formada → 409) y
     * devuelve un token renovado con el claim {@code pv} y el MISMO vencimiento (aceptar no alarga la sesión).
     * S12-REV-06: {@code claims()} usa {@link JwtService#parse}, que en auth-api compara {@code ver} con
     * {@code accountVersion} (LocalAccountVersionChecker): un token revocado → 401.
     */
    @PostMapping("/me/privacy-acceptance")
    public Map<String, Object> acceptPrivacy(@RequestHeader(value = "Authorization", required = false) String authorization,
                                             @RequestBody(required = false) PrivacyAcceptanceReq req) {
        var claims = claims(authorization);
        String userId = claims.getSubject();
        if (userId == null || userId.isBlank()) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        String v = req == null ? null : req.version();
        if (v == null || v.isBlank() || v.length() > 64 || !v.matches("[A-Za-z0-9._-]+")) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "invalid version");
        }
        if (!PrivacyNotice.CURRENT_VERSION.equals(v)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "privacy version outdated");
        }
        privacy.accept(userId, v);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("token", jwt.reissueWithPrivacy(claims, v));
        out.put("acceptedVersion", v);
        return out;
    }

    // ===== Helpers =====

    private static String norm(String s) {
        return s == null ? null : s.trim().toLowerCase(Locale.ROOT);
    }

    private static String normEmail(String s) {
        return s == null ? null : s.trim().toLowerCase(Locale.ROOT);
    }

    private String resolveOrgId(String requestedOrg, boolean isSuper, List<OrgRole> activeOrgs) {
        if (requestedOrg != null && !requestedOrg.isBlank()) {
            // si no es super, valida que requestedOrg esté entre sus activas
            if (!isSuper && activeOrgs.stream().noneMatch(o -> requestedOrg.equals(o.orgId()))) {
                return null;
            }
            return requestedOrg;
        }
        if (isSuper) {
            if (!activeOrgs.isEmpty()) return activeOrgs.get(0).orgId();
            // fallback superadmin sin orgs activas: usa el root fijo que ya tienes en DB
            return "000000000000000000000000";
        }
        if (activeOrgs.size() == 1) return activeOrgs.get(0).orgId();
        return null;
    }

    private List<String> rolesForOrg(String orgId, boolean isSuper, List<OrgRole> activeOrgs) {
        if (isSuper) return List.of("SUPERADMIN");
        if (orgId == null) return List.of();
        return activeOrgs.stream()
                .filter(o -> orgId.equals(o.orgId()))
                .map(OrgRole::role)
                .toList();
    }

    public record ChangePasswordReq(String newPassword) {}
    public record ChangeEmailReq(String newEmail) {}
    public record ChangeOwnPasswordReq(String currentPassword, String newPassword) {}

    /** S3-12 (SEC-06): solo SUPERADMIN o rango estrictamente mayor en TODAS las orgs del objetivo. */
    @PatchMapping("/users/{id}/password")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void changePassword(
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @RequestHeader(value = "X-Request-Id", required = false) String requestId,
            @PathVariable String id,
            @RequestBody ChangePasswordReq req
    ) {
        management.changePasswordOf(claims(authorization), id, req == null ? null : req.newPassword(), requestId(requestId));
    }

    /** S3-12 (SEC-06): misma regla; sube accountVersion, 409 si el email está en uso y se propaga a user-api. */
    @PatchMapping("/users/{id}/email")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void changeEmail(
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @RequestHeader(value = "X-Request-Id", required = false) String requestId,
            @PathVariable String id,
            @RequestBody ChangeEmailReq req
    ) {
        management.changeEmailOf(claims(authorization), id, req == null ? null : req.newEmail(), requestId(requestId));
    }

    /** S3-12: el propio usuario cambia su contraseña con la actual (401 si no coincide). */
    @PatchMapping("/me/password")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void changeOwnPassword(
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @RequestHeader(value = "X-Request-Id", required = false) String requestId,
            @RequestBody ChangeOwnPasswordReq req
    ) {
        management.changeOwnPassword(claims(authorization), req == null ? null : req.currentPassword(),
                req == null ? null : req.newPassword(), requestId(requestId));
    }

    private io.jsonwebtoken.Claims claims(String authorization) {
        if (authorization == null || !authorization.startsWith("Bearer ")) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        }
        try {
            return jwt.parse(authorization.substring(7)).getPayload();
        } catch (io.jsonwebtoken.JwtException | IllegalArgumentException ex) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        }
    }

    private static String requestId(String header) {
        if (header != null && header.matches("[A-Za-z0-9._-]{1,64}")) return header;
        return UUID.randomUUID().toString();
    }
}
