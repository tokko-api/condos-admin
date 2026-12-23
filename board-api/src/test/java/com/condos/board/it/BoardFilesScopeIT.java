package com.condos.board.it;

import com.condos.board.files.FileAccessDeniedException;
import com.condos.board.files.FileOwnerResolver;
import com.condos.board.files.FileStorageService;
import com.condos.board.model.*;
import com.condos.board.repository.*;
import com.condos.board.security.JwtAuth;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import io.minio.BucketExistsArgs;
import io.minio.MakeBucketArgs;
import io.minio.MinioClient;
import io.minio.PutObjectArgs;
import org.bson.Document;
import org.junit.jupiter.api.*;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.data.mongodb.repository.support.MongoRepositoryFactory;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.MinIOContainer;
import org.testcontainers.containers.MongoDBContainer;
import org.testcontainers.utility.DockerImageName;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * S8-02 (ARQ-50) con Mongo y MinIO reales: dos condominios de la MISMA org. El SUPERVISOR del board ajeno recibe
 * 403 aunque conozca la key (nueva con board en el prefijo, o legada resuelta por el documento dueño); el
 * ADMINISTRADOR y el OPERATIVO de la org conservan su alcance; el residente solo lee lo de su condominio.
 */
@Tag("it")
class BoardFilesScopeIT {

    static final String BUCKET = "condos-attachments";
    static MongoDBContainer mongoC;
    static MongoClient mongoClient;
    static MinIOContainer minio;
    static MinioClient s3;

    MongoTemplate mongo;
    FileStorageService files;
    String org, mine, other, taskOther;
    TaskRepository tasks;

    @BeforeAll
    static void start() throws Exception {
        assumeTrue(DockerClientFactory.instance().isDockerAvailable(), "Docker no disponible");
        mongoC = new MongoDBContainer("mongo:7");
        mongoC.start();
        mongoClient = MongoClients.create(mongoC.getConnectionString());
        String image = System.getProperty("it.minio.image", "cgr.dev/chainguard/minio:latest");
        try {
            minio = new MinIOContainer(DockerImageName.parse(image).asCompatibleSubstituteFor("minio/minio"));
            minio.start();
        } catch (RuntimeException ex) {
            assumeTrue(false, "No se pudo iniciar " + image + ": " + ex.getMessage());
        }
        s3 = MinioClient.builder().endpoint(minio.getS3URL()).region("us-east-1")
                .credentials(minio.getUserName(), minio.getPassword()).build();
        if (!s3.bucketExists(BucketExistsArgs.builder().bucket(BUCKET).build())) {
            s3.makeBucket(MakeBucketArgs.builder().bucket(BUCKET).build());
        }
    }

    @AfterAll
    static void stop() {
        if (mongoClient != null) mongoClient.close();
        if (mongoC != null) mongoC.stop();
        if (minio != null) minio.stop();
    }

    static Authentication auth(String sub, String org, String role) {
        var a = new UsernamePasswordAuthenticationToken(sub, null, List.of(new SimpleGrantedAuthority("ROLE_USER")));
        a.setDetails(Map.of("orgs", List.of(Map.of("orgId", org, "role", role))));
        return a;
    }

    @BeforeEach
    void seed() {
        mongo = new MongoTemplate(mongoClient, "condos_files_it");
        mongo.getDb().drop();
        var f = new MongoRepositoryFactory(mongo);
        BoardRepository boards = f.getRepository(BoardRepository.class);
        tasks = f.getRepository(TaskRepository.class);
        UnitRepository units = f.getRepository(UnitRepository.class);
        var jwt = new JwtAuth(boards, tasks, units, f.getRepository(AmenityRepository.class),
                f.getRepository(ReservationRepository.class), f.getRepository(AnnouncementRepository.class));
        files = new FileStorageService(s3, jwt, units, boards, new FileOwnerResolver(mongo), BUCKET);

        org = new org.bson.types.ObjectId().toHexString();
        mine = board("Torres del Sol", "sup-mine");
        other = board("Jardines", "sup-other");
        Unit u = Unit.newUnit(org, mine, "A-1", "Owner", "res-mine", java.math.BigDecimal.ONE);
        units.save(u);
        // S10-05 (S10-REV-02): quien reportó solo conserva el acceso mientras tenga unidad en ese condominio
        String unitOther = units.save(Unit.newUnit(org, other, "J-1", "Owner", "res-other", java.math.BigDecimal.ONE)).getId();
        Task t = Task.newTask(org, other, "Reparar bomba", null, "op-1", null, "res-other");
        t.setUnitId(unitOther); // S11-03 (ARQ-70): la incidencia del condómino lleva su unidad
        taskOther = tasks.save(t).getId();
        // S9-01: el operativo "op" tiene una tarea asignada en "mine"; ninguna en "other"
        tasks.save(Task.newTask(org, mine, "Pintar barda", null, "op", null, "adm"));
    }

