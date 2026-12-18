package com.condos.board.it;

import com.condos.board.evidence.CodedException;
import com.condos.board.model.*;
import com.condos.board.report.*;
import com.condos.board.repository.BoardRepository;
import com.condos.board.users.UserNamesClient;
import com.lowagie.text.pdf.PdfReader;
import com.lowagie.text.pdf.parser.PdfTextExtractor;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import io.minio.BucketExistsArgs;
import io.minio.MakeBucketArgs;
import io.minio.MinioClient;
import io.minio.PutObjectArgs;
import org.junit.jupiter.api.*;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.repository.support.MongoRepositoryFactory;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.MinIOContainer;
import org.testcontainers.containers.MongoDBContainer;
import org.testcontainers.utility.DockerImageName;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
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
 * S8-03 (BE-8.5/BE-8.6) con Mongo y MinIO reales: límites de día en CDMX (no UTC), evidencias retiradas fuera,
 * pendientes con vencidas primero, nombres con respaldo y un PDF con fotos reales (JPEG con EXIF y PNG). Deja el PDF
 * de ejemplo en {@code target/work-report-sample.pdf} (para la captura de la primera página).
 */
@Tag("it")
class WorkReportIT {

    static final String BUCKET = "condos-attachments";
    static MongoDBContainer mongoC;
    static MongoClient mongoClient;
    static MinIOContainer minio;
    static MinioClient s3;

    MongoTemplate mongo;
    WorkReportService service;
    String org, board;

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

    @BeforeEach
    void seed() {
        mongo = new MongoTemplate(mongoClient, "condos_report_it");
        mongo.getDb().drop();
        var boards = new MongoRepositoryFactory(mongo).getRepository(BoardRepository.class);
        var names = mock(UserNamesClient.class);
        when(names.names(anyString(), any())).thenReturn(Map.of("luis", "Luis Pérez", "ana", "Ana Ruiz"));
        service = new WorkReportService(mongo, boards, names, Clock.fixed(Instant.parse("2026-12-18T16:42:00Z"), ZoneOffset.UTC));
        org = new org.bson.types.ObjectId().toHexString();
        Board b = new Board();
        b.orgId = org;
        b.name = "Torres del Sol";
        board = mongo.save(b).id;
    }

    String task(String title, TaskStatus st, String assignee, String created, String completed, String due) {
        Task t = Task.newTask(org, board, title, "Trabajo en la torre A.", assignee,
                due == null ? null : LocalDate.parse(due).atStartOfDay(ZoneOffset.UTC).toInstant(), "ana");
        t.setStatus(st);
        t.setCreatedAt(Instant.parse(created));
        if (completed != null) t.setCompletedAt(Instant.parse(completed));
        return mongo.save(t).getId();
    }

    String photo(String taskId, AttachmentPhase phase, byte[] bytes, String type, boolean removed) throws Exception {
        String key = "orgs/" + org + "/boards/" + board + "/task-attachment/" + java.util.UUID.randomUUID() + (type.equals("image/png") ? ".png" : ".jpg");
        s3.putObject(PutObjectArgs.builder().bucket(BUCKET).object(key).contentType(type)
                .stream(new ByteArrayInputStream(bytes), bytes.length, -1).build());
        var a = AttachmentDoc.builder().taskId(taskId).key(key).contentType(type).size((long) bytes.length)
                .createdAt(Instant.now()).createdBy("luis").phase(phase).build();
        if (removed) { a.setRemovedAt(Instant.now()); a.setRemovedBy("ana"); a.setRemovalReason("Foto de otro condominio"); }
        mongo.save(a);
        return key;
    }

    static byte[] image(String fmt, int w, int h, Color c) throws Exception {
        var img = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        var g = img.createGraphics();
        g.setColor(c);
        g.fillRect(0, 0, w, h);
        g.setColor(Color.DARK_GRAY);
        g.fillRect(0, 0, w / 3, h); // marca a la izquierda para ver la orientación
        g.dispose();
        var bos = new ByteArrayOutputStream();
        ImageIO.write(img, fmt, bos);
        return bos.toByteArray();
    }

