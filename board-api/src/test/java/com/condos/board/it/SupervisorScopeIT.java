package com.condos.board.it;

import com.condos.board.model.*;
import com.condos.board.repository.*;
import com.condos.board.security.JwtAuth;
import com.condos.board.service.BoardReportsServiceImpl;
import com.condos.board.service.BoardServiceImpl;
import com.condos.board.service.TaskService;
import com.condos.board.stats.TaskStatsService;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import org.junit.jupiter.api.*;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.repository.support.MongoRepositoryFactory;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.MongoDBContainer;

import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * S7-01 (ARQ-39b) con Mongo real: un SUPERVISOR asignado a 1 de 2 boards de su org solo alcanza ese board en cada
 * familia de recursos (board, unidades, amenidades, reservas, comunicados, tareas y sus sub-recursos), los listados
 * y agregados (boards, tareas de otra persona, stats, reportes) solo traen el suyo; el ADMINISTRADOR ve ambos.
 * BE-4: completedAt se fija al pasar a DONE y se limpia al reabrir.
 */
@Tag("it")
class SupervisorScopeIT {

    static MongoDBContainer mongoC;
    static MongoClient client;

    MongoTemplate mongo;
    BoardRepository boards;
    TaskRepository tasks;
    UnitRepository units;
    AmenityRepository amenities;
    ReservationRepository reservations;
    AnnouncementRepository announcements;
    JwtAuth jwt;

    String mine, other;
    String taskMine, taskOther, unitMine, unitOther, amenityMine, amenityOther, resMine, resOther, annMine, annOther;

    static final List<String> STAFF = List.of("ADMINISTRADOR", "SUPERVISOR", "OPERATIVO");
    static final List<String> MANAGERS = List.of("ADMINISTRADOR", "SUPERVISOR");

    @BeforeAll
    static void start() {
        assumeTrue(DockerClientFactory.instance().isDockerAvailable(), "Docker no disponible");
        mongoC = new MongoDBContainer("mongo:7");
        mongoC.start();
        client = MongoClients.create(mongoC.getConnectionString());
    }

    @AfterAll
    static void stop() {
        if (client != null) client.close();
        if (mongoC != null) mongoC.stop();
    }

    static Authentication auth(String sub, String org, String role) {
        var a = new UsernamePasswordAuthenticationToken(sub, null, List.of(new SimpleGrantedAuthority("ROLE_USER")));
        a.setDetails(Map.of("orgs", List.of(Map.of("orgId", org, "role", role)), "roles", List.of(role)));
        return a;
    }

    @BeforeEach
    void seed() {
        mongo = new MongoTemplate(client, "condos_scope_it");
        mongo.getDb().drop();
        var f = new MongoRepositoryFactory(mongo);
        boards = f.getRepository(BoardRepository.class);
        tasks = f.getRepository(TaskRepository.class);
        units = f.getRepository(UnitRepository.class);
        amenities = f.getRepository(AmenityRepository.class);
        reservations = f.getRepository(ReservationRepository.class);
        announcements = f.getRepository(AnnouncementRepository.class);
        jwt = new JwtAuth(boards, tasks, units, amenities, reservations, announcements);

        var b1 = new Board(); b1.orgId = "A"; b1.name = "Torres del Sol"; b1.supervisorUserId = "sup-1";
        var b2 = new Board(); b2.orgId = "A"; b2.name = "Los Arcos"; b2.supervisorUserId = "sup-2";
        mine = boards.save(b1).id;
        other = boards.save(b2).id;

        Instant past = Instant.now().minus(2, ChronoUnit.DAYS);
        taskMine = tasks.save(Task.newTask("A", mine, "Fuga", null, "op-1", past, "adm")).getId();
        taskOther = tasks.save(Task.newTask("A", other, "Poda", null, "sup-1", past, "adm")).getId();
        unitMine = units.save(Unit.newUnit("A", mine, "A-101", null, null, null)).getId();
        unitOther = units.save(Unit.newUnit("A", other, "B-101", null, null, null)).getId();
        amenityMine = amenities.save(Amenity.builder().orgId("A").boardId(mine).name("Alberca").build()).getId();
        amenityOther = amenities.save(Amenity.builder().orgId("A").boardId(other).name("Salón").build()).getId();
        resMine = reservations.save(Reservation.builder().orgId("A").boardId(mine).amenityId(amenityMine).build()).getId();
        resOther = reservations.save(Reservation.builder().orgId("A").boardId(other).amenityId(amenityOther).build()).getId();
        annMine = announcements.save(Announcement.builder().orgId("A").boardId(mine).title("Aviso").build()).getId();
        annOther = announcements.save(Announcement.builder().orgId("A").boardId(other).title("Aviso").build()).getId();
    }

