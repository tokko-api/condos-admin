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