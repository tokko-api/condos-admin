package com.condos.board.it;

import com.condos.board.model.Board;
import com.condos.board.model.BoardStatus;
import com.condos.board.model.Task;
import com.condos.board.model.TaskStatus;
import com.condos.board.service.BoardReportsServiceImpl;
import com.condos.board.stats.TaskStatsService;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import org.junit.jupiter.api.*;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.MongoDBContainer;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * S9-05 (BE-9.5-2 y BE-9.5-1) con Mongo real. Reloj: 18 dic 2026 10:42 CDMX.
 * Vencidas excluyen CANCELED/ARCHIVED y lo que vence hoy; terminadas por completedAt en días de CDMX (una terminada el
 * 1 dic a las 23:30 CDMX cae el 1 dic, no el 2 como en UTC); byBoard trae todos los condominios activos del alcance.
 */
@Tag("it")
class BoardReportsIT {

    static MongoDBContainer mongoC;
    static MongoClient client;

    static final Instant NOW = Instant.parse("2026-12-18T16:42:00Z");
    static final LocalDate FROM = LocalDate.of(2026, 12, 1);
    static final LocalDate TO = LocalDate.of(2026, 12, 31);

    MongoTemplate mongo;
    BoardReportsServiceImpl reports;
    String torres, arboledas, inactive;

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

    static Instant due(int month, int day) {
        return LocalDate.of(2026, month, day).atStartOfDay(ZoneOffset.UTC).toInstant();
    }

    Board board(String name, BoardStatus status) {
        var b = new Board();
        b.orgId = "A";
        b.name = name;
        b.status = status;
        return mongo.save(b);
    }

    void task(String boardId, TaskStatus status, Instant dueDate, Instant createdAt, Instant completedAt, Instant updatedAt) {
        var t = Task.newTask("A", boardId, "t", null, null, dueDate, "adm");
        t.setStatus(status);
        t.setCreatedAt(createdAt);
        t.setCompletedAt(completedAt);
        t.setUpdatedAt(updatedAt);
        mongo.save(t);
    }

    @BeforeEach
    void seed() {
        mongo = new MongoTemplate(client, "condos_reports_it");
        mongo.getDb().drop();
        reports = new BoardReportsServiceImpl(mongo, Clock.fixed(NOW, ZoneOffset.UTC));
        torres = board("Torres del Sol", BoardStatus.ACTIVE).id;
        arboledas = board("Arboledas", BoardStatus.ACTIVE).id;
        inactive = board("Viejo", BoardStatus.ARCHIVED).id;
        var created = Instant.parse("2026-11-20T12:00:00Z");

        // Torres: 1 vencida (OPEN), 1 en curso que vence HOY (no vencida), 1 cancelada y 1 archivada con fecha pasada.
        task(torres, TaskStatus.OPEN, due(12, 10), created, null, created);
        task(torres, TaskStatus.IN_PROGRESS, due(12, 18), created, null, created);
        task(torres, TaskStatus.CANCELED, due(12, 1), created, null, created);
        task(torres, TaskStatus.ARCHIVED, due(11, 1), created, null, created);
        // Torres: terminada en noviembre (fuera del periodo).
        task(torres, TaskStatus.DONE, null, created, Instant.parse("2026-11-30T12:00:00Z"), Instant.parse("2026-12-05T12:00:00Z"));
        // Arboledas: terminada el 1 dic 23:30 CDMX (= 2 dic 05:30 UTC), creada 3 días y 17.5 h antes.
        task(arboledas, TaskStatus.DONE, null, Instant.parse("2026-11-28T12:00:00Z"), Instant.parse("2026-12-02T05:30:00Z"),
                Instant.parse("2026-12-02T05:30:00Z"));
        // Arboledas: terminada antes de BE-4 (sin completedAt): se toma updatedAt; cerró en 1 día.
        task(arboledas, TaskStatus.DONE, null, Instant.parse("2026-12-09T18:00:00Z"), null, Instant.parse("2026-12-10T18:00:00Z"));
        // Condominio inactivo: no aparece.
        task(inactive, TaskStatus.OPEN, due(12, 1), created, null, created);
    }

    @Test
    void canceledAndArchivedAreNeverOverdue() {
        var r = reports.buildReport("A", FROM, TO);
        assertThat(r.overdue()).isEqualTo(1);
        assertThat(r.overdueTasks()).isEqualTo(2); // legado: cuenta también la del condominio inactivo, pero no la cancelada
        var stats = new TaskStatsService(mongo, Clock.fixed(NOW, ZoneOffset.UTC));
        assertThat(stats.overdueCount("A").count()).isEqualTo(2);
        assertThat(stats.overdueCount("A", Set.of(torres)).count()).isEqualTo(1);
    }