    @Test
    void supervisorCannotReassignOrRemoveSupervisorOfOwnBoard() {
        // S7-05 (S7-REV-01) con Mongo real: el cuerpo de PUT /boards/{id} (tras el @PreAuthorize, que el supervisor pasa en su board).
        var ctl = new com.condos.board.api.BoardController(new BoardServiceImpl(boards, mongo), jwt);
        var sup = auth("sup-1", "A", "SUPERVISOR");
        for (String target : new String[]{"sup-2", ""}) {
            try {
                ctl.update(mine, new com.condos.board.api.dto.UpdateBoardRequest("Torres", null, target, "Otro"), sup);
                Assertions.fail("se esperaba 403");
            } catch (org.springframework.web.server.ResponseStatusException e) {
                assertThat(e.getStatusCode().value()).isEqualTo(403);
            }
        }
        assertThat(boards.findById(mine).orElseThrow().supervisorUserId).isEqualTo("sup-1");
        // reenviar el mismo supervisor (como hace el formulario) sí guarda el resto y no toca el supervisor
        var r = ctl.update(mine, new com.condos.board.api.dto.UpdateBoardRequest("Torres II", null, "sup-1", "Nombre X"), sup);
        assertThat(r.name()).isEqualTo("Torres II");
        var saved = boards.findById(mine).orElseThrow();
        assertThat(saved.supervisorUserId).isEqualTo("sup-1");
        assertThat(saved.supervisorName).isNull();
        // el ADMINISTRADOR sí reasigna
        ctl.update(mine, new com.condos.board.api.dto.UpdateBoardRequest("Torres II", null, "sup-2", "Sup Dos"), auth("adm", "A", "ADMINISTRADOR"));
        assertThat(boards.findById(mine).orElseThrow().supervisorUserId).isEqualTo("sup-2");
    }

    @Test
    void supervisorReachesOnlyAssignedBoardInEveryFamily() {
        var sup = auth("sup-1", "A", "SUPERVISOR");
        assertThat(jwt.hasAccessToBoard(sup, mine, STAFF)).isTrue();
        assertThat(jwt.hasAccessToBoard(sup, other, STAFF)).isFalse();
        assertThat(jwt.hasAccessToTask(sup, taskMine, STAFF)).isTrue();
        assertThat(jwt.hasAccessToTask(sup, taskOther, STAFF)).isFalse();
        assertThat(jwt.hasAccessToUnit(sup, unitMine, MANAGERS)).isTrue();
        assertThat(jwt.hasAccessToUnit(sup, unitOther, MANAGERS)).isFalse();
        assertThat(jwt.hasAccessToAmenity(sup, amenityMine, MANAGERS)).isTrue();
        assertThat(jwt.hasAccessToAmenity(sup, amenityOther, MANAGERS)).isFalse();
        assertThat(jwt.hasAccessToReservation(sup, resMine, STAFF)).isTrue();
        assertThat(jwt.hasAccessToReservation(sup, resOther, STAFF)).isFalse();
        assertThat(jwt.hasAccessToAnnouncement(sup, annMine, MANAGERS)).isTrue();
        assertThat(jwt.hasAccessToAnnouncement(sup, annOther, MANAGERS)).isFalse();
        assertThat(jwt.canManageTask(sup, taskOther)).isFalse();
        // ... pero lo que tiene ASIGNADO lo sigue viendo como asignado (regla de "Mis tareas")
        assertThat(jwt.isAssignedToTask(sup, taskOther)).isTrue();
    }

    @Test
    void adminAndOperativeKeepTheirRules() {
        var adm = auth("adm", "A", "ADMINISTRADOR");
        var op = auth("op-9", "A", "OPERATIVO");
        for (var a : List.of(adm, op)) {
            assertThat(jwt.hasAccessToBoard(a, mine, STAFF)).isTrue();
            assertThat(jwt.hasAccessToBoard(a, other, STAFF)).isTrue();
            assertThat(jwt.hasAccessToTask(a, taskOther, STAFF)).isTrue();
        }
        assertThat(jwt.supervisorBoardScope(adm, "A")).isNull();
        assertThat(jwt.supervisorBoardScope(op, "A")).isNull();
        // otra org: nada
        assertThat(jwt.hasAccessToBoard(auth("sup-1", "B", "SUPERVISOR"), mine, STAFF)).isFalse();
    }

