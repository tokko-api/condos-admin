package com.condos.board.it;

import com.condos.board.evidence.CodedException;
import com.condos.board.evidence.EvidenceService;
import com.condos.board.model.*;
import com.condos.board.repository.*;
import com.condos.board.security.JwtAuth;
import com.condos.board.service.AttachService;
import com.condos.board.users.UserNamesClient;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import org.junit.jupiter.api.*;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.ReactiveMongoTemplate;
import org.springframework.data.mongodb.repository.support.MongoRepositoryFactory;
import org.springframework.data.mongodb.repository.support.ReactiveMongoRepositoryFactory;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.util.ReflectionTestUtils;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.MongoDBContainer;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * S8-01 (ARQ-53) con Mongo real: matriz de autorización para quitar/mover evidencias, estados de la tarea,
 * motivo inválido, que el listado ya no la muestre y que la bitácora sí registre el movimiento.
 */
@Tag("it")
class EvidenceRemovalIT {

    static MongoDBContainer mongoC;
    static MongoClient client;
    static com.mongodb.reactivestreams.client.MongoClient reactiveClient;

    MongoTemplate mongo;
    TaskRepository tasks;
    EvidenceService evidence;
    AttachService attach;
    String org, mine, other, task, closedTask;

    @BeforeAll
    static void start() {
        assumeTrue(DockerClientFactory.instance().isDockerAvailable(), "Docker no disponible");
        mongoC = new MongoDBContainer("mongo:7");
        mongoC.start();
        client = MongoClients.create(mongoC.getConnectionString());
        reactiveClient = com.mongodb.reactivestreams.client.MongoClients.create(mongoC.getConnectionString());
    }

    @AfterAll
    static void stop() {
        if (client != null) client.close();
        if (reactiveClient != null) reactiveClient.close();
        if (mongoC != null) mongoC.stop();
    }

    static Authentication auth(String sub, String org, String role) {
        var a = new UsernamePasswordAuthenticationToken(sub, null, List.of(new SimpleGrantedAuthority("ROLE_USER")));
        a.setDetails(Map.of("orgs", List.of(Map.of("orgId", org, "role", role)), "roles", List.of(role)));
        return a;
    }

    @BeforeEach
    void seed() {
        mongo = new MongoTemplate(client, "condos_evidence_it");
        mongo.getDb().drop();
        var f = new MongoRepositoryFactory(mongo);
        BoardRepository boards = f.getRepository(BoardRepository.class);
        tasks = f.getRepository(TaskRepository.class);
        var jwt = new JwtAuth(boards, tasks, f.getRepository(UnitRepository.class), f.getRepository(AmenityRepository.class),
                f.getRepository(ReservationRepository.class), f.getRepository(AnnouncementRepository.class));
        var names = mock(UserNamesClient.class);
        when(names.names(anyString(), any())).thenReturn(Map.of("luis", "Luis Pérez", "ana", "Ana Ruiz"));
        evidence = new EvidenceService(mongo, tasks, jwt, names, "https://api.test");
        var rf = new ReactiveMongoRepositoryFactory(new ReactiveMongoTemplate(reactiveClient, "condos_evidence_it"));
        attach = new AttachService(null, boards, rf.getRepository(AttachmentRepo.class), rf.getRepository(TaskCommentRepo.class));
        ReflectionTestUtils.setField(attach, "publicApiBase", "https://api.test");

        org = new org.bson.types.ObjectId().toHexString();
        mine = board("sup-mine");
        other = board("sup-other");
        task = tasks.save(Task.newTask(org, mine, "Fuga", null, "luis", null, "res-1")).getId();
        Task closed = Task.newTask(org, mine, "Bomba", null, "luis", null, "res-1");
        closed.setStatus(TaskStatus.DONE);
        closedTask = tasks.save(closed).getId();
    }

    String board(String supervisor) {
        Board b = new Board();
        b.orgId = org;
        b.name = "B " + supervisor;
        b.supervisorUserId = supervisor;
        return mongo.save(b).id;
    }

