package com.condos.board.api;

import com.condos.board.model.Board;
import com.condos.board.model.Reservation;
import com.condos.board.model.Unit;
import com.condos.board.repository.AmenityRepository;
import com.condos.board.repository.AnnouncementRepository;
import com.condos.board.repository.BoardRepository;
import com.condos.board.repository.ReservationRepository;
import com.condos.board.repository.TaskRepository;
import com.condos.board.repository.UnitRepository;
import com.condos.board.security.JwtAuth;
import com.condos.board.service.BoardService;
import com.condos.board.service.ReservationService;
import com.condos.board.service.TaskService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.assertThat;
import org.springframework.web.server.ResponseStatusException;
import static org.assertj.core.api.Assertions.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.*;

/**
 * Evalúa los @PreAuthorize REALES de board-api (antes de S1-01 no se aplicaban)
 * con un contexto Spring mínimo: @EnableMethodSecurity + bean "jwtAuth" con
 * repositorios mock. "Permitido" = no lanza AccessDeniedException (los servicios
 * son mocks y pueden fallar después de la autorización; eso no importa aquí).
 */
@SpringJUnitConfig(BoardControllersSecurityTest.Cfg.class)
@org.springframework.test.context.TestPropertySource(properties = {"minio.bucket=test"})
class BoardControllersSecurityTest {

    @Configuration
    @EnableMethodSecurity
    @Import({ReservationController.class, TaskController.class, BoardController.class, UnitController.class,
            AmenityController.class, AnnouncementController.class, TaskCommentController.class, FilesController.class,
            WorkReportController.class})
    static class Cfg {
        @Bean BoardRepository boardRepository() { return mock(BoardRepository.class); }
        @Bean TaskRepository taskRepository() { return mock(TaskRepository.class); }
        @Bean UnitRepository unitRepository() { return mock(UnitRepository.class); }
        @Bean AmenityRepository amenityRepository() { return mock(AmenityRepository.class); }
        @Bean ReservationRepository reservationRepository() { return mock(ReservationRepository.class); }
        @Bean AnnouncementRepository announcementRepository() { return mock(AnnouncementRepository.class); }
        @Bean ReservationService reservationService() { return mock(ReservationService.class); }
        @Bean TaskService taskService() { return mock(TaskService.class); }
        @Bean com.condos.board.service.OrgTaskQueryService orgTaskQueryService() { return mock(com.condos.board.service.OrgTaskQueryService.class); }
        @Bean BoardService boardService() { return mock(BoardService.class); }
        @Bean com.condos.board.service.UnitService unitService() { return mock(com.condos.board.service.UnitService.class); }
        @Bean com.condos.board.service.AmenityService amenityService() { return mock(com.condos.board.service.AmenityService.class); }
        @Bean com.condos.board.service.AnnouncementService announcementService() { return mock(com.condos.board.service.AnnouncementService.class); }
        @Bean com.condos.board.service.AttachService attachService() { return mock(com.condos.board.service.AttachService.class); }
        @Bean com.condos.board.report.ReportConcurrency reportConcurrency() { return new com.condos.board.report.ReportConcurrency(); } // S9-02
        @Bean io.minio.MinioClient minioClient() { return mock(io.minio.MinioClient.class); }
        @Bean com.condos.board.files.FileStorageService fileStorageService() { return mock(com.condos.board.files.FileStorageService.class); }
        @Bean com.condos.board.evidence.EvidenceService evidenceService() { return mock(com.condos.board.evidence.EvidenceService.class); }
        @Bean com.condos.board.report.WorkReportService workReportService() { return mock(com.condos.board.report.WorkReportService.class); }
        @Bean com.condos.board.report.ReportImages reportImages() { return mock(com.condos.board.report.ReportImages.class); }

        @Bean
        JwtAuth jwtAuth(BoardRepository b, TaskRepository t, UnitRepository u, AmenityRepository a,
                        ReservationRepository r, AnnouncementRepository an) {
            return new JwtAuth(b, t, u, a, r, an);
        }
    }

    static final String ROOT = "000000000000000000000000";