    @Test
    void listsAndAggregatesOnlyBringOwnBoards() {
        var sup = auth("sup-1", "A", "SUPERVISOR");
        Set<String> scope = jwt.supervisorBoardScope(sup, "A");
        assertThat(scope).containsExactly(mine);

        var boardService = new BoardServiceImpl(boards, mongo);
        assertThat(boardService.listForSupervisor("A", "sup-1", null, 0, 50, "createdAt", Sort.Direction.DESC, false)
                .getContent()).extracting(b -> b.id).containsExactly(mine);
        assertThat(boardService.listActive("A", null, 0, 50, "createdAt", Sort.Direction.DESC).getContent()).hasSize(2);

        var stats = new TaskStatsService(mongo);
        assertThat(stats.openCount("A", scope).count()).isEqualTo(1);
        assertThat(stats.openCount("A").count()).isEqualTo(2);
        assertThat(stats.overdueCount("A", scope).count()).isEqualTo(1);
        LocalDate today = LocalDate.now();
        assertThat(stats.byBoard("A", today.minusDays(1), today.plusDays(1), scope))
                .extracting(r -> r.boardId()).containsExactly(mine);

        var reports = new BoardReportsServiceImpl(mongo);
        var r = reports.buildReport("A", today.minusDays(1), today.plusDays(1), scope);
        assertThat(r.activeBoards()).isEqualTo(1);
        assertThat(r.openTasks()).isEqualTo(1);
        assertThat(reports.buildReport("A", today.minusDays(1), today.plusDays(1)).openTasks()).isEqualTo(2);

        // Tareas de OTRA persona: solo las de sus boards. Las suyas (asignadas) se listan sin alcance.
        var taskService = new TaskService(tasks);
        assertThat(taskService.listByAssignee("A", "op-1", null, false, null, 0, 50, "dueDate", Sort.Direction.ASC, Set.of(other))
                .getContent()).isEmpty();
        assertThat(taskService.listByAssignee("A", "op-1", null, false, null, 0, 50, "dueDate", Sort.Direction.ASC, scope)
                .getContent()).hasSize(1);
    }

    /** S10-04 (ARQ-48): al cambiar el supervisor, sus tareas abiertas del board quedan sin asignar y queda en la actividad. */
    @Test
    void changingSupervisorClearsItsOpenTasks() {
        String open = tasks.save(Task.newTask("A", mine, "Pintura", null, "sup-1", null, "adm")).getId();
        var doneTask = Task.newTask("A", mine, "Jardín", null, "sup-1", null, "adm");
        doneTask.setStatus(TaskStatus.DONE);
        String done = tasks.save(doneTask).getId();
        String opTask = tasks.save(Task.newTask("A", mine, "Bomba", null, "op-1", null, "adm")).getId();
        var boardService = new BoardServiceImpl(boards, mongo);
        boardService.update(mine, null, null, "sup-3", "Nuevo");
        assertThat(tasks.findById(open).orElseThrow().getAssigneeId()).isNull();
        assertThat(tasks.findById(done).orElseThrow().getAssigneeId()).isEqualTo("sup-1");
        assertThat(tasks.findById(opTask).orElseThrow().getAssigneeId()).isEqualTo("op-1");
        assertThat(tasks.findById(taskOther).orElseThrow().getAssigneeId()).isEqualTo("sup-1"); // otro board: sin cambios
        var events = mongo.findAll(TaskEvent.class);
        assertThat(events).extracting(TaskEvent::getTaskId).containsExactly(open);
        assertThat(events.get(0).getType()).isEqualTo(TaskEvent.Type.ASSIGNEE_CLEARED);
        // reenviar el mismo supervisor no toca nada
        boardService.update(mine, null, null, "sup-3", "Nuevo");
        assertThat(mongo.findAll(TaskEvent.class)).hasSize(1);
    }

    @Test
    void completedAtFollowsDone() {
        var taskService = new TaskService(tasks);
        var done = taskService.changeStatus(taskMine, TaskStatus.DONE);
        assertThat(done.getCompletedAt()).isNotNull();
        assertThat(tasks.findById(taskMine).orElseThrow().getCompletedAt()).isNotNull();
        var reopened = taskService.changeStatus(taskMine, TaskStatus.OPEN);
        assertThat(reopened.getCompletedAt()).isNull();
    }