    String att(String taskId, String by, String type, AttachmentPhase phase) {
        return mongo.save(AttachmentDoc.builder().taskId(taskId).key("orgs/" + org + "/boards/" + mine + "/task-attachment/x.png")
                .contentType(type).size(10L).createdAt(Instant.now()).createdBy(by).phase(phase).build()).getId();
    }

    static int status(Throwable t) { return ((CodedException) t).status().value(); }
    static String code(Throwable t) { return ((CodedException) t).code(); }

    List<com.condos.board.api.dto.AttachmentDto> list(String taskId, Authentication who) {
        return attach.listAttachments(taskId, 0, 50, evidence.context(who, taskId)).collectList().block();
    }

    @Test
    void permissionsMatrixIsComputedForTheCaller() {
        String a = att(task, "luis", "image/png", AttachmentPhase.BEFORE);
        String pdf = att(task, "luis", "application/pdf", null);
        var luis = auth("luis", org, "OPERATIVO");
        var p = list(task, luis).stream().filter(d -> d.id().equals(a)).findFirst().orElseThrow().permissions();
        assertThat(p.remove()).isTrue();
        assertThat(p.reasonRequired()).isFalse();
        assertThat(p.changePhase()).isTrue();
        assertThat(list(task, luis).stream().filter(d -> d.id().equals(pdf)).findFirst().orElseThrow().permissions().changePhase()).isFalse();
        // otro operativo: nada; admin y supervisor del condominio: retirar con motivo; supervisor ajeno: nada
        assertThat(list(task, auth("pepe", org, "OPERATIVO")).get(0).permissions().remove()).isFalse();
        var admP = list(task, auth("ana", org, "ADMINISTRADOR")).get(0).permissions();
        assertThat(admP.remove() && admP.reasonRequired() && !admP.changePhase()).isTrue();
        assertThat(list(task, auth("sup-mine", org, "SUPERVISOR")).get(0).permissions().reasonRequired()).isTrue();
        assertThat(list(task, auth("sup-other", org, "SUPERVISOR")).get(0).permissions().remove()).isFalse();
        assertThat(list(task, auth("res-1", org, "CONDOMINO")).get(0).permissions().remove()).isFalse();
        // tarea terminada: el autor ya no tiene acciones
        String c = att(closedTask, "luis", "image/png", AttachmentPhase.AFTER);
        assertThat(list(closedTask, luis).get(0).permissions().remove()).isFalse();
        assertThat(list(closedTask, auth("ana", org, "ADMINISTRADOR")).get(0).permissions().remove()).isTrue();
        assertThat(c).isNotNull();
    }

    @Test
    void authorRemovesWithoutReasonAndListHidesItButEventsKeepIt() {
        String a = att(task, "luis", "image/png", AttachmentPhase.BEFORE);
        var luis = auth("luis", org, "OPERATIVO");
        evidence.remove(luis, mine, task, a, null);
        assertThat(list(task, luis)).isEmpty();
        var doc = mongo.findById(a, AttachmentDoc.class);
        assertThat(doc.getRemovedAt()).isNotNull();
        assertThat(doc.getRemovedBy()).isEqualTo("luis");
        assertThat(doc.getRemovalReason()).isNull();
        var ev = evidence.events(task);
        assertThat(ev).hasSize(1);
        assertThat(ev.get(0).type()).isEqualTo(TaskEvent.Type.EVIDENCE_REMOVED);
        assertThat(ev.get(0).byAuthor()).isTrue();
        assertThat(ev.get(0).actorName()).isEqualTo("Luis Pérez");
        assertThat(ev.get(0).phase()).isEqualTo(AttachmentPhase.BEFORE);
        // retirar otra vez → 404
        assertThatThrownBy(() -> evidence.remove(luis, mine, task, a, null)).satisfies(e -> assertThat(status(e)).isEqualTo(404));
    }