    @Autowired ReservationController reservations;
    @Autowired TaskController tasks;
    @Autowired BoardController boards;
    @Autowired UnitController units;
    @Autowired AmenityController amenities;
    @Autowired AnnouncementController announcements;
    @Autowired TaskCommentController taskComments;
    @Autowired FilesController files;
    @Autowired WorkReportController workReport;
    @Autowired BoardRepository boardRepo;
    @Autowired UnitRepository unitRepo;
    @Autowired ReservationRepository reservationRepo;
    @Autowired TaskRepository taskRepo;
    @Autowired TaskService taskService;
    @Autowired BoardService boardService;
    @Autowired com.condos.board.service.OrgTaskQueryService orgTaskQuery;

    static Authentication auth(String userId, String... orgRolePairs) {
        List<Map<String, Object>> orgs = new ArrayList<>();
        List<String> roles = new ArrayList<>();
        for (int i = 0; i < orgRolePairs.length; i += 2) {
            orgs.add(Map.of("orgId", orgRolePairs[i], "role", orgRolePairs[i + 1]));
            roles.add(orgRolePairs[i + 1]);
        }
        var a = new UsernamePasswordAuthenticationToken(userId, null, List.of(new SimpleGrantedAuthority("ROLE_USER")));
        Map<String, Object> details = new HashMap<>();
        details.put("orgs", orgs);
        details.put("roles", roles);
        a.setDetails(details);
        return a;
    }

    static Authentication login(Authentication a) {
        SecurityContextHolder.getContext().setAuthentication(a);
        return a;
    }

    static void assertAllowed(Runnable call) {
        try {
            call.run();
        } catch (AccessDeniedException e) {
            fail("se esperaba acceso permitido, pero fue denegado", e);
        } catch (RuntimeException ignored) {
            // fallo posterior a la autorización (servicio mock): irrelevante para este test
        }
    }

    static void assertDenied(Runnable call) {
        assertThatThrownBy(call::run).isInstanceOf(AccessDeniedException.class);
    }

    /** BE-5: 403 por @PreAuthorize o por la regla de transición del controlador. */
    static void assertForbidden(Runnable call) {
        assertThatThrownBy(call::run).satisfiesAnyOf(
                e -> org.assertj.core.api.Assertions.assertThat(e).isInstanceOf(AccessDeniedException.class),
                e -> org.assertj.core.api.Assertions.assertThat(e)
                        .isInstanceOf(org.springframework.web.server.ResponseStatusException.class)
                        .extracting(x -> ((org.springframework.web.server.ResponseStatusException) x).getStatusCode().value())
                        .isEqualTo(403));
    }

    @BeforeEach
    void data() {
        reset(boardRepo, unitRepo, reservationRepo, taskRepo, taskService, orgTaskQuery);
        var a1 = new Board();
        a1.id = "A1";
        a1.orgId = "A";
        a1.supervisorUserId = "sup";          // S7-01: A1 es del supervisor "sup"
        var a2 = new Board();
        a2.id = "A2";
        a2.orgId = "A";
        a2.supervisorUserId = "sup2";         // A2: misma org, otro supervisor
        when(boardRepo.findById("A2")).thenReturn(Optional.of(a2));
        var t1 = com.condos.board.model.Task.builder().id("t1").boardId("A1").orgId("A")
                .assigneeId("op").status(com.condos.board.model.TaskStatus.OPEN).build();
        var t2 = com.condos.board.model.Task.builder().id("t2").boardId("A2").orgId("A")
                .assigneeId("op").status(com.condos.board.model.TaskStatus.IN_PROGRESS).build();
        when(taskRepo.findById("t1")).thenReturn(Optional.of(t1));
        when(taskRepo.findById("t2")).thenReturn(Optional.of(t2));
        when(taskService.get("t1")).thenReturn(Optional.of(t1));
        when(taskService.get("t2")).thenReturn(Optional.of(t2));
        var b1 = new Board();
        b1.id = "B1";
        b1.orgId = "B";
        when(boardRepo.findById("A1")).thenReturn(Optional.of(a1));
        when(boardRepo.findById("B1")).thenReturn(Optional.of(b1));
        when(unitRepo.findByResidentUserId(anyString())).thenReturn(List.of());
        when(unitRepo.findByResidentUserId("res")).thenReturn(List.of(
                Unit.builder().id("A1-1").boardId("A1").orgId("A").residentUserId("res").build()));
        when(reservationRepo.findById("rA")).thenReturn(Optional.of(
                Reservation.builder().id("rA").orgId("A").boardId("A1").requestedBy("res").build()));
    }

    @AfterEach
    void clear() {
        SecurityContextHolder.clearContext();
    }

