package com.condos.board.it;

import com.condos.board.config.UnitResidentsMigration;
import com.condos.board.model.*;
import com.condos.board.repository.*;
import com.condos.board.security.JwtAuth;
import com.condos.board.service.ReservationService;
import com.condos.board.service.TaskService;
import com.condos.board.service.UnitServiceImpl;
import com.condos.board.users.UserNamesClient;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import org.bson.Document;
import org.junit.jupiter.api.*;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.repository.support.MongoRepositoryFactory;
import org.springframework.http.HttpStatus;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.web.server.ResponseStatusException;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.MongoDBContainer;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * S10-03 (ARQ-68) con Mongo real: hasta 4 personas con acceso por unidad, todas con los mismos permisos (unidad,
 * reservas, incidencias); una persona de otra unidad no; tope de 4 (409, también en paralelo); quitar acceso lo retira;
 * migración idempotente del campo viejo {@code residentUserId} a la lista.
 */
@Tag("it")
class UnitResidentsIT {

    static MongoDBContainer mongoC;
    static MongoClient client;

    MongoTemplate mongo;
    UnitRepository units;
    TaskRepository tasks;
    ReservationRepository reservations;
    JwtAuth jwt;
    UnitServiceImpl service;
    UserNamesClient users = mock(UserNamesClient.class);
    String board, otherBoard;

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

    static Authentication auth(String sub) {
        var a = new UsernamePasswordAuthenticationToken(sub, null, List.of(new SimpleGrantedAuthority("ROLE_USER")));
        a.setDetails(Map.of("orgs", List.of(Map.of("orgId", "A", "role", "CONDOMINO")), "roles", List.of("CONDOMINO")));
        return a;
    }

    @BeforeEach
    void seed() {
        mongo = new MongoTemplate(client, "condos_unit_residents_it");
        mongo.getDb().drop();
        var f = new MongoRepositoryFactory(mongo);
        var boards = f.getRepository(BoardRepository.class);
        units = f.getRepository(UnitRepository.class);
        tasks = f.getRepository(TaskRepository.class);
        reservations = f.getRepository(ReservationRepository.class);
        jwt = new JwtAuth(boards, tasks, units, f.getRepository(AmenityRepository.class), reservations,
                f.getRepository(AnnouncementRepository.class));
        when(users.isCondominoOf(eq("A"), anyString())).thenAnswer(inv -> ((String) inv.getArgument(1)).startsWith("c"));
        service = new UnitServiceImpl(units, mongo, users);
        var b = new Board(); b.orgId = "A"; b.name = "Torres del Sol";
        board = boards.save(b).id;
        var b2 = new Board(); b2.orgId = "A"; b2.name = "Los Arcos";
        otherBoard = boards.save(b2).id;
    }

    private static void assertStatus(Runnable r, HttpStatus st) {
        assertThatThrownBy(r::run).isInstanceOfSatisfying(ResponseStatusException.class,
                e -> assertThat(e.getStatusCode()).isEqualTo(st));
    }

