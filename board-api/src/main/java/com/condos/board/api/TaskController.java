package com.condos.board.api;

import com.condos.board.api.dto.CreateTaskRequest;
import com.condos.board.api.dto.StatusReq;
import com.condos.board.api.dto.TaskResponse;
import com.condos.board.api.dto.UpdateTaskRequest;
import com.condos.board.model.TaskStatus;
import com.condos.board.security.JwtAuth;
import com.condos.board.service.BoardService;
import com.condos.board.service.TaskService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/condos/api/board")
@RequiredArgsConstructor
public class TaskController {

    private final TaskService tasks;
    private final BoardService boards; // para resolver orgId del board
    private final JwtAuth jwtAuth;
    private final com.condos.board.service.OrgTaskQueryService orgTasks;
    private final com.condos.board.repository.UnitRepository units; // S11-03 (ARQ-70): unidad de la incidencia

    // ======== CREATE ========
    @PostMapping("/boards/{boardId}/tasks")
    @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize("""
        @jwtAuth.isSuperadmin(authentication) or
        @jwtAuth.hasAccessToBoard(authentication, #boardId, {'ADMINISTRADOR','SUPERVISOR','OPERATIVO'}) or
        @jwtAuth.isResidentOfBoard(authentication, #boardId)
    """)
    public TaskResponse create(@PathVariable String boardId,
                               @Valid @RequestBody CreateTaskRequest req,
                               Authentication authentication) {
        // obtenemos orgId del board para guardar junto con la tarea
        var board = boards.get(boardId).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));

        // Si quien reporta es un residente (condómino) y no se indicó a quién
        // asignarla, se asigna por defecto al supervisor de la colonia para
        // que no quede invisible/sin dueño (antes se quedaba sin asignar y
        // nadie la veía en "Mis tareas"). El staff sigue pudiendo dejarla sin
        // asignar a propósito si así lo decide.
        boolean isStaff = jwtAuth.isSuperadmin(authentication)
                || jwtAuth.hasAccessToBoard(authentication, boardId, java.util.Set.of("ADMINISTRADOR", "SUPERVISOR", "OPERATIVO"));
        // S10-04 (ARQ-48): un condómino no elige responsable (se ignora su assigneeId)
        String assigneeId = isStaff ? req.assigneeId() : null;
        if (assigneeId == null && !isStaff && board.supervisorUserId != null) {
            assigneeId = board.supervisorUserId;
        }

        String unitId = resolveReportingUnit(authentication, board.orgId, boardId, req.unitId(), isStaff);
        var t = tasks.create(board.orgId, boardId, req.title(), req.description(), assigneeId, req.dueDate(),
                authentication.getName(), unitId);
        return TaskResponse.from(t);
    }

    /**
     * S11-03 (ARQ-70): unidad de la incidencia. Un condómino debe reportar desde una unidad SUYA de este board (la del
     * shell); si no la manda y tiene exactamente una aquí, se usa esa (clientes anteriores). Otra unidad → 403; sin
     * unidad y con varias → 400. El personal puede indicar una unidad del board (opcional).
     */
    private String resolveReportingUnit(Authentication auth, String orgId, String boardId, String requested, boolean isStaff) {
        if (requested != null && !requested.isBlank()) {
            var unit = units.findById(requested).orElse(null);
            boolean sameBoard = unit != null && boardId.equals(unit.getBoardId()) && java.util.Objects.equals(orgId, unit.getOrgId());
            if (!sameBoard || (!isStaff && !unit.hasResident(auth.getName()))) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN, "No tienes acceso a esa unidad.");
            }
            return unit.getId();
        }
        if (isStaff) return null;
        var mine = jwtAuth.myUnitIds(auth, orgId, boardId);
        if (mine.size() == 1) return mine.iterator().next();
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Elige la unidad desde la que reportas.");
    }

    // ======== LIST by board ========
    @GetMapping("/boards/{boardId}/tasks")
    @PreAuthorize("""
        @jwtAuth.isSuperadmin(authentication) or
        @jwtAuth.hasAccessToBoard(authentication, #boardId, {'ADMINISTRADOR','SUPERVISOR','OPERATIVO'})
    """)
    public Page<TaskResponse> list(@PathVariable String boardId,
                                   @RequestParam(required = false) String q,
                                   @RequestParam(defaultValue = "0") int page,
                                   @RequestParam(defaultValue = "20") int size,
                                   @RequestParam(defaultValue = "createdAt") String sortBy,
                                   @RequestParam(defaultValue = "DESC") Sort.Direction dir,
                                   @RequestParam(defaultValue = "false") boolean includeArchived) {
        var result = includeArchived
                ? tasks.list(boardId, q, page, size, sortBy, dir)
                : tasks.listActive(boardId, q, page, size, sortBy, dir);
        return result.map(TaskResponse::from);
    }

    // ======== TAREAS-ORG: todas las tareas de la org (ADMINISTRADOR / SUPERVISOR) ========
    // orgId se valida contra el JWT en @PreAuthorize; con boardId, además, el board debe ser de esa org y, para un
    // SUPERVISOR, uno de los suyos (S7-01) -> si no, 403. Sin boardId, el SUPERVISOR solo recibe sus condominios.
    // OPERATIVO y CONDOMINO -> 403 (el operativo usa "Mis tareas": GET /tasks?assigneeId=me).
    @GetMapping("/tasks/org")
    @PreAuthorize("""
        @jwtAuth.isSuperadmin(authentication) or (
          @jwtAuth.hasRoleInOrg(authentication, #orgId, {'ADMINISTRADOR','SUPERVISOR'}) and
          (#boardId == null or #boardId.isBlank() or
           @jwtAuth.hasAccessToBoard(authentication, #boardId, {'ADMINISTRADOR','SUPERVISOR'}))
        )
    """)
    public Page<TaskResponse> listOrg(@RequestParam String orgId,
                                      @RequestParam(required = false) String boardId,
                                      @RequestParam(required = false) java.util.List<TaskStatus> status,
                                      @RequestParam(required = false) String assigneeId,
                                      @RequestParam(defaultValue = "false") boolean unassigned,
                                      @RequestParam(defaultValue = "false") boolean overdue,
                                      @RequestParam(required = false) String q,
                                      @RequestParam(defaultValue = "0") int page,
                                      @RequestParam(defaultValue = "50") int size,
                                      @RequestParam(defaultValue = "createdAt") String sortBy,
                                      @RequestParam(defaultValue = "DESC") Sort.Direction dir,
                                      Authentication authentication) {
        if (q != null && q.length() > 100) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "q demasiado largo");
        String board = boardId == null || boardId.isBlank() ? null : boardId;
        if (board != null && jwtAuth.isSuperadmin(authentication)) {
            // SUPERADMIN: el board debe existir y ser de la org pedida (evita mezclar orgs en la consulta).
            var b = boards.get(board).orElse(null);
            if (b == null || !java.util.Objects.equals(b.orgId, orgId)) throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }
        java.util.Set<String> scope = jwtAuth.supervisorBoardScope(authentication, orgId,
                java.util.List.of("ADMINISTRADOR", "SUPERVISOR"));
        if (board != null && scope != null && !scope.contains(board)) throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        var f = new com.condos.board.service.OrgTaskQueryService.Filter(orgId, board, scope, status,
                assigneeId, unassigned, overdue, q);
        return orgTasks.list(f, page, size, sortBy, dir).map(TaskResponse::from);
    }

    // ======== READ ONE ========
    @GetMapping("/tasks/{id}")
    @PreAuthorize("""
        @jwtAuth.isSuperadmin(authentication) or
        @jwtAuth.hasAccessToTask(authentication, #id, {'ADMINISTRADOR','SUPERVISOR','OPERATIVO'}) or
        @jwtAuth.isAssignedToTask(authentication, #id)
    """)
    public TaskResponse get(@PathVariable String id) {
        var t = tasks.get(id).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        return TaskResponse.from(t);
    }

    // ======== UPDATE (incluye asignar/reasignar) ========
    // El staff puede editar todo (incluida la asignación). Quien reportó la
    // incidencia (ej. un condómino) solo puede corregir título/descripción:
    // aunque mande assigneeId/dueDate en el body, se ignoran si no es staff.
    // S10-04 (ARQ-49): solo quien administra la tarea (ADMINISTRADOR/SUPERVISOR de ese board) edita campos; el
    // OPERATIVO solo cambia el estado (BE-5), aunque la haya reportado. El condómino que la reportó (o, S10-03, otra
    // persona de su unidad) sigue corrigiendo título y descripción.
    @PutMapping("/tasks/{id}")
    @PreAuthorize("""
        @jwtAuth.isSuperadmin(authentication) or
        @jwtAuth.hasAccessToTask(authentication, #id, {'ADMINISTRADOR','SUPERVISOR'}) or
        (@jwtAuth.isReporterOfTask(authentication, #id) and !@jwtAuth.isOperativoOfTask(authentication, #id))
    """)
    public TaskResponse update(@PathVariable String id, @Valid @RequestBody UpdateTaskRequest req,
                                Authentication authentication) {
        boolean isStaff = jwtAuth.isSuperadmin(authentication)
                || jwtAuth.hasAccessToTask(authentication, id, java.util.Set.of("ADMINISTRADOR", "SUPERVISOR"));
        var t = tasks.update(id, req.title(), req.description(),
                isStaff ? req.assigneeId() : null,
                isStaff ? req.dueDate() : null);
        return TaskResponse.from(t);
    }

    // ======== CHANGE STATUS ========
    @PatchMapping("/tasks/{id}/status")
    @PreAuthorize("""
        @jwtAuth.isSuperadmin(authentication) or
        @jwtAuth.hasAccessToTask(authentication, #id, {'ADMINISTRADOR','SUPERVISOR'}) or
        @jwtAuth.isAssignedToTask(authentication, #id)
    """)
    public TaskResponse changeStatus(@PathVariable String id, @RequestBody StatusReq req,
                                     Authentication authentication) {
        if (req == null || req.status() == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "status requerido");
        }
        // BE-5 (S7-01): el asignado que no administra la tarea solo avanza OPEN→IN_PROGRESS→DONE.
        // Cancelar, archivar o reabrir es de ADMINISTRADOR/SUPERVISOR (con su alcance) o SUPERADMIN.
        if (!jwtAuth.canManageTask(authentication, id)) {
            var current = tasks.get(id).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND)).getStatus();
            boolean allowed = (current == TaskStatus.OPEN && req.status() == TaskStatus.IN_PROGRESS)
                    || (current == TaskStatus.IN_PROGRESS && req.status() == TaskStatus.DONE);
            if (!allowed) throw new ResponseStatusException(HttpStatus.FORBIDDEN, "transición no permitida");
        }
        var t = tasks.changeStatus(id, req.status());
        return TaskResponse.from(t);
    }

    // ======== SOFT DELETE ========
    @DeleteMapping("/tasks/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @PreAuthorize("""
        @jwtAuth.isSuperadmin(authentication) or
        @jwtAuth.hasAccessToTask(authentication, #id, {'ADMINISTRADOR'})
    """)
    public void delete(@PathVariable String id) {
        tasks.delete(id);
    }

    // ======== Simple Handlers ========
    @ExceptionHandler(java.util.NoSuchElementException.class)
    @ResponseStatus(HttpStatus.NOT_FOUND)
    public java.util.Map<String, Object> onNotFound(RuntimeException ex) {
        return java.util.Map.of("error", "not_found", "message", ex.getMessage());
    }

    @GetMapping("/tasks") // <-- NUEVO
    // S1-12 / R5: SUPERADMIN global (su rol vive en la org 000…, no en #orgId).
    @PreAuthorize("""
    @jwtAuth.isSuperadmin(authentication) or
    @jwtAuth.hasRoleInOrg(authentication, #orgId,
      {'OPERATIVO','SUPERVISOR','ADMINISTRADOR','CONDOMINO'})
""")
    public Page<TaskResponse> listByAssignee(
            @RequestParam String orgId,
            @RequestParam(required = false) String assigneeId,
            @RequestParam(required = false) String reportedBy,
            @RequestParam(required = false) String boardId, // S11-02 (ARQ-66, CO-REV-03): solo con reportedBy
            @RequestParam(required = false) TaskStatus status,
            @RequestParam(required = false, defaultValue = "false") boolean overdue,
            @RequestParam(required = false) String q,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "100") int size,
            @RequestParam(defaultValue = "dueDate") String sortBy,
            @RequestParam(defaultValue = "ASC") Sort.Direction dir,
            Authentication authentication
    ) {
        // "mis incidencias reportadas" (condómino u operativo): siempre self-scoped,
        // sin importar el rol — nadie puede consultar lo reportado por alguien más.
        if (reportedBy != null) {
            // S11-03 (ARQ-70): las de mis unidades (por unitId de la tarea; todas las personas de la unidad ven lo
            // mismo y quien sale deja de verlas) y, si soy personal de la org, lo que reporté como staff.
            // S11-02 (ARQ-66): boardId opcional, filtrado en el servidor.
            String reporter = jwtAuth.isStaffOfOrg(authentication, orgId) ? authentication.getName() : null;
            var myUnits = jwtAuth.myUnitIds(authentication, orgId, boardId);
            var result = tasks.listReportedOrOfUnits(orgId, reporter, myUnits, boardId, status, page, size, sortBy, dir);
            return result.map(TaskResponse::from);
        }

        // "mis tareas asignadas" (o las de otro usuario): solo personal interno.
        boolean isStaff = jwtAuth.isSuperadmin(authentication)
                || jwtAuth.hasRoleInOrg(authentication, orgId, java.util.Set.of("OPERATIVO", "SUPERVISOR", "ADMINISTRADOR"));
        if (!isStaff) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "un condómino solo puede consultar sus incidencias reportadas (reportedBy=me)");
        }

        // "me" -> id del usuario autenticado
        String effAssignee = assigneeId == null || "me".equalsIgnoreCase(assigneeId)
                ? authentication.getName()
                : assigneeId;

        // S7-01: lo asignado a uno mismo se ve siempre; las tareas de OTRA persona, un SUPERVISOR solo las ve
        // en los condominios que tiene asignados.
        java.util.Set<String> scope = effAssignee.equals(authentication.getName())
                ? null : jwtAuth.supervisorBoardScope(authentication, orgId);
        var result = tasks.listByAssignee(orgId, effAssignee, status, overdue, q, page, size, sortBy, dir, scope);
        return result.map(TaskResponse::from);
    }
}