    // ---------- S1-12 (b): OPERATIVO cancela reservaciones de su org ----------

    @Test
    void operativoOfOrgCanCancelReservation() {
        login(auth("op", "A", "OPERATIVO"));
        assertAllowed(() -> reservations.cancel("rA"));
    }

    @Test
    void operativoOfOtherOrgCannotCancel() {
        login(auth("op", "B", "OPERATIVO"));
        assertDenied(() -> reservations.cancel("rA"));
    }

    @Test
    void requesterCanCancelOtherCondominoCannot() {
        login(auth("res", "A", "CONDOMINO"));
        assertAllowed(() -> reservations.cancel("rA"));
        login(auth("otro", "A", "CONDOMINO"));
        assertDenied(() -> reservations.cancel("rA"));
    }

    // ---------- S1-12 / R5: SUPERADMIN en GET /tasks?orgId ----------

    @Test
    void superadminCanListTasksOfAnyOrg() {
        var root = login(auth("root", ROOT, "SUPERADMIN"));
        assertAllowed(() -> tasks.listByAssignee("A", null, null, null, null, false, null, 0, 100, "dueDate", null, root));
    }

    @Test
    void staffOfOtherOrgCannotListTasks() {
        var admin = login(auth("adm", "B", "ADMINISTRADOR"));
        assertDenied(() -> tasks.listByAssignee("A", null, null, null, null, false, null, 0, 100, "dueDate", null, admin));
    }

    // ---------- S1-13: matriz representativa, un endpoint por controller ----------

    @Test
    void boardGet_staffOwnOrgAllowed_otherOrgAndCondominoDenied() {
        login(auth("adm", "A", "ADMINISTRADOR"));
        assertAllowed(() -> boards.get("A1"));
        assertDenied(() -> boards.get("B1"));
        login(auth("res", "A", "CONDOMINO"));
        assertDenied(() -> boards.get("A1"));
    }

    /** S10-04 (ARQ-49): PUT /tasks/{id} solo ADMINISTRADOR/SUPERVISOR del board; el OPERATIVO no, aunque la haya reportado. */
    @Test
    void taskUpdate_onlyManagersOfTheBoard() {
        var req = new com.condos.board.api.dto.UpdateTaskRequest("Fuga", null, null, null);
        when(taskService.update(any(), any(), any(), any(), any())).thenReturn(
                com.condos.board.model.Task.builder().id("t1").boardId("A1").orgId("A").build());
        login(auth("adm", "A", "ADMINISTRADOR"));
        assertAllowed(() -> tasks.update("t1", req, SecurityContextHolder.getContext().getAuthentication()));
        login(auth("sup", "A", "SUPERVISOR"));
        assertAllowed(() -> tasks.update("t1", req, SecurityContextHolder.getContext().getAuthentication()));
        login(auth("sup2", "A", "SUPERVISOR"));
        assertDenied(() -> tasks.update("t1", req, SecurityContextHolder.getContext().getAuthentication()));
        // el operativo asignado (y además quien la reportó) → 403
        var mine = com.condos.board.model.Task.builder().id("t1").boardId("A1").orgId("A").assigneeId("op").reportedBy("op")
                .status(com.condos.board.model.TaskStatus.OPEN).build();
        when(taskRepo.findById("t1")).thenReturn(Optional.of(mine));
        login(auth("op", "A", "OPERATIVO"));
        assertDenied(() -> tasks.update("t1", req, SecurityContextHolder.getContext().getAuthentication()));
        // el condómino que la reportó sí corrige el título (sin tocar responsable ni fecha)
        // S11-03 (ARQ-70): por la unidad de la incidencia
        var reported = com.condos.board.model.Task.builder().id("t1").boardId("A1").orgId("A").reportedBy("res").unitId("A1-1").build();
        when(taskRepo.findById("t1")).thenReturn(Optional.of(reported));
        when(unitRepo.findById("A1-1")).thenReturn(Optional.of(
                Unit.builder().id("A1-1").boardId("A1").orgId("A").residentUserIds(List.of("res")).build()));
        login(auth("res", "A", "CONDOMINO"));
        clearInvocations(taskService);
        var withAssignee = new com.condos.board.api.dto.UpdateTaskRequest("Fuga", null, "op", null);
        tasks.update("t1", withAssignee, SecurityContextHolder.getContext().getAuthentication());
        verify(taskService).update("t1", "Fuga", null, null, null);
    }

