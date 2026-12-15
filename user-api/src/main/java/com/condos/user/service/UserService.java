package com.condos.user.service;

import com.condos.user.api.Dtos.*;
import com.condos.user.domain.UserProfile;
import com.condos.user.domain.UserProfileRepository;
import com.condos.user.dto.CreateUserRequest;
import com.condos.user.model.UserRole;
import com.condos.user.model.UserStatus;
import com.condos.user.security.JwtAuth;
import com.condos.user.util.ObjectIds;
import com.condos.user.util.Passwords;
import org.bson.types.ObjectId;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;


import java.util.*;
import java.util.stream.Collectors;

import static org.springframework.http.HttpStatus.*;

@Service
public class UserService {

    private final UserProfileRepository repo;
    private final AuthApiClient authApiClient;
    private final JwtAuth jwtAuth;

    public UserService(UserProfileRepository repo, AuthApiClient authApiClient, JwtAuth jwtAuth) {
        this.repo = repo;
        this.authApiClient = authApiClient;
        this.jwtAuth = jwtAuth;
    }

    public UserSummary create(Authentication auth, CreateUserRequest req) {
        // S1-02: defensa en profundidad (el controller ya lo valida)
        if (req.role() == null || req.role() == UserRole.SUPERADMIN) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "invalid role");
        }

        // 0) normalizar email
        final String email = req.email() == null ? null : req.email().trim().toLowerCase();

        // 1) obtener accountId desde auth-api
        final String accountId;
        if (req.provisionAccount()) {
            final String pwd = (req.tempPassword() == null || req.tempPassword().isBlank())
                    ? Passwords.generateSecure(12)
                    : req.tempPassword();
            accountId = authApiClient.provisionAccount(email, pwd);
        } else {
            accountId = authApiClient.findAccountIdByEmail(email)
                    .orElseThrow(() -> new ResponseStatusException(
                            HttpStatus.BAD_REQUEST,
                            "auth_account not found for email; set provisionAccount=true or create it first"));
        }

        // 2) upsert del user_profile usando el MISMO id de auth_account
        UserProfile profile = repo.findById(accountId)
                .orElseGet(() -> UserProfile.builder()
                        .id(accountId)                  // String
                        .email(email)
                        .fullName(req.fullName())
                        .orgAssignments(new ArrayList<>())
                        .build());

        // 3) agregar/actualizar assignment (orgId como ObjectId)
        ObjectId orgObjectId = ObjectIds.parse(req.orgId()); // lanza 400 si inválido

        var existing = profile.getOrgAssignments().stream()
                .filter(a -> Objects.equals(a.getOrgId(), orgObjectId))
                .findFirst();

        if (existing.isPresent()) {
            existing.get().setRole(req.role());               // enum UserRole
            existing.get().setStatus(UserStatus.ACTIVE);      // enum
        } else {
            profile.getOrgAssignments().add(UserProfile.OrgAssignment.builder()
                    .orgId(orgObjectId)
                    .role(req.role())
                    .status(UserStatus.ACTIVE)
                    .build());
        }

        // 4) guardar y devolver resumen
        repo.save(profile);
        return toSummary(profile);
    }

    private UserSummary toSummary(UserProfile up) {
        var orgs = up.orgAssignments.stream()
                .map(a -> new UserSummary.Org(
                        a.orgId != null ? a.orgId.toHexString() : null,
                        a.role != null ? a.role.name() : null,
                        a.status != null ? a.status.name() : null
                ))
                .toList();

        return new UserSummary(
                up.id,
                up.fullName,
                up.email,
                orgs
        );
    }

    public UserSummary get(String id) {
        var up = repo.findById(id).orElseThrow(() -> new ResponseStatusException(NOT_FOUND));
        return toSummary(up);
    }

    public List<UserSummary> list(String orgIdStr, String roleStr, String statusStr, String q) {
        var all = (q != null && !q.isBlank())
                ? repo.findByEmailContainingIgnoreCase(q)
                : repo.findAll();

        // preparar tipos reales
        ObjectId tmpOrgId = null;
        if (orgIdStr != null && !orgIdStr.isBlank()) {
            try { tmpOrgId = new ObjectId(orgIdStr); }
            catch (IllegalArgumentException e) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "invalid orgId");
            }
        }
        // role= admite uno o varios roles separados por coma, ej.
        // "role=ADMINISTRADOR,SUPERVISOR,OPERATIVO" (para pickers de
        // asignación de tareas, que no deben ofrecer CONDOMINO).
        java.util.Set<UserRole> tmpRoles = (roleStr == null || roleStr.isBlank())
                ? null
                : java.util.Arrays.stream(roleStr.split(","))
                        .map(String::trim)
                        .filter(s -> !s.isEmpty())
                        .map(UserRole::valueOf)
                        .collect(java.util.stream.Collectors.toSet());
        UserStatus tmpStat = (statusStr == null || statusStr.isBlank()) ? null : UserStatus.valueOf(statusStr);

        // copias finales para las lambdas
        final ObjectId fOrgId = tmpOrgId;
        final java.util.Set<UserRole> fRoles = tmpRoles;
        final UserStatus fStatus = tmpStat;

        return all.stream()
                .filter(u -> fOrgId == null  || u.getOrgAssignments().stream().anyMatch(a -> fOrgId.equals(a.getOrgId())))
                .filter(u -> fRoles == null  || u.getOrgAssignments().stream().anyMatch(a -> fRoles.contains(a.getRole())))
                .filter(u -> fStatus == null || u.getOrgAssignments().stream().anyMatch(a -> fStatus.equals(a.getStatus())))
                .map(this::toSummary)
                .toList();
    }
    public UserSummary update(String id, UpdateUserRequest req) {
        var up = repo.findById(id).orElseThrow(() -> new ResponseStatusException(NOT_FOUND));

        if (req.fullName() != null && !req.fullName().isBlank()) {
            up.fullName = req.fullName().trim();
        }
        if (req.email() != null && !req.email().isBlank()) {
            up.email = req.email().trim().toLowerCase(Locale.ROOT);
        }

        repo.save(up);
        return toSummary(up);
    }

    public UserSummary changeRole(String id, String orgId, String role) {
        // S1-02: validar el rol destino ANTES de tocar nada. SUPERADMIN no es asignable.
        final UserRole newRole;
        try {
            newRole = UserRole.valueOf(role == null ? "" : role.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid role");
        }
        if (newRole == UserRole.SUPERADMIN) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid role");
        }

        var up = repo.findById(id)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "User not found"));

        ObjectId orgObjectId;
        try {
            orgObjectId = new ObjectId(orgId);
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid orgId");
        }

        // S1-02: ya NO se crean asignaciones nuevas (antes orElseGet permitía
        // "meterse" a cualquier org). Si no pertenece a la org → 404.
        var assignment = up.orgAssignments.stream()
                .filter(x -> orgObjectId.equals(x.orgId))
                .findFirst()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "User not assigned to org"));

        assignment.role = newRole;

        repo.save(up);
        return toSummary(up);
    }


    @Transactional
    public UserSummary changeStatus(String id, String orgIdHex, UserStatus requested) {
        var up = repo.findById(id)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));

        var assign = up.orgAssignments.stream()
                .filter(x -> matchesOrgId(x.orgId, orgIdHex))
                .findFirst()
                .orElseThrow(() -> new ResponseStatusException(
                        HttpStatus.BAD_REQUEST, "no assignment for org: " + orgIdHex));

        var current = assign.status;                     // estado actual
        var next = mapExternalToInternal(requested);     // estado solicitado (normalizado)

        validateTransition(current, next);               // reglas de negocio

        if (current == next) {                           // no-op, evita un write innecesario
            return toSummary(up);
        }

        assign.status = next;

        repo.save(up);
        return toSummary(up);
    }

    private boolean matchesOrgId(Object stored, String hex) {
        if (stored instanceof ObjectId oid) return oid.toHexString().equalsIgnoreCase(hex);
        if (stored instanceof String s)       return s.equals(hex);
        return String.valueOf(stored).equals(hex);
    }

    private UserStatus mapExternalToInternal(UserStatus requested) {
        return switch (requested) {
            case ACTIVE      -> UserStatus.ACTIVE;
            case ARCHIVED    -> UserStatus.ARCHIVED;
            case SUSPENDED   -> UserStatus.SUSPENDED;
            // si en el DTO externo existe INACTIVE y lo estás deserializando a UserStatus,
            // agrega un valor INACTIVE al enum o usa un DTO string y normaliza aquí:
            // case INACTIVE -> UserStatus.SUSPENDED;
        };
    }

    private void validateTransition(UserStatus from, UserStatus to) {
        if (from == to) return;

        boolean isSuperadmin = jwtAuth.isSuperadmin(SecurityContextHolder.getContext().getAuthentication());

        if (from == UserStatus.ARCHIVED && to != UserStatus.ARCHIVED && !isSuperadmin) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "cannot unarchive user");
        }

        if (isSuperadmin) return;

        boolean allowed =
                (from == UserStatus.ACTIVE && (to == UserStatus.SUSPENDED || to == UserStatus.ARCHIVED)) ||
                        (from == UserStatus.SUSPENDED && (to == UserStatus.ACTIVE || to == UserStatus.ARCHIVED));

        if (!allowed) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "invalid transition: " + from + " -> " + to);
        }
    }

    public void delete(String id) {
        // Puedes hacer soft-delete marcando INACTIVE en todas sus orgs.
        var up = repo.findById(id).orElse(null);
        if (up != null) {
            up.orgAssignments.forEach(a -> a.status = UserStatus.ARCHIVED);
            repo.save(up);
        }
    }


    public UserSummary changeOrg(String id, String newOrgId) {
        var up = repo.findById(id)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "User not found"));

        if (up.orgAssignments.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "User has no org assignments");
        }

        ObjectId orgObjectId;
        try {
            orgObjectId = new ObjectId(newOrgId);
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid orgId: " + newOrgId);
        }

        up.orgAssignments.forEach(a -> a.orgId = orgObjectId);

        repo.save(up);
        return toSummary(up);
    }
}