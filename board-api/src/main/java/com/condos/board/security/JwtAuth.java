package com.condos.board.security;

import com.condos.board.repository.AmenityRepository;
import com.condos.board.repository.AnnouncementRepository;
import com.condos.board.repository.BoardRepository;
import com.condos.board.repository.ReservationRepository;
import com.condos.board.repository.TaskRepository;
import com.condos.board.repository.UnitRepository;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.stereotype.Component;

import java.util.*;

@Component("jwtAuth")
public class JwtAuth {

    private final BoardRepository boards;
    private final TaskRepository tasks;
    private final UnitRepository units;
    private final AmenityRepository amenities;
    private final ReservationRepository reservations;
    private final AnnouncementRepository announcements;

    public JwtAuth(BoardRepository boards, TaskRepository tasks, UnitRepository units,
                    AmenityRepository amenities, ReservationRepository reservations,
                    AnnouncementRepository announcements) {
        this.boards = boards;
        this.tasks = tasks;
        this.units = units;
        this.amenities = amenities;
        this.reservations = reservations;
        this.announcements = announcements;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> claims(Authentication auth) {
        if (auth instanceof JwtAuthenticationToken jat) {
            return jat.getTokenAttributes(); // ← estándar con resource server
        }
        Object details = auth != null ? auth.getDetails() : null;
        if (details instanceof Map<?,?> map) {
            // convertir a Map<String,Object> seguro
            Map<String,Object> out = new HashMap<>();
            map.forEach((k,v) -> out.put(String.valueOf(k), v));
            return out;
        }
        return Collections.emptyMap();
    }

    /** ¿Tiene rol SUPERADMIN global? */
    public boolean isSuperadmin(Authentication auth) {
        if (auth == null || !auth.isAuthenticated()) return false;

        var c = claims(auth);

        Object roles = c.get("roles");
        if (roles instanceof Collection<?> col) {
            for (Object r : col) {
                if ("SUPERADMIN".equals(String.valueOf(r))) return true;
            }
        }
        // fallback: algunos tokens solo llevan roles por org
        Object orgs = c.get("orgs");
        if (orgs instanceof Collection<?> col) {
            for (Object o : col) {
                if (o instanceof Map<?,?> m) {
                    String role = String.valueOf(m.get("role"));
                    if ("SUPERADMIN".equals(role)) return true;
                }
            }
        }
        return false;
    }

    /** ¿Tiene alguno de los roles requeridos dentro de ese orgId? */
    public boolean hasRoleInOrg(Authentication auth, String orgId, Collection<String> rolesReq) {
        if (auth == null || !auth.isAuthenticated()) return false;

        var c = claims(auth);
        Object orgs = c.get("orgs");
        if (!(orgs instanceof Collection<?> col)) return false;

        for (Object o : col) {
            if (o instanceof Map<?,?> m) {
                String oid  = String.valueOf(m.get("orgId"));
                String role = String.valueOf(m.get("role"));
                if (Objects.equals(orgId, oid) && rolesReq.contains(role)) {
                    return true;
                }
            }
        }
        return false;
    }

    /** ¿Tiene alguno de los roles requeridos en el org dueño de este board? */
    public boolean hasAccessToBoard(Authentication auth, String boardId, Collection<String> rolesReq) {
        if (boardId == null) return false;
        var board = boards.findById(boardId).orElse(null);
        if (board == null) return false;
        return hasRoleOnBoard(auth, board, rolesReq);
    }

    /** ¿Tiene alguno de los roles requeridos en el org dueño del board al que pertenece esta task? */
    public boolean hasAccessToTask(Authentication auth, String taskId, Collection<String> rolesReq) {
        if (taskId == null) return false;
        var task = tasks.findById(taskId).orElse(null);
        if (task == null) return false;
        return hasRoleInOrg(auth, task.getOrgId(), rolesReq)
                && boardInScope(auth, task.getOrgId(), task.getBoardId(), rolesReq);
    }

    /** ¿Tiene alguno de los roles requeridos en el org dueño de la unidad? */
    public boolean hasAccessToUnit(Authentication auth, String unitId, Collection<String> rolesReq) {
        if (unitId == null) return false;
        var unit = units.findById(unitId).orElse(null);
        if (unit == null) return false;
        return hasRoleInOrg(auth, unit.getOrgId(), rolesReq)
                && boardInScope(auth, unit.getOrgId(), unit.getBoardId(), rolesReq);
    }

    /** S10-03 (ARQ-68): ¿el usuario está entre las personas con acceso a la unidad (máx. 4, mismos permisos)? */
    public boolean isResidentOfUnit(Authentication auth, String unitId) {
        if (unitId == null || auth == null || !auth.isAuthenticated()) return false;
        var unit = units.findById(unitId).orElse(null);
        return unit != null && unit.hasResident(auth.getName());
    }

    /** ¿Es residente (condomino) de alguna unidad de esta colonia? Le permite reportar incidencias ahí. */
    public boolean isResidentOfBoard(Authentication auth, String boardId) {
        if (boardId == null || auth == null || !auth.isAuthenticated()) return false;
        return units.findByResidentUserId(auth.getName()).stream()
                .anyMatch(u -> boardId.equals(u.getBoardId()));
    }

    private static final java.util.List<String> STAFF_ROLES = java.util.List.of("ADMINISTRADOR", "SUPERVISOR", "OPERATIVO");

    /**
     * S10-05 (S10-REV-02): boards de {@code orgId} donde el usuario tiene hoy alguna unidad, o {@code null} si es personal
     * de la org (sin restricción por board para lo que reportó).
     */
    public java.util.Set<String> reporterBoardScope(Authentication auth, String orgId) {
        if (auth == null || auth.getName() == null || orgId == null) return java.util.Set.of();
        if (isSuperadmin(auth) || hasRoleInOrg(auth, orgId, STAFF_ROLES)) return null;
        java.util.Set<String> out = new java.util.HashSet<>();
        for (var u : units.findByResidentUserId(auth.getName())) {
            if (orgId.equals(u.getOrgId()) && u.getBoardId() != null && u.hasResident(auth.getName())) out.add(u.getBoardId());
        }
        return out;
    }

    /**
     * S3-04: residente ACTIVO del board (unidad ACTIVE cuya lista residentUserIds contiene a sub, S10-03) y la unidad es de la org del
     * board. Board inexistente → false (mismo 403 que un board ajeno).
     */
    public boolean isActiveResidentOfBoard(Authentication auth, String boardId) {
        if (boardId == null || auth == null || !auth.isAuthenticated() || auth.getName() == null) return false;
        var board = boards.findById(boardId).orElse(null);
        if (board == null) return false;
        return units.findByBoardIdAndResidentUserIdAndStatus(boardId, auth.getName(), com.condos.board.model.UnitStatus.ACTIVE)
                .stream().anyMatch(u -> java.util.Objects.equals(u.getOrgId(), board.orgId));
    }

    /** ¿Es el operativo asignado a esta tarea/incidencia? Le permite cambiar su propio status. */
    public boolean isAssignedToTask(Authentication auth, String taskId) {
        if (taskId == null || auth == null || !auth.isAuthenticated()) return false;
        var task = tasks.findById(taskId).orElse(null);
        if (task == null || task.getAssigneeId() == null) return false;
        return task.getAssigneeId().equals(auth.getName());
    }

    /** ¿Es quien reportó esta tarea/incidencia (condómino u operativo)? Le permite adjuntar evidencia. */
    public boolean isReporterOfTask(Authentication auth, String taskId) {
        if (taskId == null || auth == null || !auth.isAuthenticated()) return false;
        var task = tasks.findById(taskId).orElse(null);
        if (task == null || task.getReportedBy() == null) return false;
        if (task.getReportedBy().equals(auth.getName())) {
            // S10-05 (S10-REV-02): un condómino que ya no tiene unidad en ese board pierde el acceso a lo que reportó;
            // el personal de la org (que reporta como staff) conserva la regla anterior.
            return hasRoleInOrg(auth, task.getOrgId(), STAFF_ROLES) || isResidentOfBoard(auth, task.getBoardId());
        }
        // S10-03 (ARQ-68): las personas de una misma unidad ven lo mismo (incidencias que reportó otra de ellas en ese board)
        return housematesByBoard(auth, task.getOrgId()).getOrDefault(task.getBoardId(), java.util.Set.of())
                .contains(task.getReportedBy());
    }

    /** S10-04 (ARQ-49): ¿es OPERATIVO en la org de la tarea (sin ADMINISTRADOR/SUPERVISOR)? */
    public boolean isOperativoOfTask(Authentication auth, String taskId) {
        if (taskId == null || auth == null) return false;
        var task = tasks.findById(taskId).orElse(null);
        if (task == null) return false;
        return hasRoleInOrg(auth, task.getOrgId(), java.util.List.of("OPERATIVO"))
                && !hasRoleInOrg(auth, task.getOrgId(), java.util.List.of("ADMINISTRADOR", "SUPERVISOR"));
    }

    /**
     * S10-03 (ARQ-68): boardId → personas que comparten alguna unidad de ese board con el usuario (sin él), en
     * {@code orgId}. Vacío si no tiene unidades.
     */
    public java.util.Map<String, java.util.Set<String>> housematesByBoard(Authentication auth, String orgId) {
        java.util.Map<String, java.util.Set<String>> out = new java.util.HashMap<>();
        if (auth == null || auth.getName() == null || orgId == null) return out;
        for (var u : units.findByResidentUserId(auth.getName())) {
            if (!orgId.equals(u.getOrgId()) || u.getBoardId() == null || !u.hasResident(auth.getName())) continue;
            for (String r : u.residents()) {
                if (!r.equals(auth.getName())) out.computeIfAbsent(u.getBoardId(), k -> new java.util.HashSet<>()).add(r);
            }
        }
        return out;
    }

    /** ¿Tiene alguno de los roles requeridos en el org dueño de esta amenidad? */
    public boolean hasAccessToAmenity(Authentication auth, String amenityId, Collection<String> rolesReq) {
        if (amenityId == null) return false;
        var amenity = amenities.findById(amenityId).orElse(null);
        if (amenity == null) return false;
        return hasRoleInOrg(auth, amenity.getOrgId(), rolesReq)
                && boardInScope(auth, amenity.getOrgId(), amenity.getBoardId(), rolesReq);
    }

    /**
     * ¿Es residente de la colonia dueña de esta amenidad? A diferencia de
     * hasAccessToAmenity con rol CONDOMINO (que solo mira el org y dejaría
     * ver amenidades de OTRA colonia de la misma empresa), esto valida la
     * colonia (boardId) exacta.
     */
    public boolean isResidentOfAmenityBoard(Authentication auth, String amenityId) {
        if (amenityId == null) return false;
        var amenity = amenities.findById(amenityId).orElse(null);
        if (amenity == null) return false;
        return isResidentOfBoard(auth, amenity.getBoardId());
    }

    /**
     * S11-02 (ARQ-66, CO-REV-04): la unidad existe y es del MISMO condominio (board) y org que la amenidad. Sin esto, quien
     * tiene unidades en dos condominios podría reservar el área de A a nombre de su unidad de B. Fail-closed: null → false.
     */
    public boolean isUnitOfAmenityBoard(String amenityId, String unitId) {
        if (amenityId == null || unitId == null) return false;
        var amenity = amenities.findById(amenityId).orElse(null);
        if (amenity == null || amenity.getBoardId() == null) return false;
        var unit = units.findById(unitId).orElse(null);
        return unit != null && amenity.getBoardId().equals(unit.getBoardId())
                && java.util.Objects.equals(amenity.getOrgId(), unit.getOrgId());
    }

    /**
     * S11-02 (ARQ-66): {@code availability?unitId=} solo con una unidad del condominio del área y, si quien llama no es
     * personal con acceso a esa amenidad, solo con una unidad a la que tiene acceso (no revela si otra unidad ya reservó).
     * Sin unitId → true (la disponibilidad general la decide el resto de la regla).
     */
    public boolean mayQueryAvailabilityForUnit(Authentication auth, String amenityId, String unitId) {
        if (unitId == null) return true;
        if (!isUnitOfAmenityBoard(amenityId, unitId)) return false;
        return isSuperadmin(auth) || hasAccessToAmenity(auth, amenityId, STAFF_ROLES) || isResidentOfUnit(auth, unitId);
    }

    /** ¿Tiene alguno de los roles requeridos en el org dueño de esta reservación? */
    public boolean hasAccessToReservation(Authentication auth, String reservationId, Collection<String> rolesReq) {
        if (reservationId == null) return false;
        var reservation = reservations.findById(reservationId).orElse(null);
        if (reservation == null) return false;
        return hasRoleInOrg(auth, reservation.getOrgId(), rolesReq)
                && boardInScope(auth, reservation.getOrgId(), reservation.getBoardId(), rolesReq);
    }

    /** ¿Es quien hizo esta reservación? Le permite cancelarla. */
    public boolean isRequesterOfReservation(Authentication auth, String reservationId) {
        if (reservationId == null || auth == null || !auth.isAuthenticated()) return false;
        var reservation = reservations.findById(reservationId).orElse(null);
        if (reservation == null) return false;
        // S10-05 (S10-REV-01): quien la hizo solo la controla mientras siga en la unidad; "quien la hizo" sin más
        // queda solo para reservaciones sin unidad (datos previos).
        if (reservation.getUnitId() == null) {
            return auth.getName() != null && auth.getName().equals(reservation.getRequestedBy());
        }
        // S10-03 (ARQ-68): cualquier persona con acceso a la unidad de la reservación (mismos permisos)
        return isResidentOfUnit(auth, reservation.getUnitId());
    }

    /** ¿Tiene alguno de los roles requeridos en el org dueño de este comunicado? */
    public boolean hasAccessToAnnouncement(Authentication auth, String announcementId, Collection<String> rolesReq) {
        if (announcementId == null) return false;
        var announcement = announcements.findById(announcementId).orElse(null);
        if (announcement == null) return false;
        return hasRoleInOrg(auth, announcement.getOrgId(), rolesReq)
                && boardInScope(auth, announcement.getOrgId(), announcement.getBoardId(), rolesReq);
    }

    // ===================== S7-01 (ARQ-39b): alcance del SUPERVISOR =====================
    //
    // Una sola regla, reutilizada por todos los hasAccessToX: si lo ÚNICO que le da acceso en la org es el rol
    // SUPERVISOR, el board debe tener supervisorUserId == sub (resuelto aquí, en el servidor; nunca del request).
    // ADMINISTRADOR/SUPERADMIN sin cambios; OPERATIVO y CONDOMINO conservan sus reglas.

    /** ¿El acceso en esta org con estos roles admitidos se lo da solo SUPERVISOR? */
    public boolean isSupervisorScoped(Authentication auth, String orgId, Collection<String> rolesReq) {
        if (auth == null || rolesReq == null || !rolesReq.contains("SUPERVISOR") || isSuperadmin(auth)) return false;
        if (!hasRoleInOrg(auth, orgId, List.of("SUPERVISOR"))) return false;
        var others = new ArrayList<>(rolesReq);
        others.remove("SUPERVISOR");
        return others.isEmpty() || !hasRoleInOrg(auth, orgId, others);
    }

    /** Rol requerido en la org del board y, si aplica, el board está asignado al supervisor. */
    public boolean hasRoleOnBoard(Authentication auth, com.condos.board.model.Board board, Collection<String> rolesReq) {
        if (board == null || !hasRoleInOrg(auth, board.orgId, rolesReq)) return false;
        return !isSupervisorScoped(auth, board.orgId, rolesReq) || Objects.equals(board.supervisorUserId, auth.getName());
    }

    /** Para recursos con boardId: true si no aplica el alcance; si aplica, el board es suyo y de la misma org. */
    boolean boardInScope(Authentication auth, String orgId, String boardId, Collection<String> rolesReq) {
        if (!isSupervisorScoped(auth, orgId, rolesReq)) return true;
        if (boardId == null) return false;
        var board = boards.findById(boardId).orElse(null);
        return board != null && Objects.equals(board.orgId, orgId)
                && Objects.equals(board.supervisorUserId, auth.getName());
    }

    /**
     * Boards visibles en agregados de la org para quien ya pasó el @PreAuthorize de staff: {@code null} = toda
     * la org (SUPERADMIN, ADMINISTRADOR u OPERATIVO de esa org); SUPERVISOR = los boards que tiene asignados.
     */
    public Set<String> supervisorBoardScope(Authentication auth, String orgId) {
        return supervisorBoardScope(auth, orgId, List.of("ADMINISTRADOR", "SUPERVISOR", "OPERATIVO"));
    }

    /** Igual, para un endpoint que admite {@code rolesReq} (p. ej. TAREAS-ORG: solo ADMINISTRADOR y SUPERVISOR). */
    public Set<String> supervisorBoardScope(Authentication auth, String orgId, Collection<String> rolesReq) {
        if (!isSupervisorScoped(auth, orgId, rolesReq)) return null;
        Set<String> out = new TreeSet<>();
        for (var b : boards.findByOrgIdAndSupervisorUserId(orgId, auth.getName())) out.add(b.id);
        return out;
    }

    /**
     * S7-01 / BE-3 (SEC-11): la tarea existe, pertenece al board de la ruta y a la org de ese board. Evita leer o
     * escribir comentarios/adjuntos de una tarea de OTRO board usando en la URL un board al que sí se tiene acceso.
     */
    public boolean isTaskOfBoard(String taskId, String boardId) {
        if (taskId == null || boardId == null) return false;
        var task = tasks.findById(taskId).orElse(null);
        if (task == null || !boardId.equals(task.getBoardId())) return false;
        var board = boards.findById(boardId).orElse(null);
        return board != null && Objects.equals(board.orgId, task.getOrgId());
    }

    // ===================== S9-01 (ARQ-56): alcance del OPERATIVO en archivos =====================
    //
    // ADMINISTRADOR y SUPERVISOR conservan el alcance de S7-01. Si lo que le da acceso al board es solo el rol
    // OPERATIVO, debe tener al menos una tarea asignada (cualquier estado salvo ARCHIVED) en ESE board. Resuelto
    // aquí con el sub del JWT; nunca con datos del request.

    /** Staff del board para archivos y adjuntos (S8-02 + S9-01). Board inexistente → false. */
    public boolean hasFileAccessToBoard(Authentication auth, String boardId) {
        if (boardId == null) return false;
        return hasFileAccessOnBoard(auth, boards.findById(boardId).orElse(null));
    }

    /** Igual, con el board ya cargado. */
    public boolean hasFileAccessOnBoard(Authentication auth, com.condos.board.model.Board board) {
        if (board == null || auth == null || !auth.isAuthenticated()) return false;
        if (hasRoleOnBoard(auth, board, List.of("ADMINISTRADOR", "SUPERVISOR"))) return true;
        return hasRoleInOrg(auth, board.orgId, List.of("OPERATIVO")) && hasAssignedTaskOnBoard(auth, board.id);
    }

    /** ¿Tiene al menos una tarea asignada no archivada en este board? */
    public boolean hasAssignedTaskOnBoard(Authentication auth, String boardId) {
        if (boardId == null || auth == null || auth.getName() == null) return false;
        return tasks.existsByBoardIdAndAssigneeIdAndStatusNot(boardId, auth.getName(),
                com.condos.board.model.TaskStatus.ARCHIVED);
    }

    /** BE-5: ¿SUPERADMIN o ADMINISTRADOR/SUPERVISOR (con alcance) de la tarea? Puede cualquier transición. */
    public boolean canManageTask(Authentication auth, String taskId) {
        return isSuperadmin(auth) || hasAccessToTask(auth, taskId, List.of("ADMINISTRADOR", "SUPERVISOR"));
    }
}
