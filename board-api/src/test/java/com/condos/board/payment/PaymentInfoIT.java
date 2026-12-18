package com.condos.board.payment;

import com.condos.board.api.dto.BoardResponse;
import com.condos.board.api.dto.CreateBoardRequest;
import com.condos.board.api.dto.UpdateBoardRequest;
import com.condos.board.model.Board;
import com.condos.board.model.Unit;
import com.condos.board.repository.*;
import com.condos.board.security.JwtAuth;
import com.condos.board.service.BoardServiceImpl;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import org.bson.Document;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.repository.support.MongoRepositoryFactory;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.web.server.ResponseStatusException;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.MongoDBContainer;

import java.lang.reflect.Method;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * S3-04 con Mongo real: vista staff/residente, referencias por unidad, configured:false, auditoría append-only
 * con últimos 4 (nunca la CLABE completa en logs), $set atómico y mass assignment por PUT /boards/{id}.
 */
@Tag("it")
@ExtendWith(OutputCaptureExtension.class)
class PaymentInfoIT {

    static MongoDBContainer mongoC;
    static MongoClient client;
    MongoTemplate mongo;
    BoardRepository boards;
    UnitRepository units;
    PaymentInfoService service;
    BoardServiceImpl boardService;

    static final String CLABE_1 = "032180000118359719";
    static final String CLABE_2 = "002180000000000012";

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

    String a1, a2;

    @BeforeEach
    void setUp() {
        mongo = new MongoTemplate(client, "condos_it");
        mongo.getDb().drop();
        var f = new MongoRepositoryFactory(mongo);
        boards = f.getRepository(BoardRepository.class);
        units = f.getRepository(UnitRepository.class);
        var jwt = new JwtAuth(boards, f.getRepository(TaskRepository.class), units, f.getRepository(AmenityRepository.class),
                f.getRepository(ReservationRepository.class), f.getRepository(AnnouncementRepository.class));
        service = new PaymentInfoService(boards, units, jwt, new PaymentInfoAuditStore(mongo), mongo,
                Clock.fixed(Instant.parse("2026-12-15T16:42:00Z"), ZoneOffset.UTC));
        boardService = new BoardServiceImpl(boards, mongo);
        var b1 = new Board(); b1.orgId = "A"; b1.name = "Los Arcos"; a1 = boards.save(b1).id;
        var b2 = new Board(); b2.orgId = "A"; b2.name = "Otro"; a2 = boards.save(b2).id;
        units.save(Unit.newUnit("A", a1, "Torre A-302", null, "res", null));
        units.save(Unit.newUnit("A", a1, "Torre B-101", null, "res", null));
        units.save(Unit.newUnit("A", a2, "Casa 1", null, "res", null));
        units.save(Unit.newUnit("A", a1, "Torre C-9", null, "otro", null));
    }

    PaymentInfoRequest req(String clabe, String holder) {
        return new PaymentInfoRequest("IXE", holder, clabe, "Usa tu referencia.");
    }

    /** QA-S3-04c */
    @Test
    void notConfiguredIsNot404() {
        var r = service.get(auth("res", "A", "CONDOMINO"), a1);
        assertThat(r.configured()).isFalse();
        assertThat(r.clabe()).isNull();
    }

    /** QA-S3-04d/h + QA-S3-04g: el residente ve SUS referencias (2) y nada del autor; el staff no recibe references. */
    @Test
    void residentSeesOwnReferencesOnly() {
        service.put(auth("adm", "A", "ADMINISTRADOR"), a1, req(CLABE_1, "Condominio Los Arcos A.C."), "rq-1", "203.0.113.7");
        var r = service.get(auth("res", "A", "CONDOMINO"), a1);
        assertThat(r.configured()).isTrue();
        assertThat(r.clabe()).isEqualTo(CLABE_1);
        assertThat(r.references()).extracting(PaymentInfoResponse.UnitReference::reference)
                .containsExactly("TORRE A-302", "TORRE B-101");
        assertThat(r.lastChange()).isNull();
        var staff = service.get(auth("sup", "A", "SUPERVISOR"), a1);
        assertThat(staff.references()).isNull();
        assertThat(staff.updatedAt()).isEqualTo(Instant.parse("2026-12-15T16:42:00Z"));
        // residente sin unidad en el board (llegó a la lógica por error) → 403
        assertThatThrownBy(() -> service.get(auth("otro", "A", "CONDOMINO"), a2)).isInstanceOf(ResponseStatusException.class);
    }