    @Test
    void twoPeopleInTheSameUnitSeeTheSameAndAnotherUnitDoesNot() {
        String u1 = service.create("A", board, "A-101", null, "c-owner", null, false).getId();
        String u2 = service.create("A", board, "A-102", null, "c-other", null, false).getId();
        Unit after = service.addResident(u1, "c-tenant");
        assertThat(after.getResidentUserIds()).containsExactly("c-owner", "c-tenant");
        assertThat(after.getResidentUserId()).isEqualTo("c-owner"); // espejo deprecado

        // unidad (estado de cuenta, pagos y comprobantes de billing-api se resuelven con esta misma regla)
        assertThat(jwt.isResidentOfUnit(auth("c-owner"), u1)).isTrue();
        assertThat(jwt.isResidentOfUnit(auth("c-tenant"), u1)).isTrue();
        assertThat(jwt.isResidentOfUnit(auth("c-other"), u1)).isFalse();
        assertThat(jwt.isActiveResidentOfBoard(auth("c-tenant"), board)).isTrue();
        assertThat(service.listMine("c-tenant")).extracting(Unit::getId).containsExactly(u1);

        // reservas: la hizo el propietario; el inquilino la ve y puede cancelarla; el vecino no
        var res = reservations.save(Reservation.newReservation("A", board, "am1", u1, "c-owner",
                LocalDate.now().plusDays(1), "10:00", "11:00", 2, null));
        var other = reservations.save(Reservation.newReservation("A", board, "am1", u2, "c-other",
                LocalDate.now().plusDays(1), "12:00", "13:00", 2, null));
        var rs = new ReservationService(reservations, f().getRepository(AmenityRepository.class));
        assertThat(rs.listMine("c-tenant", List.of(u1))).extracting(Reservation::getId).containsExactly(res.getId());
        assertThat(jwt.isRequesterOfReservation(auth("c-tenant"), res.getId())).isTrue();
        assertThat(jwt.isRequesterOfReservation(auth("c-tenant"), other.getId())).isFalse();
        assertThat(jwt.isRequesterOfReservation(auth("c-other"), res.getId())).isFalse();

        // incidencias (S11-03, ARQ-70): por la unidad de la incidencia; lo de la otra unidad o de otro board, no
        var t1 = tasks.save(withUnit(Task.newTask("A", board, "Fuga", null, null, null, "c-owner"), u1));
        var t2 = tasks.save(withUnit(Task.newTask("A", board, "Ruido", null, null, null, "c-other"), u2));
        var t3 = tasks.save(Task.newTask("A", otherBoard, "Bache", null, null, null, "c-owner")); // sin unidad: solo staff
        var ts = new TaskService(tasks, mongo);
        assertThat(listMine(ts, "c-tenant", null)).containsExactly(t1.getId());
        assertThat(jwt.isReporterOfTask(auth("c-tenant"), t1.getId())).isTrue();
        assertThat(jwt.isReporterOfTask(auth("c-tenant"), t2.getId())).isFalse();
        assertThat(jwt.isReporterOfTask(auth("c-tenant"), t3.getId())).isFalse();
        assertThat(jwt.isReporterOfTask(auth("c-owner"), t3.getId())).isFalse(); // legado sin unidad -> solo el personal
    }

    private static Task withUnit(Task t, String unitId) {
        t.setUnitId(unitId);
        return t;
    }

    /** Igual que GET /tasks?reportedBy=me del controller (S11-03). */
    private List<String> listMine(TaskService ts, String sub, String boardId) {
        Authentication a = sub.startsWith("op-") ? staff(sub, "OPERATIVO") : auth(sub);
        String reporter = jwt.isStaffOfOrg(a, "A") ? sub : null;
        return ts.listReportedOrOfUnits("A", reporter, jwt.myUnitIds(a, "A", boardId), boardId, null, 0, 50, "createdAt",
                Sort.Direction.ASC).map(Task::getId).getContent();
    }

    private MongoRepositoryFactory f() {
        return new MongoRepositoryFactory(mongo);
    }

    /** S11-02 (ARQ-66, CO-REV-04): reservar y consultar disponibilidad solo con una unidad del condominio del área. */
    @Test
    void reservationUnitMustBelongToTheAmenityBoard() {
        String uA = service.create("A", board, "R-1", null, "c-two", null, false).getId();
        String uB = service.create("A", otherBoard, "R-2", null, "c-two", null, false).getId(); // misma persona, otro condominio
        String uOther = service.create("A", board, "R-3", null, "c-neighbor", null, false).getId();
        var amenity = new Amenity(); amenity.setOrgId("A"); amenity.setBoardId(board); amenity.setName("Alberca");
        String am = f().getRepository(AmenityRepository.class).save(amenity).getId();

        assertThat(jwt.isUnitOfAmenityBoard(am, uA)).isTrue();
        assertThat(jwt.isUnitOfAmenityBoard(am, uB)).isFalse();  // unidad suya, pero de otro condominio
        assertThat(jwt.isUnitOfAmenityBoard(am, "no-existe")).isFalse();
        assertThat(jwt.isUnitOfAmenityBoard(null, uA)).isFalse();

        assertThat(jwt.mayQueryAvailabilityForUnit(auth("c-two"), am, null)).isTrue();
        assertThat(jwt.mayQueryAvailabilityForUnit(auth("c-two"), am, uA)).isTrue();
        assertThat(jwt.mayQueryAvailabilityForUnit(auth("c-two"), am, uB)).isFalse();
        assertThat(jwt.mayQueryAvailabilityForUnit(auth("c-two"), am, uOther)).isFalse(); // no revela la del vecino
        assertThat(jwt.mayQueryAvailabilityForUnit(staff("adm", "ADMINISTRADOR"), am, uOther)).isTrue();
        assertThat(jwt.mayQueryAvailabilityForUnit(staff("adm", "ADMINISTRADOR"), am, uB)).isFalse();
    }

