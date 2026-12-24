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
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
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
@lombok.extern.slf4j.Slf4j
public class UserService {

    private final UserProfileRepository repo;
    private final AuthApiClient authApiClient;
    private final JwtAuth jwtAuth;
    private final MongoTemplate mongo;

    public UserService(UserProfileRepository repo, AuthApiClient authApiClient, JwtAuth jwtAuth,
                       MongoTemplate mongo) {
        this.repo = repo;
        this.authApiClient = authApiClient;
        this.jwtAuth = jwtAuth;
        this.mongo = mongo;
    }

    public UserSummary create(Authentication auth, CreateUserRequest req) {
        // S1-02: defensa en profundidad (el controller ya lo valida)
        if (req.role() == null || req.role() == UserRole.SUPERADMIN) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "invalid role");
        }

        // 0) normalizar email
        final String email = req.email() == null ? null : req.email().trim().toLowerCase();

        final boolean superadmin = jwtAuth.isSuperadmin(auth);

        // S1-09 / S1-SEC-01: POST /users ya NO es un upsert sobre cuentas ajenas.
        // Si el email ya tiene perfil, un no-SUPERADMIN recibe 409 (ni agrega a su
        // org ni toca rol/estado). Se revisa ANTES de provisionar en auth-api.
        if (!superadmin && email != null && repo.findByEmail(email).isPresent()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "user already exists");
        }

        // 1) obtener accountId desde auth-api
        final String accountId;
        // S12-03: sin contraseña temporal → cuenta invitada (sin contraseña; la define con el enlace del correo).
        // tempPassword se conserva solo por compatibilidad con clientes previos.
        final boolean invited = req.provisionAccount() && (req.tempPassword() == null || req.tempPassword().isBlank());
        if (req.provisionAccount()) {
            final String pwd = invited ? null : req.tempPassword();
            // S3-16 (D9): 400 con el motivo antes de provisionar la cuenta en auth-api.
            if (pwd != null) {
                com.condos.shared.security.PasswordPolicy.violation(pwd, email).ifPresent(msg -> {
                    throw new ResponseStatusException(HttpStatus.BAD_REQUEST, msg);
                });
            }
            accountId = authApiClient.provisionAccount(email, pwd);
        } else {
            accountId = authApiClient.findAccountIdByEmail(email)
                    .orElseThrow(() -> new ResponseStatusException(
                            HttpStatus.BAD_REQUEST,
                            "auth_account not found for email; set provisionAccount=true or create it first"));
        }

        // 2) user_profile con el MISMO id de auth_account
        var found = repo.findById(accountId);
        if (found.isPresent() && !superadmin) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "user already exists");
        }
        UserProfile profile = found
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
            // S1-09: nunca se sobrescribe una asignación existente desde create;
            // eso va por changeRole/changeStatus con sus controles (incluido SUPERADMIN).
            throw new ResponseStatusException(HttpStatus.CONFLICT, "user already assigned to org");
        } else {
            profile.getOrgAssignments().add(UserProfile.OrgAssignment.builder()
                    .orgId(orgObjectId)
                    .role(req.role())
                    .status(UserStatus.ACTIVE)
                    .build());
        }

        // 4) guardar y devolver resumen
        repo.save(profile);
        UserSummary out = toSummary(profile);
        if (invited) {
            out = out.withAccess(new AccessInfo(profile.id, "INVITED", null, null));
            if (Boolean.TRUE.equals(req.sendInvite())) {
                // S12-03: la cuenta YA quedó creada; si el correo falla se informa sent=false (la UI ofrece reintentar).
                InviteOutcome r;
                try {
                    r = authApiClient.invite(profile.id, inviteContext(auth, profile, req.role(), null, null));
                } catch (Exception e) {
                    log.warn("No se pudo enviar la invitación de {} al crearlo: {}", profile.id, e.getClass().getSimpleName());
                    r = new InviteOutcome(false, null, null);
                }
                out = out.withInvite(r).withAccess(new AccessInfo(profile.id, "INVITED", r.invitedAt(), r.inviteExpiresAt()));
            }
        }
        return out;
    }

    /**
     * S12-03: (re)envía la invitación a {@code id}. 404 si no existe; 409 si ya definió su contraseña; 429 por abuso;
     * 502 si el proveedor de correo falló. Invalida el enlace anterior.
     */
    public InviteOutcome invite(Authentication auth, String id, InviteRequest body) {
        var up = repo.findById(id).orElseThrow(() -> new ResponseStatusException(NOT_FOUND));
        UserRole role = up.getOrgAssignments().stream().map(UserProfile.OrgAssignment::getRole)
                .filter(Objects::nonNull).findFirst().orElse(null);
        InviteOutcome r = authApiClient.invite(id, inviteContext(auth, up, role,
                body == null ? null : body.boardName(), body == null ? null : body.unitIdentifier()));
        if (!r.sent()) throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "mail not sent");
        return r;
    }

    /**
     * S12-06 (S12-REV-09): el nombre de la administradora NO se toma del cliente (un administrador podía poner cualquier
     * texto en el asunto). El servidor aún no tiene una fuente confiable para él (user-api y /auth/me solo conocen el
     * orgId), así que va {@code null} y las plantillas usan el texto genérico («te invitó a unirte a su equipo»,
     * «Tu administración…»). {@code orgName} de las peticiones se ignora (se conserva solo por compatibilidad).
     */
    private AuthApiClient.InviteContext inviteContext(Authentication auth, UserProfile target, UserRole role,
                                                      String boardName, String unitIdentifier) {
        final String orgName = null;
        String by = null;
        String actorId = jwtAuth.userId(auth);
        if (actorId != null) by = repo.findById(actorId).map(UserProfile::getFullName).orElse(null);
        boolean resident = role == UserRole.CONDOMINO;
        return new AuthApiClient.InviteContext(resident ? "RESIDENT" : "STAFF", target.getFullName(), orgName,
                boardName, unitIdentifier, by, role == null ? null : role.name());
    }

    /** S12-03: agrega el estado de acceso (ACTIVE / INVITED / INVITE_EXPIRED) que lleva auth-api. */
    private List<UserSummary> withAccess(List<UserSummary> list) {
        if (list.isEmpty()) return list;
        Map<String, AccessInfo> states = authApiClient.accessStates(list.stream().map(UserSummary::id).toList());
        return list.stream().map(u -> u.withAccess(states.get(u.id()))).toList();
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
        return withAccess(List.of(toSummary(up))).get(0);
    }

    /**
     * Listado de usuarios.
     * S1-03 / SEC-03:
     *  - Con orgId: el filtro por org se hace EN LA CONSULTA de Mongo
     *    ($elemMatch sobre orgAssignments), y role/status se aplican dentro de
     *    la asignación de ESA org. q filtra por email (igual que antes).
     *  - onlyThatOrg=true (no-superadmin): la respuesta solo incluye la
     *    asignación de la org consultada (no se filtran otras orgs del usuario).
     *  - Sin orgId: solo lo permite el controller a SUPERADMIN (comportamiento previo).
     */
    public List<UserSummary> list(String orgIdStr, String roleStr, String statusStr, String q,
                                  boolean onlyThatOrg) {
        ObjectId orgId = null;
        if (orgIdStr != null && !orgIdStr.isBlank()) {
            if (!ObjectId.isValid(orgIdStr)) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "invalid orgId");
            }
            orgId = new ObjectId(orgIdStr);
        }
        // role= admite uno o varios roles separados por coma, ej.
        // "role=ADMINISTRADOR,SUPERVISOR,OPERATIVO" (para pickers de
        // asignación de tareas, que no deben ofrecer CONDOMINO).
        final Set<UserRole> roles;
        final UserStatus status;
        try {
            roles = (roleStr == null || roleStr.isBlank())
                    ? null
                    : Arrays.stream(roleStr.split(","))
                            .map(String::trim)
                            .filter(x -> !x.isEmpty())
                            .map(UserRole::valueOf)
                            .collect(Collectors.toSet());
            status = (statusStr == null || statusStr.isBlank()) ? null : UserStatus.valueOf(statusStr);
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "invalid role or status");
        }

        if (orgId == null) {
            // Solo SUPERADMIN llega aquí (lo garantiza UserController): comportamiento previo.
            var all = (q != null && !q.isBlank())
                    ? repo.findByEmailContainingIgnoreCase(q)
                    : repo.findAll();
            return withAccess(all.stream()
                    .filter(u -> roles == null || u.getOrgAssignments().stream().anyMatch(a -> roles.contains(a.getRole())))
                    .filter(u -> status == null || u.getOrgAssignments().stream().anyMatch(a -> status.equals(a.getStatus())))
                    .map(this::toSummary)
                    .toList());
        }

        Criteria assignment = Criteria.where("orgId").is(orgId);
        if (roles != null) {
            assignment = assignment.and("role").in(roles.stream().map(Enum::name).toList());
        }
        if (status != null) {
            assignment = assignment.and("status").is(status.name());
        }
        Criteria root = Criteria.where("orgAssignments").elemMatch(assignment);
        if (q != null && !q.isBlank()) {
            root = root.and("email").regex(java.util.regex.Pattern.quote(q.trim()), "i");
        }

        final ObjectId fOrgId = orgId;
        return withAccess(mongo.find(new Query(root), UserProfile.class).stream()
                .map(u -> onlyThatOrg ? toSummaryForOrg(u, fOrgId) : toSummary(u))
                .toList());
    }

    /** Resumen con SOLO la asignación de orgId (no expone otras orgs del usuario). */
    private UserSummary toSummaryForOrg(UserProfile up, ObjectId orgId) {
        var orgs = up.orgAssignments.stream()
                .filter(a -> orgId.equals(a.orgId))
                .map(a -> new UserSummary.Org(
                        a.orgId.toHexString(),
                        a.role != null ? a.role.name() : null,
                        a.status != null ? a.status.name() : null
                ))
                .toList();
        return new UserSummary(up.id, up.fullName, up.email, orgs);
    }

    /**
     * S1-09 / S1-SEC-02: el email global solo lo cambia el propio usuario, quien
     * pueda administrarlo en TODAS sus orgs, o SUPERADMIN. Un email ya usado por
     * otro perfil → 409 (auth-api resuelve roles por email en el login).
     */
    public UserSummary update(Authentication auth, String id, UpdateUserRequest req) {
        var up = repo.findById(id).orElseThrow(() -> new ResponseStatusException(NOT_FOUND));

        if (req.fullName() != null && !req.fullName().isBlank()) {
            up.fullName = req.fullName().trim();
        }
        if (req.email() != null && !req.email().isBlank()) {
            String newEmail = req.email().trim().toLowerCase(Locale.ROOT);
            if (!newEmail.equals(up.email)) {
                boolean allowed = jwtAuth.isSuperadmin(auth)
                        || id.equals(auth == null ? null : auth.getName())
                        || jwtAuth.canManageUserEverywhere(auth, id);
                if (!allowed) {
                    throw new org.springframework.security.access.AccessDeniedException("cannot change email");
                }
                var other = repo.findByEmail(newEmail);
                if (other.isPresent() && !id.equals(other.get().id)) {
                    throw new ResponseStatusException(HttpStatus.CONFLICT, "email already in use");
                }
                up.email = newEmail;
            }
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

        if (assignment.role == newRole) {             // no-op: no cierra sesiones sin necesidad
            return toSummary(up);
        }
        // S11-02 (ARQ-36): el token lleva el rol; cambiarlo sube accountVersion y cierra sus sesiones ANTES de guardar
        // (si auth-api no confirma → 503 y el rol no cambia: fail-closed, igual que suspender).
        revokeSessions(up.getId());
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

        // S4-02: suspender o archivar revoca las sesiones vigentes ANTES de guardar (si auth-api falla, no cambia nada).
        if (next == UserStatus.SUSPENDED || next == UserStatus.ARCHIVED) {
            revokeSessions(up.getId());
        }
        assign.status = next;

        repo.save(up);
        return toSummary(up);
    }

    /** S4-02: 503 si auth-api no confirma la revocación (el cambio de estado no se guarda). */
    private void revokeSessions(String accountId) {
        try {
            authApiClient.revokeSessions(accountId);
        } catch (RuntimeException ex) {
            log.error("No se pudieron revocar las sesiones de la cuenta {}", accountId, ex);
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "No se pudieron cerrar las sesiones del usuario; intenta de nuevo.");
        }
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

    /**
     * S1-09 / S1-SEC-03: soft-delete. SUPERADMIN archiva todas las membresías;
     * cualquier otro solo las de las orgs donde puede gestionar al usuario.
     */
    public void delete(Authentication auth, String id) {
        var up = repo.findById(id).orElse(null);
        if (up == null) return;
        boolean superadmin = jwtAuth.isSuperadmin(auth);
        int archived = 0;
        for (var a : up.orgAssignments) {
            if (superadmin || (a.orgId != null && a.role != null
                    && jwtAuth.canManageAssignment(auth, a.orgId.toHexString(), a.role.name()))) {
                a.status = UserStatus.ARCHIVED;
                archived++;
            }
        }
        if (archived == 0) {
            throw new org.springframework.security.access.AccessDeniedException("cannot delete user");
        }
        revokeSessions(up.getId()); // S4-02
        repo.save(up);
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