    /** QA-S3-04j [mut]: auditoría con últimos 4, sub del JWT, sin CLABE completa en logs; lastChange para el staff. */
    @Test
    void auditKeepsOnlyLast4(CapturedOutput out) {
        service.put(auth("adm", "A", "ADMINISTRADOR"), a1, req(CLABE_1, "Titular Uno"), "rq-1", "203.0.113.7");
        service.put(auth("adm", "A", "ADMINISTRADOR"), a1, req(CLABE_2, "Titular Uno"), "rq-2", "203.0.113.7");
        List<Document> audit = mongo.findAll(Document.class, "payment_info_audit");
        assertThat(audit).hasSize(2);
        Document last = audit.get(1);
        assertThat(last.getString("oldLast4")).isEqualTo("9719");
        assertThat(last.getString("newLast4")).isEqualTo("0012");
        assertThat(last.getString("by")).isEqualTo("adm");
        assertThat(last.getString("requestId")).isEqualTo("rq-2");
        assertThat(last.getBoolean("clabeChanged")).isTrue();
        assertThat(last.getBoolean("holderChanged")).isFalse();
        assertThat(audit.toString()).doesNotContain(CLABE_1).doesNotContain(CLABE_2);
        assertThat(out.getAll()).contains("****9719 -> ****0012").doesNotContain(CLABE_1).doesNotContain(CLABE_2);
        Document board = mongo.getCollection("boards").find(new Document("name", "Los Arcos")).first();
        assertThat(board.get("paymentInfo", Document.class).getString("updatedBy")).isEqualTo("adm");
        var staff = service.get(auth("adm", "A", "ADMINISTRADOR"), a1);
        assertThat(staff.lastChange()).isNotNull();
        assertThat(staff.lastChange().last4()).isEqualTo("0012");
    }

    /** Criterio de Seguridad 2: PUT /boards/{id} (BoardService.update) no toca paymentInfo; BoardResponse no lo expone. */
    @Test
    void boardUpdateDoesNotTouchPaymentInfo() {
        service.put(auth("adm", "A", "ADMINISTRADOR"), a1, req(CLABE_1, "Titular"), "rq", null);
        boardService.update(a1, "Nuevo nombre", "desc", null, null);
        Board b = boards.findById(a1).orElseThrow();
        assertThat(b.name).isEqualTo("Nuevo nombre");
        assertThat(b.paymentInfo).isNotNull();
        assertThat(b.paymentInfo.clabe).isEqualTo(CLABE_1);
        for (Class<?> c : List.of(BoardResponse.class, CreateBoardRequest.class, UpdateBoardRequest.class)) {
            assertThat(Arrays.stream(c.getRecordComponents()).map(rc -> rc.getName()))
                    .as(c.getSimpleName()).doesNotContain("paymentInfo", "clabe");
        }
    }

    /** Criterio de Seguridad 4: el almacén de auditoría no tiene métodos para borrar ni actualizar. */
    @Test
    void auditStoreIsAppendOnly() {
        for (Method m : PaymentInfoAuditStore.class.getDeclaredMethods()) {
            assertThat(m.getName().toLowerCase()).doesNotContain("delete", "remove", "update", "save");
        }
    }