    @Test
    void limitOfFourDuplicatesAndOnlyCondominosOfTheOrg() {
        String u = service.create("A", board, "B-1", null, null, null, false).getId();
        for (String c : List.of("c1", "c2", "c3", "c4")) service.addResident(u, c);
        assertStatus(() -> service.addResident(u, "c5"), HttpStatus.CONFLICT);
        assertStatus(() -> service.addResident(u, "c2"), HttpStatus.CONFLICT);
        assertThat(units.findById(u).orElseThrow().getResidentUserIds()).containsExactly("c1", "c2", "c3", "c4");

        String v = service.create("A", board, "B-2", null, null, null, false).getId();
        assertStatus(() -> service.addResident(v, "op-1"), HttpStatus.BAD_REQUEST); // no es CONDOMINO de la org
        assertStatus(() -> service.create("A", board, "B-3", null, "op-1", null, false), HttpStatus.BAD_REQUEST);
        when(users.isCondominoOf("A", "c-down")).thenThrow(new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE));
        assertStatus(() -> service.addResident(v, "c-down"), HttpStatus.SERVICE_UNAVAILABLE); // fail-closed
        assertThat(units.findById(v).orElseThrow().getResidentUserIds()).isEmpty();
    }

    @Test
    void concurrentAddsNeverExceedFour() throws Exception {
        String u = service.create("A", board, "C-1", null, null, null, false).getId();
        ExecutorService pool = Executors.newFixedThreadPool(8);
        List<Future<Boolean>> results = new ArrayList<>();
        CountDownLatch go = new CountDownLatch(1);
        for (int i = 0; i < 8; i++) {
            String c = "c-par-" + i;
            results.add(pool.submit(() -> {
                go.await();
                try { service.addResident(u, c); return true; } catch (ResponseStatusException e) { return false; }
            }));
        }
        go.countDown();
        int ok = 0;
        for (var r : results) if (r.get(10, TimeUnit.SECONDS)) ok++;
        pool.shutdown();
        assertThat(ok).isEqualTo(4);
        assertThat(units.findById(u).orElseThrow().getResidentUserIds()).hasSize(4).doesNotHaveDuplicates();
    }

    @Test
    void removingAccessRevokesItAndKeepsTheMirror() {
        String u = service.create("A", board, "D-1", null, "c-a", null, false).getId();
        service.addResident(u, "c-b");
        Unit after = service.removeResident(u, "c-a");
        assertThat(after.getResidentUserIds()).containsExactly("c-b");
        assertThat(after.getResidentUserId()).isEqualTo("c-b");
        assertThat(jwt.isResidentOfUnit(auth("c-a"), u)).isFalse(); // → 403 en los endpoints de la unidad
        assertThat(service.listMine("c-a")).isEmpty();
        assertStatus(() -> service.removeResident(u, "c-a"), HttpStatus.NOT_FOUND);
        Unit empty = service.removeResident(u, "c-b");
        assertThat(empty.getResidentUserIds()).isEmpty();
        assertThat(empty.getResidentUserId()).isNull();
        // editar la unidad no toca la lista (solo $set de sus campos)
        service.addResident(u, "c-c");
        assertThat(service.update(u, "D-1 bis", "Ana", null, null, true).getResidentUserIds()).containsExactly("c-c");
    }

    static Authentication staff(String sub, String role) {
        var a = new UsernamePasswordAuthenticationToken(sub, null, List.of(new SimpleGrantedAuthority("ROLE_USER")));
        a.setDetails(Map.of("orgs", List.of(Map.of("orgId", "A", "role", role)), "roles", List.of(role)));
        return a;
    }

    /** S10-05 (S10-REV-01): quien hizo la reservación y luego pierde el acceso ya no la mueve, cancela ni lista. */
    @Test
    void losingAccessRevokesControlOfOwnReservations() {
        String u = service.create("A", board, "E-1", null, "c-owner", null, false).getId();
        service.addResident(u, "c-tenant");
        var rs = new ReservationService(reservations, f().getRepository(AmenityRepository.class));
        var mine = reservations.save(Reservation.newReservation("A", board, "am1", u, "c-tenant",
                LocalDate.now().plusDays(2), "10:00", "11:00", 2, null));
        var legacy = reservations.save(Reservation.newReservation("A", board, "am1", null, "c-tenant",
                LocalDate.now().plusDays(3), "10:00", "11:00", 2, null)); // dato previo sin unidad
        assertThat(jwt.isRequesterOfReservation(auth("c-tenant"), mine.getId())).isTrue();
        assertThat(rs.listMine("c-tenant", List.of(u))).extracting(Reservation::getId)
                .containsExactlyInAnyOrder(mine.getId(), legacy.getId());

        service.removeResident(u, "c-tenant");
        // PATCH /reservations/{id} y /cancel usan esta regla → 403
        assertThat(jwt.isRequesterOfReservation(auth("c-tenant"), mine.getId())).isFalse();
        assertThat(rs.listMine("c-tenant", List.of())).extracting(Reservation::getId).containsExactly(legacy.getId());
        // quien sigue en la unidad sí la controla y la ve
        assertThat(jwt.isRequesterOfReservation(auth("c-owner"), mine.getId())).isTrue();
        assertThat(rs.listMine("c-owner", List.of(u))).extracting(Reservation::getId).containsExactly(mine.getId());
        // la reservación sin unidad la sigue controlando quien la hizo
        assertThat(jwt.isRequesterOfReservation(auth("c-tenant"), legacy.getId())).isTrue();
        assertThat(jwt.isRequesterOfReservation(auth("c-owner"), legacy.getId())).isFalse();
    }

    /** S10-05 (S10-REV-02): sin unidad en el board, el condómino ya no ve ni edita lo que reportó; el staff sí. */
    /** S11-03 (ARQ-70): quien sale de la unidad pierde sus incidencias; las demás personas de la unidad las siguen viendo. */
    @Test
    void losingAccessRevokesOwnIncidents() {
        String u = service.create("A", board, "F-1", null, "c-owner", null, false).getId();
        service.addResident(u, "c-tenant");
        var ts = new TaskService(tasks, mongo);
        var t = tasks.save(withUnit(Task.newTask("A", board, "Fuga", null, null, null, "c-tenant"), u));
        var byOwner = tasks.save(withUnit(Task.newTask("A", board, "Portón", null, null, null, "c-owner"), u));
        var byOp = tasks.save(Task.newTask("A", board, "Lámpara", null, null, null, "op-1"));
        assertThat(jwt.isReporterOfTask(auth("c-tenant"), t.getId())).isTrue();
        assertThat(jwt.isReporterOfTask(auth("c-tenant"), byOwner.getId())).isTrue();
        assertThat(listMine(ts, "c-tenant", null)).containsExactlyInAnyOrder(t.getId(), byOwner.getId());
        assertThat(listMine(ts, "c-tenant", board)).containsExactlyInAnyOrder(t.getId(), byOwner.getId());
        assertThat(listMine(ts, "c-tenant", otherBoard)).isEmpty(); // S11-02: filtro boardId en el servidor

        service.removeResident(u, "c-tenant");
        // GET comentarios, PUT /tasks/{id} y archivos usan esta regla → 403, ni lo propio ni lo de la unidad
        assertThat(jwt.isReporterOfTask(auth("c-tenant"), t.getId())).isFalse();
        assertThat(jwt.isReporterOfTask(auth("c-tenant"), byOwner.getId())).isFalse();
        assertThat(listMine(ts, "c-tenant", null)).isEmpty();
        // quien sigue en la unidad conserva TODO lo de la unidad, también lo que reportó quien salió (antes se perdía)
        assertThat(jwt.isReporterOfTask(auth("c-owner"), t.getId())).isTrue();
        assertThat(listMine(ts, "c-owner", null)).containsExactlyInAnyOrder(t.getId(), byOwner.getId());
        // el personal que reportó no depende de tener unidad
        assertThat(jwt.isReporterOfTask(staff("op-1", "OPERATIVO"), byOp.getId())).isTrue();
        assertThat(listMine(ts, "op-1", null)).containsExactly(byOp.getId());
    }

    /** S11-03 (ARQ-70): la migración resuelve la unidad por quien reportó cuando hay una sola; idempotente. */
    @Test
    void taskUnitMigrationResolvesByReporterWhenUnique() {
        String u = service.create("A", board, "M-1", null, "c-one", null, false).getId();
        String v1 = service.create("A", board, "M-2", null, "c-two", null, false).getId();
        service.create("A", board, "M-3", null, "c-two", null, false); // c-two tiene 2 unidades aquí -> ambigua
        var one = tasks.save(Task.newTask("A", board, "Una unidad", null, null, null, "c-one"));
        var two = tasks.save(Task.newTask("A", board, "Dos unidades", null, null, null, "c-two"));
        var gone = tasks.save(Task.newTask("A", board, "Ya salió", null, null, null, "c-gone"));
        var other = tasks.save(Task.newTask("A", otherBoard, "Otro board", null, null, null, "c-one"));
        var set = tasks.save(withUnit(Task.newTask("A", board, "Ya tiene", null, null, null, "c-two"), v1));
        var m = new com.condos.board.config.TaskUnitMigration(mongo);
        assertThat(m.migrate()).isEqualTo(1);
        assertThat(m.migrate()).isZero();
        assertThat(tasks.findById(one.getId()).orElseThrow().getUnitId()).isEqualTo(u);
        assertThat(tasks.findById(two.getId()).orElseThrow().getUnitId()).isNull();
        assertThat(tasks.findById(gone.getId()).orElseThrow().getUnitId()).isNull();
        assertThat(tasks.findById(other.getId()).orElseThrow().getUnitId()).isNull();
        assertThat(tasks.findById(set.getId()).orElseThrow().getUnitId()).isEqualTo(v1);
    }

    @Test
    void migrationCopiesTheOldFieldOnceAndReadsWorkBeforeIt() {
        var coll = mongo.getCollection(mongo.getCollectionName(Unit.class));
        coll.insertOne(new Document("orgId", "A").append("boardId", board).append("identifier", "Vieja")
                .append("residentUserId", "c-old").append("status", "ACTIVE"));
        coll.insertOne(new Document("orgId", "A").append("boardId", board).append("identifier", "Sin residente")
                .append("status", "ACTIVE"));
        String oldId = units.findByResidentUserId("c-old").get(0).getId(); // compatibilidad de lectura antes de migrar
        assertThat(jwt.isResidentOfUnit(auth("c-old"), oldId)).isTrue();

        var migration = new UnitResidentsMigration(mongo);
        assertThat(migration.migrate()).isEqualTo(1);
        assertThat(migration.migrate()).isZero(); // idempotente
        assertThat(units.findById(oldId).orElseThrow().getResidentUserIds()).containsExactly("c-old");
        assertThat(coll.countDocuments(new Document("identifier", "Sin residente").append("residentUserIds", new Document("$exists", true)))).isZero();

        // tras migrar, el flujo nuevo funciona sobre ese documento
        service.addResident(oldId, "c-new");
        assertThat(units.findById(oldId).orElseThrow().getResidentUserIds()).containsExactly("c-old", "c-new");
        assertThat(migration.migrate()).isZero();
        assertThat(Collections.frequency(units.findById(oldId).orElseThrow().getResidentUserIds(), "c-old")).isEqualTo(1);
    }
}
