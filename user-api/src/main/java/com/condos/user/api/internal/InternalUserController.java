package com.condos.user.api.internal;

import com.condos.user.domain.UserProfile;
import com.condos.user.domain.UserProfileRepository;
import org.springframework.web.bind.annotation.*;

import java.util.List;

/**
 * S2-02 / A5: internos en la raíz {@code /internal/users/**} (antes bajo el prefijo público
 * {@code /condos/api/user/internal}, publicado por Traefik y sin validar secreto: SEC-07).
 * {@code InternalSecretFilter} valida {@code X-Internal-Secret} antes de llegar aquí.
 */
@RestController
@RequestMapping("/internal/users")
public class InternalUserController {

    private final UserProfileRepository repo;

    public InternalUserController(UserProfileRepository repo) {
        this.repo = repo;
    }

    @GetMapping("/{id}/assignments")
    public List<OrgAssignmentDto> getAssignments(@PathVariable String id) {
        var profile = repo.findById(id).orElse(null);
        if (profile == null) {
            return List.of();
        }
        return profile.getOrgAssignments().stream()
                .map(a -> new OrgAssignmentDto(
                        a.getOrgId().toHexString(),   // ObjectId → String
                        a.getRole().name(),           // UserRole → String
                        a.getStatus().name()          // UserStatus → String
                ))
                .toList();
    }

    @GetMapping("/by-email/{email}/assignments")
    public List<OrgAssignmentDto> getAssignmentsByEmail(@PathVariable String email) {
        var profile = repo.findByEmail(email.trim().toLowerCase()).orElse(null);
        if (profile == null) return List.of();
        return profile.getOrgAssignments().stream().map(OrgAssignmentDto::new).toList();
    }

    /** S8 (BE-8.7): nombre para mostrar de un usuario (nunca correo ni otros datos). */
    public record UserNameDto(String id, String fullName) {}

    /**
     * S8 (BE-8.7): nombres para mostrar de hasta 200 ids, SOLO de perfiles con asignación en {@code orgId}
     * (board-api resuelve responsable, autor de eventos y "Generado por" del reporte). Ids desconocidos o de otra
     * org se omiten; sin nombre → se omite (board-api usa su respaldo). Solo el par board-api (SecurityConfig).
     */
    @GetMapping("/names")
    public List<UserNameDto> names(@RequestParam String orgId, @RequestParam List<String> ids) {
        if (!org.bson.types.ObjectId.isValid(orgId) || ids == null || ids.size() > 200) {
            throw new org.springframework.web.server.ResponseStatusException(
                    org.springframework.http.HttpStatus.BAD_REQUEST, "invalid request");
        }
        var org = new org.bson.types.ObjectId(orgId);
        var unique = ids.stream().filter(i -> i != null && !i.isBlank() && i.length() <= 64).distinct().toList();
        return repo.findAllById(unique).stream()
                .filter(p -> p.getOrgAssignments() != null
                        && p.getOrgAssignments().stream().anyMatch(a -> org.equals(a.getOrgId())))
                .filter(p -> p.fullName != null && !p.fullName.isBlank())
                .map(p -> new UserNameDto(p.id, p.fullName.trim()))
                .toList();
    }

    /**
     * S10-03 (ARQ-68): de los ids dados, los que son CONDOMINO en {@code orgId} (cualquier estado). board-api lo usa
     * para validar a quién se le da acceso a una unidad. Solo el par board-api (SecurityConfig).
     */
    @GetMapping("/condominos")
    public List<String> condominos(@RequestParam String orgId, @RequestParam List<String> ids) {
        if (!org.bson.types.ObjectId.isValid(orgId) || ids == null || ids.size() > 200) {
            throw new org.springframework.web.server.ResponseStatusException(
                    org.springframework.http.HttpStatus.BAD_REQUEST, "invalid request");
        }
        var org = new org.bson.types.ObjectId(orgId);
        var unique = ids.stream().filter(i -> i != null && !i.isBlank() && i.length() <= 64).distinct().toList();
        return repo.findAllById(unique).stream()
                .filter(p -> p.getOrgAssignments() != null && p.getOrgAssignments().stream()
                        .anyMatch(a -> org.equals(a.getOrgId()) && a.getRole() == com.condos.user.model.UserRole.CONDOMINO))
                .map(p -> p.id)
                .toList();
    }

    /** Cuerpo de {@link #changeEmail}. */
    public record ChangeEmailReq(String email) {}

    /**
     * S3-12 (SEC-06): auth-api propaga aquí el cambio de email ANTES de confirmarlo en su lado (sin estado a
     * medias). La autorización ya la hizo auth-api con ManagementPolicy; esta ruta solo es alcanzable por la red
     * interna con X-Internal-Secret. 404 si no existe el perfil, 409 si el email ya lo usa otro perfil.
     */
    @PutMapping("/{id}/email")
    @ResponseStatus(org.springframework.http.HttpStatus.NO_CONTENT)
    public void changeEmail(@PathVariable String id, @RequestBody ChangeEmailReq req) {
        if (req == null || req.email() == null || req.email().isBlank() || req.email().length() > 254
                || !req.email().contains("@")) {
            throw new org.springframework.web.server.ResponseStatusException(
                    org.springframework.http.HttpStatus.BAD_REQUEST, "invalid email");
        }
        String email = req.email().trim().toLowerCase(java.util.Locale.ROOT);
        var profile = repo.findById(id).orElseThrow(() -> new org.springframework.web.server.ResponseStatusException(
                org.springframework.http.HttpStatus.NOT_FOUND));
        var other = repo.findByEmail(email);
        if (other.isPresent() && !id.equals(other.get().id)) {
            throw new org.springframework.web.server.ResponseStatusException(
                    org.springframework.http.HttpStatus.CONFLICT, "email already in use");
        }
        profile.email = email;
        repo.save(profile);
    }

    public record OrgAssignmentDto(String orgId, String role, String status) {
        public OrgAssignmentDto(UserProfile.OrgAssignment a) {
            this(
                    a.getOrgId() != null ? a.getOrgId().toHexString() : null,
                    a.getRole() != null ? a.getRole().name() : null,
                    a.getStatus() != null ? a.getStatus().name() : null
            );
        }
    }
}