    @Test
    void invalidClabeIsRejectedAndNothingChanges() {
        assertThatThrownBy(() -> service.put(auth("adm", "A", "ADMINISTRADOR"), a1, req("032180000118359718", "Titular"), "rq", null))
                .isInstanceOf(PaymentInfoValidationException.class).hasMessage("La CLABE no es válida");
        assertThat(boards.findById(a1).orElseThrow().paymentInfo).isNull();
        assertThat(mongo.getCollection("payment_info_audit").countDocuments()).isZero();
    }

    /** S3-SEC-01: ediciones de board concurrentes con un cambio de CLABE no la revierten. */
    @Test
    void concurrentBoardEditsDoNotRevertClabe() throws Exception {
        service.put(auth("adm", "A", "ADMINISTRADOR"), a1, req(CLABE_1, "Titular"), "rq-1", null);
        var pool = java.util.concurrent.Executors.newFixedThreadPool(4);
        var start = new java.util.concurrent.CountDownLatch(1);
        var futures = new java.util.ArrayList<java.util.concurrent.Future<?>>();
        for (int t = 0; t < 3; t++) {
            int n = t;
            futures.add(pool.submit(() -> {
                start.await();
                for (int i = 0; i < 30; i++) {
                    boardService.update(a1, "Nombre " + n + "-" + i, null, null, null);
                    if (i % 10 == 0) { boardService.archive(a1); boardService.activate(a1); }
                }
                return null;
            }));
        }
        futures.add(pool.submit(() -> { start.await(); Thread.sleep(5);
            service.put(auth("adm", "A", "ADMINISTRADOR"), a1, req(CLABE_2, "Titular"), "rq-2", null); return null; }));
        start.countDown();
        for (var f : futures) f.get(30, java.util.concurrent.TimeUnit.SECONDS);
        pool.shutdown();
        assertThat(boards.findById(a1).orElseThrow().paymentInfo.clabe).isEqualTo(CLABE_2);
        // y un stale save() ya no existe: update no lee el documento
        Board stale = boards.findById(a1).orElseThrow();
        service.put(auth("adm", "A", "ADMINISTRADOR"), a1, req(CLABE_1, "Titular"), "rq-3", null);
        boardService.update(stale.id, "Otro", null, null, null);
        assertThat(boards.findById(a1).orElseThrow().paymentInfo.clabe).isEqualTo(CLABE_1);
        assertThatThrownBy(() -> boardService.update("64f0aa11bb22cc33dd44ee55", "x", null, null, null))
                .isInstanceOf(ResponseStatusException.class);
        // [mut] determinista: la edición nunca reescribe el documento completo (save) — volver a repo.save falla aquí
        BoardRepository spyRepo = org.mockito.Mockito.mock(BoardRepository.class);
        var svc = new BoardServiceImpl(spyRepo, mongo);
        svc.update(a1, "X", "d", "", null);
        svc.archive(a1);
        svc.activate(a1);
        org.mockito.Mockito.verify(spyRepo, org.mockito.Mockito.never()).save(org.mockito.ArgumentMatchers.any());
        assertThat(boards.findById(a1).orElseThrow().paymentInfo.clabe).isEqualTo(CLABE_1);
    }

    /** S3-SEC-02: cambios recientes por org para el panel (solo boards de esa org). */
    @Test
    void recentChangesForAdminPanel() {
        service.put(auth("adm", "A", "ADMINISTRADOR"), a1, req(CLABE_1, "Titular"), "rq-1", null);
        service.put(auth("adm", "A", "ADMINISTRADOR"), a1, req(CLABE_2, "Titular"), "rq-2", null);
        var list = service.recentChanges("A");
        assertThat(list).singleElement().satisfies(c -> {
            assertThat(c.boardName()).isEqualTo("Los Arcos");
            assertThat(c.last4()).isEqualTo("0012");
        });
        assertThat(service.recentChanges("B")).isEmpty();
        // la vista del condómino trae updatedAt (aviso "Datos actualizados el …")
        assertThat(service.get(auth("res", "A", "CONDOMINO"), a1).updatedAt()).isNotNull();
    }
}