    /** S10-04 (ARQ-48): el assigneeId que manda un condómino se ignora (queda el supervisor del board). */
    @Test
    void residentCannotChooseAssignee() {
        var a1 = new Board(); a1.id = "A1"; a1.orgId = "A"; a1.supervisorUserId = "sup";
        when(boardService.get("A1")).thenReturn(Optional.of(a1));
        when(taskService.create(any(), any(), any(), any(), any(), any(), any(), any())).thenReturn(
                com.condos.board.model.Task.builder().id("tn").boardId("A1").orgId("A").build());
        var mine = Unit.builder().id("A1-1").boardId("A1").orgId("A").residentUserIds(List.of("res")).build();
        when(unitRepo.findById("A1-1")).thenReturn(Optional.of(mine));
        login(auth("res", "A", "CONDOMINO"));
        tasks.create("A1", new com.condos.board.api.dto.CreateTaskRequest("Fuga", null, "op", null, "A1-1"),
                SecurityContextHolder.getContext().getAuthentication());
        verify(taskService).create("A", "A1", "Fuga", null, "sup", null, "res", "A1-1");
        login(auth("adm", "A", "ADMINISTRADOR"));
        tasks.create("A1", new com.condos.board.api.dto.CreateTaskRequest("Poda", null, "op", null, null),
                SecurityContextHolder.getContext().getAuthentication());
        verify(taskService).create("A", "A1", "Poda", null, "op", null, "adm", null);
    }

    /** S11-03 (ARQ-70): el condómino reporta desde una unidad SUYA del board; si no la manda y tiene una sola, esa. */
    @Test
    void residentReportsFromOwnUnitOnly() {
        var a1 = new Board(); a1.id = "A1"; a1.orgId = "A";
        when(boardService.get("A1")).thenReturn(Optional.of(a1));
        when(taskService.create(any(), any(), any(), any(), any(), any(), any(), any())).thenReturn(
                com.condos.board.model.Task.builder().id("tn").boardId("A1").orgId("A").build());
        var mine = Unit.builder().id("A1-1").boardId("A1").orgId("A").residentUserIds(List.of("res")).build();
        var neighbor = Unit.builder().id("A1-2").boardId("A1").orgId("A").residentUserIds(List.of("otro")).build();
        var otherBoard = Unit.builder().id("A2-1").boardId("A2").orgId("A").residentUserIds(List.of("res")).build();
        when(unitRepo.findById("A1-1")).thenReturn(Optional.of(mine));
        when(unitRepo.findById("A1-2")).thenReturn(Optional.of(neighbor));
        when(unitRepo.findById("A2-1")).thenReturn(Optional.of(otherBoard));
        when(unitRepo.findByResidentUserId("res")).thenReturn(List.of(mine, otherBoard));
        login(auth("res", "A", "CONDOMINO"));
        var me = SecurityContextHolder.getContext().getAuthentication();
        for (String bad : List.of("A1-2", "A2-1", "no-existe")) {
            assertThatThrownBy(() -> tasks.create("A1", new com.condos.board.api.dto.CreateTaskRequest("X", null, null, null, bad), me))
                    .isInstanceOfSatisfying(ResponseStatusException.class, e -> assertThat(e.getStatusCode().value()).isEqualTo(403));
        }
        tasks.create("A1", new com.condos.board.api.dto.CreateTaskRequest("Sin unidad", null, null, null, null), me);
        verify(taskService).create("A", "A1", "Sin unidad", null, null, null, "res", "A1-1"); // la única suya en A1
        var second = Unit.builder().id("A1-3").boardId("A1").orgId("A").residentUserIds(List.of("res")).build();
        when(unitRepo.findByResidentUserId("res")).thenReturn(List.of(mine, second));
        assertThatThrownBy(() -> tasks.create("A1", new com.condos.board.api.dto.CreateTaskRequest("Y", null, null, null, null), me))
                .isInstanceOfSatisfying(ResponseStatusException.class, e -> assertThat(e.getStatusCode().value()).isEqualTo(400));
    }