    @Test
    void workFieldsUseCdmxDaysAndCompletedAt() {
        var r = reports.buildReport("A", FROM, TO);
        assertThat(r.open()).isEqualTo(2);
        assertThat(r.inProgress()).isEqualTo(1);
        assertThat(r.doneInPeriod()).isEqualTo(2);
        assertThat(r.avgCloseDays()).isEqualTo(2.4); // (3.73 + 1.0) / 2
        assertThat(r.perDayDone()).hasSize(31);
        assertThat(r.perDayDone().get(0)).isEqualTo(new com.condos.board.api.dto.BoardReportRes.DayDone("2026-12-01", 1));
        assertThat(r.perDayDone().get(1).done()).isZero();
        assertThat(r.perDayDone().get(9)).isEqualTo(new com.condos.board.api.dto.BoardReportRes.DayDone("2026-12-10", 1));

        assertThat(r.byBoard()).extracting(b -> b.boardName()).containsExactly("Arboledas", "Torres del Sol");
        var arb = r.byBoard().get(0);
        assertThat(new long[]{arb.open(), arb.inProgress(), arb.overdue(), arb.doneInPeriod()}).containsExactly(0, 0, 0, 2);
        var tor = r.byBoard().get(1);
        assertThat(new long[]{tor.open(), tor.inProgress(), tor.overdue(), tor.doneInPeriod()}).containsExactly(2, 1, 1, 0);

        // Noviembre: la terminada el 30 nov sí; la del 1 dic 23:30 CDMX no (en UTC caería el 2 dic y tampoco).
        var nov = reports.buildReport("A", LocalDate.of(2026, 11, 1), LocalDate.of(2026, 11, 30));
        assertThat(nov.doneInPeriod()).isEqualTo(1);
        assertThat(nov.byBoard().get(0).doneInPeriod()).isZero();

        // TaskStatsService.byDay también en CDMX y por completedAt.
        var days = new TaskStatsService(mongo).byDay("A", FROM, TO);
        assertThat(days).filteredOn(d -> d.date().equals("2026-12-01")).singleElement()
                .satisfies(d -> assertThat(d.done()).isEqualTo(1));
        assertThat(days).filteredOn(d -> d.date().equals("2026-12-02")).allSatisfy(d -> assertThat(d.done()).isZero());
    }

    @Test
    void supervisorScopeLimitsByBoard() {
        var r = reports.buildReport("A", FROM, TO, Set.of(arboledas));
        assertThat(r.byBoard()).extracting(b -> b.boardName()).containsExactly("Arboledas");
        assertThat(r.open()).isZero();
        assertThat(r.overdue()).isZero();
        assertThat(r.doneInPeriod()).isEqualTo(2);
        // alcance vacío (supervisor sin condominios): nada
        var none = reports.buildReport("A", FROM, TO, Set.of());
        assertThat(none.byBoard()).isEmpty();
        assertThat(none.avgCloseDays()).isNull();
        assertThat(none.perDayDone()).hasSize(31).allSatisfy(d -> assertThat(d.done()).isZero());
    }

    @Test
    void csvIsInSpanishWithoutIds() {
        String csv = reports.buildCsv("A", FROM, TO, null);
        assertThat(csv).startsWith("\uFEFFPeriodo,1 al 31 de diciembre de 2026\n");
        assertThat(csv.lines().toList()).containsExactly(
                "\uFEFFPeriodo,1 al 31 de diciembre de 2026",
                "Condominio,Abiertas,En curso,Vencidas,Terminadas en el periodo",
                "Arboledas,0,0,0,2",
                "Torres del Sol,2,1,1,0",
                "Total,2,1,1,2");
        assertThat(csv).doesNotContain(torres).doesNotContain(arboledas).doesNotContain("orgId");
    }

    /** S9-REV-01: un nombre de condominio que empieza con "=" sale como texto ('=…); los conteos siguen siendo números. */
    @Test
    void csvNeutralizesFormulaInBoardName() {
        String evil = board("=Torres", BoardStatus.ACTIVE).id;
        task(evil, TaskStatus.OPEN, due(12, 10), Instant.parse("2026-11-20T12:00:00Z"), null, Instant.parse("2026-11-20T12:00:00Z"));
        String csv = reports.buildCsv("A", FROM, TO, null);
        assertThat(csv.lines().toList()).contains("'=Torres,1,0,1,0", "Total,3,1,2,2");
        assertThat(csv.lines()).noneMatch(l -> l.startsWith("=") || l.startsWith("\"="));
    }
}