    @Test
    void cdmxDayBoundariesRemovedEvidenceAndSummary() throws Exception {
        // 1 dic 00:30 CDMX = 06:30Z (entra); 30 nov 23:30 CDMX = 05:30Z del 1 dic (NO entra aunque en UTC sea diciembre)
        String t1 = task("Reparar fuga en la cisterna", TaskStatus.DONE, "luis", "2026-11-27T15:00:00Z", "2026-12-01T06:30:00Z", null);
        task("Cambio de focos (noviembre)", TaskStatus.DONE, "luis", "2026-11-20T15:00:00Z", "2026-12-01T05:30:00Z", null);
        String t2 = task("Pintar barandal", TaskStatus.DONE, null, "2026-12-10T15:00:00Z", "2026-12-10T20:00:00Z", null);
        task("Reparar bomba", TaskStatus.IN_PROGRESS, "luis", "2026-12-05T15:00:00Z", null, "2026-12-12");
        task("Revisar portón", TaskStatus.OPEN, "x-desconocido", "2026-12-15T15:00:00Z", null, "2026-12-20");
        task("Podar jardín", TaskStatus.OPEN, null, "2026-12-15T15:00:00Z", null, null);
        task("Cancelada", TaskStatus.CANCELED, null, "2026-12-15T15:00:00Z", null, null);
        photo(t1, AttachmentPhase.BEFORE, image("jpeg", 64, 48, Color.LIGHT_GRAY), "image/jpeg", false);
        photo(t1, AttachmentPhase.AFTER, image("png", 64, 48, Color.WHITE), "image/png", false);
        photo(t2, AttachmentPhase.AFTER, image("png", 64, 48, Color.WHITE), "image/png", true); // retirada (S8-01)

        var p = service.period("2026-12-01", "2026-12-31");
        WorkReport r = service.build(board, p[0], p[1], "ana");
        assertThat(r.done()).extracting(WorkReport.DoneTask::title).containsExactly("Reparar fuga en la cisterna", "Pintar barandal");
        assertThat(r.done().get(0).assigneeName()).isEqualTo("Luis Pérez");
        assertThat(r.done().get(0).before()).hasSize(1);
        assertThat(r.done().get(1).after()).isEmpty(); // la retirada no aparece
        assertThat(r.done().get(1).assigneeName()).isNull();
        assertThat(r.summary().done()).isEqualTo(2);
        assertThat(r.summary().inProgress()).isEqualTo(1);
        assertThat(r.summary().open()).isEqualTo(2);
        assertThat(r.summary().overdue()).isEqualTo(1);
        assertThat(r.summary().doneWithBeforeAfter()).isEqualTo(1);
        assertThat(r.summary().avgCloseDays()).isEqualTo(1.9); // (3.65 + 0.21) / 2
        assertThat(r.pending()).extracting(WorkReport.PendingTask::title).containsExactly("Reparar bomba", "Revisar portón", "Podar jardín");
        assertThat(r.pending().get(0).daysOverdue()).isEqualTo(6);
        assertThat(r.pending().get(1).assigneeName()).isEqualTo(WorkReportService.UNKNOWN_PERSON);
        assertThat(r.generatedByName()).isEqualTo("Ana Ruiz");
        assertThat(r.truncated()).isFalse();

        // PDF con las fotos reales de MinIO
        byte[] pdf = new WorkReportPdf().render(r, new ReportImages(s3, BUCKET)::load);
        Files.createDirectories(Path.of("target"));
        Files.write(Path.of("target/work-report-sample.pdf"), pdf);
        var reader = new PdfReader(pdf);
        String page1 = new PdfTextExtractor(reader).getTextFromPage(1);
        assertThat(page1).contains("TORRES DEL SOL", "Periodo: 1 al 31 de diciembre de 2026", "Reparar fuga en la cisterna",
                "Terminada el 1 dic 2026 · Luis Pérez · 4 días", "Sin foto");
        assertThat(page1).doesNotContain("Foto disponible en Condomina"); // las dos fotos se leyeron
    }

    @Test
    void periodValidation() {
        assertThatThrownBy(() -> service.period("2026-12-10", "2026-12-01")).isInstanceOf(CodedException.class);
        assertThatThrownBy(() -> service.period("2026-12-01", "2027-01-31")).isInstanceOf(CodedException.class); // futuro
        assertThatThrownBy(() -> service.period("2025-01-01", "2026-12-31")).isInstanceOf(CodedException.class); // > 366 días
        assertThatThrownBy(() -> service.period("2026-12", "2026-12-31")).isInstanceOf(CodedException.class);
        assertThat(service.period("2025-12-31", "2026-12-31")).hasSize(2); // 366 días exactos
        assertThatThrownBy(() -> service.build(new org.bson.types.ObjectId().toHexString(), LocalDate.now(), LocalDate.now(), "ana"))
                .isInstanceOf(CodedException.class);
    }
}