    /** S10-03 (ARQ-68): dar/quitar acceso a la unidad: ADMINISTRADOR y SUPERVISOR de ese board; nunca OPERATIVO/CONDOMINO. */
    @Test
    void unitResidents_onlyAdminAndOwnSupervisor() {
        when(unitRepo.findById("A1-1")).thenReturn(Optional.of(
                Unit.builder().id("A1-1").boardId("A1").orgId("A").residentUserIds(List.of("res")).build()));
        var req = new UnitController.ResidentReq("c2");
        for (var who : List.of(auth("adm", "A", "ADMINISTRADOR"), auth("sup", "A", "SUPERVISOR"))) {
            login(who);
            assertAllowed(() -> units.addResident("A1-1", req));
            assertAllowed(() -> units.removeResident("A1-1", "res"));
        }
        for (var who : List.of(auth("sup2", "A", "SUPERVISOR"), auth("op", "A", "OPERATIVO"),
                auth("res", "A", "CONDOMINO"), auth("adm-b", "B", "ADMINISTRADOR"))) {
            login(who);
            assertDenied(() -> units.addResident("A1-1", req));
            assertDenied(() -> units.removeResident("A1-1", "res"));
        }
        // el OPERATIVO da de alta unidades, pero sin dar acceso a nadie
        login(auth("op", "A", "OPERATIVO"));
        var withResident = new com.condos.board.api.dto.CreateUnitRequest("A-9", null, "c2", null, null);
        assertForbidden(() -> units.create("A1", withResident, SecurityContextHolder.getContext().getAuthentication()));
        var plain = new com.condos.board.api.dto.CreateUnitRequest("A-9", null, null, null, null);
        assertAllowed(() -> units.create("A1", plain, SecurityContextHolder.getContext().getAuthentication()));
    }

    @Test
    void unitList_staffAllowed_residentDenied() {
        login(auth("op", "A", "OPERATIVO"));
        assertAllowed(() -> units.list("A1", null, 0, 50, "identifier", null, false));
        login(auth("res", "A", "CONDOMINO"));
        assertDenied(() -> units.list("A1", null, 0, 50, "identifier", null, false));
    }

    @Test
    void amenityList_residentOfBoardAllowed_otherBoardDenied() {
        login(auth("res", "A", "CONDOMINO"));
        assertAllowed(() -> amenities.list("A1", false));
        assertDenied(() -> amenities.list("B1", false));
    }

    @Test
    void announcementCreate_staffAllowed_condominoDenied() {
        var sup = login(auth("sup", "A", "SUPERVISOR"));
        assertAllowed(() -> announcements.create("A1", null, sup));
        var res = login(auth("res", "A", "CONDOMINO"));
        assertDenied(() -> announcements.create("A1", null, res));
    }

    @Test
    void taskList_staffAllowed_otherOrgDenied() {
        login(auth("adm", "A", "ADMINISTRADOR"));
        assertAllowed(() -> tasks.list("A1", null, 0, 20, "createdAt", null, false));
        assertDenied(() -> tasks.list("B1", null, 0, 20, "createdAt", null, false));
    }

    @Test
    void taskCommentComplete_staffAllowed_otherOrgDenied() {
        // S2-04: presign se eliminó; complete conserva la autorización por board
        var adm = login(auth("adm", "A", "ADMINISTRADOR"));
        assertAllowed(() -> taskComments.complete("A1", "t1", null, adm));
        var other = login(auth("adm", "B", "ADMINISTRADOR"));
        assertDenied(() -> taskComments.complete("A1", "t1", null, other));
    }

    @Test
    void filesRequireAuthentication() {
        SecurityContextHolder.getContext().setAuthentication(new org.springframework.security.authentication.AnonymousAuthenticationToken(
                "k", "anon", List.of(new SimpleGrantedAuthority("ROLE_ANONYMOUS"))));
        assertThatThrownBy(() -> files.download(new org.springframework.mock.web.MockHttpServletRequest(),
                new org.springframework.mock.web.MockHttpServletResponse(), null))
                .isInstanceOf(AccessDeniedException.class);
    }

    // ===================== S7-01 (ARQ-39b) / BE-3 / BE-5 =====================