    String board(String name, String supervisor) {
        Board b = new Board();
        b.orgId = org;
        b.name = name;
        b.supervisorUserId = supervisor;
        b.status = BoardStatus.ACTIVE;
        return mongo.save(b).id;
    }

    String upload(Authentication who, String purpose, String boardId) {
        byte[] pdf = "%PDF-1.7\n%%EOF".getBytes(StandardCharsets.US_ASCII);
        return files.upload(who, org, purpose, null, boardId, new MockMultipartFile("file", "a.pdf", "application/pdf", pdf)).key();
    }

    /** Objeto legado (sin board en la key) escrito directo en el bucket con los metadatos del servidor. */
    String legacy(String purpose) throws Exception {
        String key = "orgs/" + org + "/" + purpose + "/" + java.util.UUID.randomUUID() + ".pdf";
        byte[] pdf = "%PDF-1.7\n".getBytes(StandardCharsets.US_ASCII);
        s3.putObject(PutObjectArgs.builder().bucket(BUCKET).object(key).contentType("application/pdf")
                .userMetadata(Map.of("org", org, "detected-type", "application/pdf"))
                .stream(new ByteArrayInputStream(pdf), pdf.length, -1).build());
        return key;
    }

    int read(Authentication who, String key) {
        var res = new MockHttpServletResponse();
        files.download(who, key, res);
        return res.getStatus();
    }

    @Test
    void newKeysCarryTheBoardAndSupervisorOfOtherBoardGets403() {
        var supOther = auth("sup-other", org, "SUPERVISOR");
        for (String purpose : List.of("expense-receipt", "announcement", "charge-act", "task-attachment")) {
            String key = upload(auth("sup-mine", org, "SUPERVISOR"), purpose, mine);
            assertThat(key).startsWith("orgs/" + org + "/boards/" + mine + "/" + purpose + "/");
            assertThat(read(auth("sup-mine", org, "SUPERVISOR"), key)).isEqualTo(200);
            assertThat(read(auth("adm", org, "ADMINISTRADOR"), key)).isEqualTo(200);
            assertThat(read(auth("op", org, "OPERATIVO"), key)).isEqualTo(200);
            assertThatThrownBy(() -> read(supOther, key)).as(purpose).isInstanceOf(FileAccessDeniedException.class);
        }
    }

    @Test
    void legacyKeysResolveTheBoardThroughTheOwnerDocument() throws Exception {
        var supMine = auth("sup-mine", org, "SUPERVISOR");
        var supOther = auth("sup-other", org, "SUPERVISOR");

        // egreso legado (su documento es de billing-api; board-api no lee esa colección, S5-04): solo ADMINISTRADOR
        String expense = legacy("expense-receipt");
        mongo.insert(new Document(Map.of("orgId", org, "boardId", mine, "receiptFileId", expense)), "expenses");
        assertThat(read(auth("adm", org, "ADMINISTRADOR"), expense)).isEqualTo(200);
        assertThatThrownBy(() -> read(supMine, expense)).isInstanceOf(FileAccessDeniedException.class);
        assertThatThrownBy(() -> read(supOther, expense)).isInstanceOf(FileAccessDeniedException.class);

        String ann = legacy("announcement");             // comunicado de "mine": su residente sí
        mongo.save(Announcement.newAnnouncement(org, mine, "Aviso", "x", ann, "a.pdf", "application/pdf", "adm"));
        assertThat(read(auth("res-mine", org, "CONDOMINO"), ann)).isEqualTo(200);
        assertThatThrownBy(() -> read(supOther, ann)).isInstanceOf(FileAccessDeniedException.class);

        String evidence = legacy("task-attachment");     // evidencia de una tarea de "other"
        mongo.save(AttachmentDoc.builder().taskId(taskOther).key(evidence).contentType("application/pdf")
                .createdAt(Instant.now()).createdBy("op-1").build());
        assertThat(read(supOther, evidence)).isEqualTo(200);
        assertThat(read(auth("res-other", org, "CONDOMINO"), evidence)).isEqualTo(200); // reportó la tarea
        assertThatThrownBy(() -> read(supMine, evidence)).isInstanceOf(FileAccessDeniedException.class);
        assertThatThrownBy(() -> read(auth("res-mine", org, "CONDOMINO"), evidence)).isInstanceOf(FileAccessDeniedException.class);

        String orphan = legacy("expense-receipt");       // sin documento dueño: solo ADMINISTRADOR
        assertThat(read(auth("adm", org, "ADMINISTRADOR"), orphan)).isEqualTo(200);
        assertThatThrownBy(() -> read(supMine, orphan)).isInstanceOf(FileAccessDeniedException.class);
    }

    // ===================== S9-01 (ARQ-56 / ARQ-55) =====================