    @Test
    void managersNeedAValidReasonInAnyState() {
        String a = att(closedTask, "luis", "image/png", AttachmentPhase.BEFORE);
        var ana = auth("ana", org, "ADMINISTRADOR");
        assertThatThrownBy(() -> evidence.remove(ana, mine, closedTask, a, null))
                .satisfies(e -> assertThat(code(e)).isEqualTo("REASON_REQUIRED"));
        for (String bad : List.of("ab", "x".repeat(301), "<b>hola</b>", "ver https://x.com", "a\u200Bbc")) {
            assertThatThrownBy(() -> evidence.remove(ana, mine, closedTask, a, bad)).as(bad)
                    .satisfies(e -> assertThat(code(e)).isEqualTo("REASON_INVALID"));
        }
        evidence.remove(ana, mine, closedTask, a, "  Foto de otro condominio ");
        var ev = evidence.events(closedTask).get(0);
        assertThat(ev.reason()).isEqualTo("Foto de otro condominio");
        assertThat(ev.byAuthor()).isFalse();
        assertThat(ev.actorName()).isEqualTo("Ana Ruiz");
        // supervisor del condominio también; con su nombre de respaldo si user-api no lo conoce
        String b = att(closedTask, "luis", "image/png", AttachmentPhase.AFTER);
        evidence.remove(auth("sup-mine", org, "SUPERVISOR"), mine, closedTask, b, "Duplicada");
        assertThat(evidence.events(closedTask).get(1).actorName()).isEqualTo(EvidenceService.STAFF_FALLBACK_NAME);
    }

    @Test
    void forbiddenAndClosedCases() {
        String a = att(task, "luis", "image/png", AttachmentPhase.BEFORE);
        assertThatThrownBy(() -> evidence.remove(auth("pepe", org, "OPERATIVO"), mine, task, a, "motivo"))
                .satisfies(e -> assertThat(status(e)).isEqualTo(403));
        assertThatThrownBy(() -> evidence.remove(auth("sup-other", org, "SUPERVISOR"), mine, task, a, "motivo"))
                .satisfies(e -> assertThat(status(e)).isEqualTo(403));
        assertThatThrownBy(() -> evidence.remove(auth("res-1", org, "CONDOMINO"), mine, task, a, "motivo"))
                .satisfies(e -> assertThat(status(e)).isEqualTo(403));
        String c = att(closedTask, "luis", "image/png", AttachmentPhase.BEFORE);
        assertThatThrownBy(() -> evidence.remove(auth("luis", org, "OPERATIVO"), mine, closedTask, c, null))
                .satisfies(e -> assertThat(code(e)).isEqualTo("TASK_CLOSED"));
        // evidencia de otra tarea con esta en la ruta → 404
        assertThatThrownBy(() -> evidence.remove(auth("ana", org, "ADMINISTRADOR"), mine, task, c, "motivo"))
                .satisfies(e -> assertThat(status(e)).isEqualTo(404));
    }

    @Test
    void authorMovesImagesBetweenPhasesWithTrace() {
        String a = att(task, "luis", "image/png", null);
        var luis = auth("luis", org, "OPERATIVO");
        var dto = evidence.changePhase(luis, mine, task, a, AttachmentPhase.BEFORE);
        assertThat(dto.phase()).isEqualTo(AttachmentPhase.BEFORE);
        evidence.changePhase(luis, mine, task, a, AttachmentPhase.AFTER);
        evidence.changePhase(luis, mine, task, a, AttachmentPhase.AFTER); // misma fase: sin evento
        var ev = evidence.events(task);
        assertThat(ev).extracting(e -> e.fromPhase() + ">" + e.toPhase()).containsExactly("null>BEFORE", "BEFORE>AFTER");
        assertThatThrownBy(() -> evidence.changePhase(auth("ana", org, "ADMINISTRADOR"), mine, task, a, AttachmentPhase.BEFORE))
                .satisfies(e -> assertThat(status(e)).isEqualTo(403));
        String pdf = att(task, "luis", "application/pdf", null);
        assertThatThrownBy(() -> evidence.changePhase(luis, mine, task, pdf, AttachmentPhase.AFTER))
                .satisfies(e -> assertThat(code(e)).isEqualTo("NOT_IMAGE"));
        String c = att(closedTask, "luis", "image/png", AttachmentPhase.BEFORE);
        assertThatThrownBy(() -> evidence.changePhase(luis, mine, closedTask, c, AttachmentPhase.AFTER))
                .satisfies(e -> assertThat(code(e)).isEqualTo("TASK_CLOSED"));
    }
}