    @Test
    void supervisorOnlyReachesAssignedBoards() {
        login(auth("sup", "A", "SUPERVISOR"));
        assertAllowed(() -> boards.get("A1"));
        assertDenied(() -> boards.get("A2"));
        assertAllowed(() -> tasks.list("A1", null, 0, 20, "createdAt", null, false));
        assertDenied(() -> tasks.list("A2", null, 0, 20, "createdAt", null, false));
        assertAllowed(() -> tasks.get("t1"));
        assertDenied(() -> tasks.get("t2"));
        assertDenied(() -> taskComments.listComments("A2", "t2", 0, 20));
        // ADMINISTRADOR de la org: ambos
        login(auth("adm", "A", "ADMINISTRADOR"));
        assertAllowed(() -> boards.get("A2"));
        assertAllowed(() -> tasks.get("t2"));
    }

    @Test
    void taskSubresourcesRequireTaskOfPathBoard() {
        // BE-3 (SEC-11): t2 es de A2; usar en la URL el board A1 (al que sí tiene acceso) → 403.
        var adm = login(auth("adm", "A", "ADMINISTRADOR"));
        assertDenied(() -> taskComments.listComments("A1", "t2", 0, 20));
        assertDenied(() -> taskComments.listAttachments("A1", "t2", 0, 20, adm));
        assertDenied(() -> taskComments.complete("A1", "t2", null, adm));
        assertAllowed(() -> taskComments.listComments("A2", "t2", 0, 20));
        // S8-01: retirar, mover y la bitácora también exigen que la tarea sea del board de la ruta
        assertDenied(() -> taskComments.removeAttachment("A1", "t2", "x", null, adm));
        assertDenied(() -> taskComments.changePhase("A1", "t2", "x", null, adm));
        assertDenied(() -> taskComments.events("A1", "t2"));
        assertAllowed(() -> taskComments.events("A2", "t2"));
    }

    @Test
    void workReportOnlyForAdminSuperadminAndSupervisorOfTheBoard() {
        // S8-03: el supervisor de A1 sí; el de A1 en A2 no; operativo y condómino no; otra org no.
        assertAllowed(() -> workReport.get("A1", "2026-12-01", "2026-12-31", login(auth("sup", "A", "SUPERVISOR"))));
        assertDenied(() -> workReport.get("A2", "2026-12-01", "2026-12-31", login(auth("sup", "A", "SUPERVISOR"))));
        assertDenied(() -> workReport.pdf("A2", "2026-12-01", "2026-12-31", login(auth("sup", "A", "SUPERVISOR"))));
        assertDenied(() -> workReport.get("A1", "2026-12-01", "2026-12-31", login(auth("op", "A", "OPERATIVO"))));
        assertDenied(() -> workReport.get("A1", "2026-12-01", "2026-12-31", login(auth("res", "A", "CONDOMINO"))));
        assertDenied(() -> workReport.get("A1", "2026-12-01", "2026-12-31", login(auth("adm", "B", "ADMINISTRADOR"))));
        assertAllowed(() -> workReport.get("A2", "2026-12-01", "2026-12-31", login(auth("adm", "A", "ADMINISTRADOR"))));
    }

    @Test
    void evidenceEndpointsFollowSupervisorScopeAndExcludeResidents() {
        // S8-01: el supervisor de A1 no alcanza t2 (A2); un condómino que no reportó ni está asignado tampoco.
        var sup = login(auth("sup", "A", "SUPERVISOR"));
        assertDenied(() -> taskComments.removeAttachment("A2", "t2", "x", null, sup));
        assertDenied(() -> taskComments.events("A2", "t2"));
        var res = login(auth("res-x", "A", "CONDOMINO"));
        assertDenied(() -> taskComments.removeAttachment("A1", "t1", "x", null, res));
        assertDenied(() -> taskComments.changePhase("A1", "t1", "x", null, res));
        var adm = login(auth("adm", "A", "ADMINISTRADOR"));
        assertAllowed(() -> taskComments.removeAttachment("A2", "t2", "x", null, adm));
    }

