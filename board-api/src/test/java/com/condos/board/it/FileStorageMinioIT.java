package com.condos.board.it;

import com.condos.board.files.FileAccessDeniedException;
import com.condos.board.files.FileStorageService;
import com.condos.board.model.Unit;
import com.condos.board.repository.*;
import com.condos.board.security.JwtAuth;
import io.minio.BucketExistsArgs;
import io.minio.MakeBucketArgs;
import io.minio.MinioClient;
import io.minio.StatObjectArgs;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.web.server.ResponseStatusException;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.MinIOContainer;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * S2-04 con almacenamiento S3-compatible REAL (QA-S2-04g/h/m): tamaño límite sin escribir nada,
 * cabeceras de descarga, org ajena = objeto inexistente.
 * Imagen configurable con {@code -Dit.minio.image} (por defecto la de Chainguard: las públicas de
 * MinIO ya no se pueden descargar). Sin Docker o sin la imagen → SKIPPED (la guarda de CI lo detecta).
 */
@Tag("it")
@Testcontainers(disabledWithoutDocker = true)
class FileStorageMinioIT {

    static final String A = "aaaaaaaaaaaaaaaaaaaaaaaa";
    static final String B = "bbbbbbbbbbbbbbbbbbbbbbbb";

    /** S2-09 (QA-S2-B2): org propia por test para no depender del orden (el bucket es compartido). */
    static String freshOrg() {
        return new org.bson.types.ObjectId().toHexString();
    }
    static final String U1 = "111111111111111111111111";
    static final String BA = "cccccccccccccccccccccccc"; // S8-02: board de A
    static final String BB = "dddddddddddddddddddddddd"; // S8-02: board de B
    static final String BUCKET = "condos-attachments";

    static MinIOContainer minio;
    static MinioClient client;

    FileStorageService service;
    BoardRepository boards;

    @BeforeAll
    static void start() throws Exception {
        assumeTrue(DockerClientFactory.instance().isDockerAvailable(), "Docker no disponible");
        String image = System.getProperty("it.minio.image", "cgr.dev/chainguard/minio:latest");
        try {
            minio = new MinIOContainer(DockerImageName.parse(image).asCompatibleSubstituteFor("minio/minio"));
            minio.start();
        } catch (RuntimeException ex) {
            assumeTrue(false, "No se pudo iniciar " + image + ": " + ex.getMessage());
        }
        client = MinioClient.builder().endpoint(minio.getS3URL()).region("us-east-1")
                .credentials(minio.getUserName(), minio.getPassword()).build();
        if (!client.bucketExists(BucketExistsArgs.builder().bucket(BUCKET).build())) {
            client.makeBucket(MakeBucketArgs.builder().bucket(BUCKET).build());
        }
    }

    @BeforeEach
    void setUp() {
        var units = mock(UnitRepository.class);
        boards = mock(BoardRepository.class);
        Unit u = Unit.newUnit(A, "b", "Casa 1", "Owner", "res1", BigDecimal.ONE);
        u.setId(U1);
        when(units.findById(U1)).thenReturn(Optional.of(u));
        var jwt = new JwtAuth(boards, mock(TaskRepository.class), units, mock(AmenityRepository.class),
                mock(ReservationRepository.class), mock(AnnouncementRepository.class));
        for (String[] b : new String[][]{{BA, A}, {BB, B}}) {
            var board = new com.condos.board.model.Board();
            board.id = b[0];
            board.orgId = b[1];
            when(boards.findById(b[0])).thenReturn(Optional.of(board));
        }
        service = new FileStorageService(client, jwt, units, boards,
                mock(com.condos.board.files.FileOwnerResolver.class), BUCKET);
    }

    static Authentication user(String id, String org, String role) {
        var a = new UsernamePasswordAuthenticationToken(id, null, List.of(new SimpleGrantedAuthority("ROLE_USER")));
        a.setDetails(Map.of("orgs", List.of(Map.of("orgId", org, "role", role))));
        return a;
    }

    static byte[] pdf(int size) {
        byte[] b = new byte[size];
        byte[] h = "%PDF-1.7\n".getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(h, 0, b, 0, h.length);
        return b;
    }