    @Test
    void operativoReadsOnlyBoardsWhereHeHasAssignedTasks() {
        var adm = auth("adm", org, "ADMINISTRADOR");
        var op = auth("op", org, "OPERATIVO");
        // "op-arch" solo tiene una tarea ARCHIVADA en "other": no cuenta
        Task archived = Task.newTask(org, other, "Vieja", null, "op-arch", null, "adm");
        archived.setStatus(TaskStatus.ARCHIVED);
        tasks.save(archived);
        // "op-done" tiene una tarea TERMINADA en "other": sí cuenta (cualquier estado salvo ARCHIVED)
        Task done = Task.newTask(org, other, "Hecha", null, "op-done", null, "adm");
        done.setStatus(TaskStatus.DONE);
        tasks.save(done);

        for (String purpose : List.of("expense-receipt", "announcement", "charge-act", "task-attachment")) {
            String inMine = upload(adm, purpose, mine);
            String inOther = upload(adm, purpose, other);
            assertThat(read(op, inMine)).as("A: %s", purpose).isEqualTo(200);
            assertThatThrownBy(() -> read(op, inOther)).as("B: %s", purpose).isInstanceOf(FileAccessDeniedException.class);
            assertThatThrownBy(() -> read(auth("op-arch", org, "OPERATIVO"), inOther)).as("archivada: %s", purpose)
                    .isInstanceOf(FileAccessDeniedException.class);
            assertThat(read(auth("op-done", org, "OPERATIVO"), inOther)).as("terminada: %s", purpose).isEqualTo(200);
        }
        // S9-06 (decisión de Jorge): en un board sin tareas asignadas el OPERATIVO tampoco SUBE
        for (String purpose : List.of("expense-receipt", "announcement", "task-attachment")) {
            assertThatThrownBy(() -> upload(op, purpose, other)).as("subir en B: %s", purpose)
                    .isInstanceOf(FileAccessDeniedException.class);
            assertThat(upload(op, purpose, mine)).as("subir en A: %s", purpose).isNotBlank();
        }
        assertThatThrownBy(() -> upload(auth("op-arch", org, "OPERATIVO"), "task-attachment", other))
                .isInstanceOf(FileAccessDeniedException.class);
        // lo que subió en su board con tareas lo sigue leyendo
        String own = upload(op, "expense-receipt", mine);
        assertThat(read(op, own)).isEqualTo(200);
        // la evidencia de una tarea de "other" asignada a otro: 403 para "op"; el asignado sí
        String evidence = upload(auth("op-1", org, "OPERATIVO"), "task-attachment", other);
        mongo.save(AttachmentDoc.builder().taskId(taskOther).key(evidence).contentType("application/pdf")
                .createdAt(Instant.now()).createdBy("op-1").build());
        assertThat(read(auth("op-1", org, "OPERATIVO"), evidence)).isEqualTo(200);
        assertThatThrownBy(() -> read(op, evidence)).isInstanceOf(FileAccessDeniedException.class);
    }

    @Test
    void retiredEvidenceIs404ForEveryoneButTheAdministrator() {
        var op = auth("op", org, "OPERATIVO");
        String taskMine = tasks.findAll().stream().filter(t -> mine.equals(t.getBoardId())).findFirst().orElseThrow().getId();
        String key = upload(op, "task-attachment", mine);
        mongo.save(AttachmentDoc.builder().taskId(taskMine).key(key).contentType("application/pdf")
                .createdAt(Instant.now()).createdBy("op").build());
        assertThat(read(op, key)).isEqualTo(200);

        mongo.updateFirst(Query.query(Criteria.where("key").is(key)),
                new Update().set("removedAt", Instant.now())
                        .set("removedBy", "sup-mine").set("removalReason", "Foto de otro condominio"),
                AttachmentDoc.class);

        assertThatThrownBy(() -> read(op, key)).satisfies(e -> assertThat(
                ((ResponseStatusException) e).getStatusCode().value()).isEqualTo(404));
        assertThatThrownBy(() -> read(auth("sup-mine", org, "SUPERVISOR"), key)).satisfies(e -> assertThat(
                ((ResponseStatusException) e).getStatusCode().value()).isEqualTo(404));
        assertThat(read(auth("adm", org, "ADMINISTRADOR"), key)).isEqualTo(200);
        var superadmin = new UsernamePasswordAuthenticationToken("root", null, List.of(new SimpleGrantedAuthority("ROLE_USER")));
        superadmin.setDetails(Map.of("roles", List.of("SUPERADMIN")));
        assertThat(read(superadmin, key)).isEqualTo(200);
        // quien no tiene acceso sigue recibiendo 403 (no se revela nada)
        assertThatThrownBy(() -> read(auth("sup-other", org, "SUPERVISOR"), key)).isInstanceOf(FileAccessDeniedException.class);
    }
}