    @Test
    void assigneeOnlyAdvancesForward() {
        // BE-5: el operativo asignado solo OPEN→IN_PROGRESS→DONE; cancelar/reabrir → 403.
        var op = login(auth("op", "A", "OPERATIVO"));
        assertAllowed(() -> tasks.changeStatus("t1", new com.condos.board.api.dto.StatusReq(com.condos.board.model.TaskStatus.IN_PROGRESS), op));
        assertForbidden(() -> tasks.changeStatus("t1", new com.condos.board.api.dto.StatusReq(com.condos.board.model.TaskStatus.CANCELED), op));
        assertForbidden(() -> tasks.changeStatus("t1", new com.condos.board.api.dto.StatusReq(com.condos.board.model.TaskStatus.DONE), op));
        assertAllowed(() -> tasks.changeStatus("t2", new com.condos.board.api.dto.StatusReq(com.condos.board.model.TaskStatus.DONE), op));
        assertForbidden(() -> tasks.changeStatus("t2", new com.condos.board.api.dto.StatusReq(com.condos.board.model.TaskStatus.OPEN), op));
        // El supervisor de A1 sí puede cancelar t1; no puede tocar t2 (A2 no es suyo).
        var sup = login(auth("sup", "A", "SUPERVISOR"));
        assertAllowed(() -> tasks.changeStatus("t1", new com.condos.board.api.dto.StatusReq(com.condos.board.model.TaskStatus.CANCELED), sup));
        assertForbidden(() -> tasks.changeStatus("t2", new com.condos.board.api.dto.StatusReq(com.condos.board.model.TaskStatus.CANCELED), sup));
    }

    // ===================== S7-05 (S7-REV-01) =====================

    @Test
    void onlyAdminCreatesBoardsAndAssignsSupervisor() {
        var req = new com.condos.board.api.dto.CreateBoardRequest("A", "Nuevo", null, null, null);
        login(auth("sup", "A", "SUPERVISOR"));
        assertDenied(() -> boards.create(req));
        login(auth("adm", "A", "ADMINISTRADOR"));
        assertAllowed(() -> boards.create(req));

        var a1 = boardRepo.findById("A1").orElseThrow();
        when(boardService.get("A1")).thenReturn(Optional.of(a1));
        var sup = login(auth("sup", "A", "SUPERVISOR"));
        // cambiar o quitar el supervisor → 403
        assertForbidden(() -> boards.update("A1", new com.condos.board.api.dto.UpdateBoardRequest("X", null, "sup2", "Otro"), sup));
        assertForbidden(() -> boards.update("A1", new com.condos.board.api.dto.UpdateBoardRequest("X", null, "", null), sup));
        // mismo supervisor (el formulario lo reenvía) o sin campo → se permite y no se tocan los campos de supervisor
        reset(boardService);
        when(boardService.get("A1")).thenReturn(Optional.of(a1));
        when(boardService.update(any(), any(), any(), any(), any())).thenReturn(a1);
        boards.update("A1", new com.condos.board.api.dto.UpdateBoardRequest("X", null, "sup", "Nombre cambiado"), sup);
        boards.update("A1", new com.condos.board.api.dto.UpdateBoardRequest("X", null, null, null), sup);
        verify(boardService, times(2)).update("A1", "X", null, null, null);
        // ADMINISTRADOR sí reasigna
        var adm = login(auth("adm", "A", "ADMINISTRADOR"));
        boards.update("A1", new com.condos.board.api.dto.UpdateBoardRequest("X", null, "sup2", "Otro"), adm);
        verify(boardService).update("A1", "X", null, "sup2", "Otro");
    }

    // ===================== TAREAS-ORG: GET /tasks/org =====================

    private com.condos.board.service.OrgTaskQueryService.Filter listOrgFilter(String orgId, String boardId, Authentication a) {
        when(orgTaskQuery.list(any(), anyInt(), anyInt(), any(), any()))
                .thenReturn(new org.springframework.data.domain.PageImpl<>(List.of()));
        tasks.listOrg(orgId, boardId, null, null, false, false, null, 0, 50, "createdAt",
                org.springframework.data.domain.Sort.Direction.DESC, a);
        var cap = org.mockito.ArgumentCaptor.forClass(com.condos.board.service.OrgTaskQueryService.Filter.class);
        verify(orgTaskQuery, atLeastOnce()).list(cap.capture(), anyInt(), anyInt(), any(), any());
        reset(orgTaskQuery);
        return cap.getValue();
    }

    @Test
    void orgTasks_adminSeesWholeOrgAndAnyOwnBoard() {
        var adm = login(auth("adm", "A", "ADMINISTRADOR"));
        var f = listOrgFilter("A", null, adm);
        org.assertj.core.api.Assertions.assertThat(f.orgId()).isEqualTo("A");
        org.assertj.core.api.Assertions.assertThat(f.boardScope()).isNull();   // las 2 boards de la org
        org.assertj.core.api.Assertions.assertThat(listOrgFilter("A", "A2", adm).boardId()).isEqualTo("A2");
        // board de otra org u org ajena → 403
        assertDenied(() -> tasks.listOrg("A", "B1", null, null, false, false, null, 0, 50, "createdAt", null, adm));
        assertDenied(() -> tasks.listOrg("B", null, null, null, false, false, null, 0, 50, "createdAt", null, adm));
    }