    @Test
    void exactLimitStoredAndDownloadedWithSafeHeaders() throws Exception {
        var adm = user("adm", A, "ADMINISTRADOR");
        int max = (int) FileStorageService.MAX_BYTES;
        var r = service.upload(adm, A, "payment-receipt", U1, null,
                new MockMultipartFile("file", "recibo.pdf", "text/html", pdf(max)));
        assertThat(r.size()).isEqualTo(max);

        var res = new MockHttpServletResponse();
        service.download(user("res1", A, "CONDOMINO"), r.key(), res);
        assertThat(res.getStatus()).isEqualTo(200);
        assertThat(res.getContentType()).isEqualTo("application/pdf");
        assertThat(res.getHeader("Content-Disposition")).startsWith("attachment;");
        assertThat(res.getHeader("X-Content-Type-Options")).isEqualTo("nosniff");
        assertThat(res.getContentAsByteArray()).hasSize(max);
    }

    @Test
    void oversizeIs413AndNothingWritten() {
        String org = freshOrg();
        String board = freshOrg();
        var b = new com.condos.board.model.Board();
        b.id = board;
        b.orgId = org;
        when(boards.findById(board)).thenReturn(Optional.of(b));
        var adm = user("adm", org, "ADMINISTRADOR");
        assertThatThrownBy(() -> service.upload(adm, org, "expense-receipt", null, board,
                new MockMultipartFile("file", "big.pdf", "application/pdf", pdf((int) FileStorageService.MAX_BYTES + 1))))
                .satisfies(e -> assertThat(((ResponseStatusException) e).getStatusCode().value()).isEqualTo(413));
        // no hay objetos expense-receipt en el bucket
        var it = client.listObjects(io.minio.ListObjectsArgs.builder().bucket(BUCKET)
                .prefix("orgs/" + org + "/").build()).iterator();
        assertThat(it.hasNext()).isFalse();
    }

    @Test
    void otherOrgAndMissingAreSame403() throws Exception {
        var r = service.upload(user("adm", A, "ADMINISTRADOR"), A, "expense-receipt", null, BA,
                new MockMultipartFile("file", "a.pdf", "application/pdf", pdf(100)));
        client.statObject(StatObjectArgs.builder().bucket(BUCKET).object(r.key()).build());
        var admB = user("admB", B, "ADMINISTRADOR");
        assertThatThrownBy(() -> service.download(admB, r.key(), new MockHttpServletResponse()))
                .isInstanceOf(FileAccessDeniedException.class);
        String missingA = "orgs/" + A + "/expense-receipt/0b7c1a52-3c1e-4b8a-9f5e-1a2b3c4d5e6f.pdf";
        assertThatThrownBy(() -> service.download(user("adm", A, "ADMINISTRADOR"), missingA, new MockHttpServletResponse()))
                .isInstanceOf(FileAccessDeniedException.class);
    }

    /** S2-10 / QA-S2-B3 con almacenamiento real: cada propósito, propia org 200 y otra org 403. */
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {
            "payment-receipt", "expense-receipt", "announcement", "charge-act", "task-attachment"})
    void everyPurposeIsIsolatedByOrg(String purpose) throws Exception {
        var adm = user("adm", A, "ADMINISTRADOR");
        var r = service.upload(adm, A, purpose, "payment-receipt".equals(purpose) ? U1 : null,
                "payment-receipt".equals(purpose) ? null : BA,
                new MockMultipartFile("file", "a.pdf", "application/pdf", pdf(64)));
        var ok = new MockHttpServletResponse();
        service.download(adm, r.key(), ok);
        assertThat(ok.getStatus()).isEqualTo(200);
        assertThatThrownBy(() -> service.download(user("other", B, "CONDOMINO"), r.key(), new MockHttpServletResponse()))
                .isInstanceOf(FileAccessDeniedException.class);
        assertThatThrownBy(() -> service.download(user("other", B, "ADMINISTRADOR"), r.key(), new MockHttpServletResponse()))
                .isInstanceOf(FileAccessDeniedException.class);
    }
}