    @Test
    void orgTasksQueryFiltersInMongo() {
        // TAREAS-ORG con Mongo real: el admin ve las tareas de los 2 boards; con el alcance del supervisor, solo el suyo.
        var q = new com.condos.board.service.OrgTaskQueryService(mongo);
        tasks.save(Task.newTask("B", "board-b", "Ajena", null, null, null, "x"));          // otra org: nunca
        var unassigned = tasks.save(Task.newTask("A", other, "Pintura", "fachada norte", null, null, "adm"));
        var archived = Task.newTask("A", mine, "Vieja", null, null, null, "adm");
        archived.setStatus(TaskStatus.ARCHIVED);
        tasks.save(archived);
        var future = Task.newTask("A", mine, "Jardín", null, "op-1", Instant.now().plus(5, ChronoUnit.DAYS), "adm");
        tasks.save(future);

        java.util.function.Function<com.condos.board.service.OrgTaskQueryService.Filter, List<String>> run =
                f -> q.list(f, 0, 50, "createdAt", Sort.Direction.ASC).getContent().stream().map(Task::getTitle).toList();
        var all = new com.condos.board.service.OrgTaskQueryService.Filter("A", null, null, null, null, false, false, null);
        assertThat(run.apply(all)).containsExactlyInAnyOrder("Fuga", "Poda", "Pintura", "Jardín");  // sin ARCHIVED ni org B

        var supScope = jwt.supervisorBoardScope(auth("sup-1", "A", "SUPERVISOR"), "A", MANAGERS);
        assertThat(supScope).containsExactly(mine);
        assertThat(jwt.supervisorBoardScope(auth("adm", "A", "ADMINISTRADOR"), "A", MANAGERS)).isNull();
        assertThat(run.apply(new com.condos.board.service.OrgTaskQueryService.Filter("A", null, supScope, null, null, false, false, null)))
                .containsExactlyInAnyOrder("Fuga", "Jardín");
        assertThat(run.apply(new com.condos.board.service.OrgTaskQueryService.Filter("A", null, Set.of(), null, null, false, false, null))).isEmpty();

        assertThat(run.apply(new com.condos.board.service.OrgTaskQueryService.Filter("A", other, null, null, null, false, false, null)))
                .containsExactlyInAnyOrder("Poda", "Pintura");
        assertThat(run.apply(new com.condos.board.service.OrgTaskQueryService.Filter("A", null, null, null, null, true, false, null)))
                .containsExactly("Pintura");
        assertThat(run.apply(new com.condos.board.service.OrgTaskQueryService.Filter("A", null, null, null, "op-1", false, false, null)))
                .containsExactlyInAnyOrder("Fuga", "Jardín");
        assertThat(run.apply(new com.condos.board.service.OrgTaskQueryService.Filter("A", null, null, null, null, false, true, null)))
                .containsExactlyInAnyOrder("Fuga", "Poda");                                 // vencidas (hace 2 días)
        assertThat(run.apply(new com.condos.board.service.OrgTaskQueryService.Filter("A", null, null, List.of(TaskStatus.ARCHIVED), null, false, false, null)))
                .containsExactly("Vieja");
        assertThat(run.apply(new com.condos.board.service.OrgTaskQueryService.Filter("A", null, null, null, null, false, false, "FACHADA")))
                .containsExactly("Pintura");
        assertThat(run.apply(new com.condos.board.service.OrgTaskQueryService.Filter("A", null, null, null, null, false, false, "a.*")))
                .isEmpty();                                                                 // regex escapada
        // Por fecha límite: sin fecha al final (ASC y DESC), paginado en la consulta.
        assertThat(q.list(all, 0, 50, "dueDate", Sort.Direction.ASC).getContent().stream().map(Task::getTitle).toList())
                .containsExactly("Fuga", "Poda", "Jardín", "Pintura");
        assertThat(q.list(all, 0, 50, "dueDate", Sort.Direction.DESC).getContent().stream().map(Task::getTitle).toList())
                .endsWith("Pintura").startsWith("Jardín");
        assertThat(q.list(all, 1, 3, "dueDate", Sort.Direction.ASC).getContent().stream().map(Task::getTitle).toList())
                .containsExactly("Pintura");
        var page = q.list(all, 0, 2, "createdAt", Sort.Direction.ASC);
        assertThat(page.getTotalElements()).isEqualTo(4);
        assertThat(page.getContent()).hasSize(2);
        assertThat(unassigned.getId()).isNotNull();
    }
}