    @Test
    void orgTasks_supervisorOnlyOwnBoards() {
        var a1 = boardRepo.findById("A1").orElseThrow();
        when(boardRepo.findByOrgIdAndSupervisorUserId("A", "sup")).thenReturn(List.of(a1));
        var sup = login(auth("sup", "A", "SUPERVISOR"));
        org.assertj.core.api.Assertions.assertThat(listOrgFilter("A", null, sup).boardScope()).containsExactly("A1");
        org.assertj.core.api.Assertions.assertThat(listOrgFilter("A", "A1", sup).boardId()).isEqualTo("A1");
        assertForbidden(() -> tasks.listOrg("A", "A2", null, null, false, false, null, 0, 50, "createdAt", null, sup));
        verifyNoInteractions(orgTaskQuery);
        // SUPERVISOR + OPERATIVO en la org: en este endpoint (solo ADMINISTRADOR/SUPERVISOR) sigue con su alcance.
        var supOp = login(auth("sup", "A", "SUPERVISOR", "A", "OPERATIVO"));
        org.assertj.core.api.Assertions.assertThat(listOrgFilter("A", null, supOp).boardScope()).containsExactly("A1");
    }

    @Test
    void orgTasks_operativoCondominoAndOtherOrgDenied() {
        var op = login(auth("op", "A", "OPERATIVO"));
        assertDenied(() -> tasks.listOrg("A", null, null, null, false, false, null, 0, 50, "createdAt", null, op));
        var res = login(auth("res", "A", "CONDOMINO"));
        assertDenied(() -> tasks.listOrg("A", null, null, null, false, false, null, 0, 50, "createdAt", null, res));
        var admB = login(auth("adm", "B", "ADMINISTRADOR"));
        assertDenied(() -> tasks.listOrg("A", null, null, null, false, false, null, 0, 50, "createdAt", null, admB));
        verifyNoInteractions(orgTaskQuery);
        var root = login(auth("root", ROOT, "SUPERADMIN"));
        org.assertj.core.api.Assertions.assertThat(listOrgFilter("A", null, root).boardScope()).isNull();
        assertForbidden(() -> tasks.listOrg("A", "B1", null, null, false, false, null, 0, 50, "createdAt", null, root));
    }

    // ===================== S9-01 (ARQ-56): adjuntos del OPERATIVO =====================

    @Test
    void operativoSeesAttachmentsOnlyOnBoardsWithAssignedTasks() {
        when(taskRepo.existsByBoardIdAndAssigneeIdAndStatusNot("A1", "op-a1", com.condos.board.model.TaskStatus.ARCHIVED))
                .thenReturn(true);
        var opA1 = login(auth("op-a1", "A", "OPERATIVO"));     // tarea asignada en A1, no en A2
        assertAllowed(() -> taskComments.listAttachments("A1", "t1", 0, 20, opA1));
        assertDenied(() -> taskComments.listAttachments("A2", "t2", 0, 20, opA1));
        assertDenied(() -> taskComments.complete("A2", "t2", null, opA1));
        assertDenied(() -> taskComments.removeAttachment("A2", "t2", "x", null, opA1));
        var opNone = login(auth("op-none", "A", "OPERATIVO"));  // sin tareas
        assertDenied(() -> taskComments.listAttachments("A1", "t1", 0, 20, opNone));
        // el asignado de la tarea sigue entrando (t2 es de "op")
        var op = login(auth("op", "A", "OPERATIVO"));
        assertAllowed(() -> taskComments.listAttachments("A2", "t2", 0, 20, op));
        // ADMINISTRADOR y SUPERVISOR de su board sin cambios
        var adm = login(auth("adm", "A", "ADMINISTRADOR"));
        assertAllowed(() -> taskComments.listAttachments("A2", "t2", 0, 20, adm));
        var sup = login(auth("sup", "A", "SUPERVISOR"));
        assertAllowed(() -> taskComments.listAttachments("A1", "t1", 0, 20, sup));
        assertDenied(() -> taskComments.listAttachments("A2", "t2", 0, 20, sup));
    }
}
