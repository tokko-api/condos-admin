package com.condos.board.files;

import com.condos.board.model.Board;
import com.condos.board.model.Unit;
import com.condos.board.repository.*;
import com.condos.board.security.JwtAuth;
import io.minio.*;
import io.minio.errors.ErrorResponseException;
import io.minio.messages.ErrorResponse;
import okhttp3.Headers;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.web.server.ResponseStatusException;

import java.io.ByteArrayInputStream;
import java.math.BigDecimal;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/** S2-04 (SEC-04): matriz de autorización, validación y cabeceras (QA-S2-04a/c/f/h/i/k/l/m). */
class FileStorageServiceTest {

    static final String A = "aaaaaaaaaaaaaaaaaaaaaaaa";
    static final String B = "bbbbbbbbbbbbbbbbbbbbbbbb";
    static final String U1 = "111111111111111111111111";   // unidad de A, residente "res1"
    static final String U2 = "222222222222222222222222";   // unidad de A, residente "res2"
    static final String UB = "333333333333333333333333";   // unidad de B
    static final String BOARD_A = "cccccccccccccccccccccccc";   // de A, supervisor "sup1"
    static final String BOARD_A2 = "dddddddddddddddddddddddd";  // S8-02: otro condominio de A, supervisor "sup2"
    static final String BOARD_B = "eeeeeeeeeeeeeeeeeeeeeeee";   // de B

    MinioClient storage;
    UnitRepository units;
    BoardRepository boards;
    FileStorageService service;
    FileOwnerResolver owners;
    TaskRepository tasks;
    Map<String, Map<String, String>> objects;   // key -> metadata (simula el bucket)

    @BeforeEach
    void setUp() throws Exception {
        storage = mock(MinioClient.class);
        units = mock(UnitRepository.class);
        boards = mock(BoardRepository.class);
        tasks = mock(TaskRepository.class);
        var jwt = new JwtAuth(boards, tasks, units, mock(AmenityRepository.class),
                mock(ReservationRepository.class), mock(AnnouncementRepository.class));
        owners = mock(FileOwnerResolver.class);
        service = new FileStorageService(storage, jwt, units, boards, owners, "bucket");
        objects = new HashMap<>();

        when(units.findById(U1)).thenReturn(Optional.of(unit(U1, A, "res1")));
        when(units.findById(U2)).thenReturn(Optional.of(unit(U2, A, "res2")));
        when(units.findById(UB)).thenReturn(Optional.of(unit(UB, B, "resB")));
        when(boards.findById(BOARD_A)).thenReturn(Optional.of(board(BOARD_A, A, "sup1")));
        when(boards.findById(BOARD_A2)).thenReturn(Optional.of(board(BOARD_A2, A, "sup2")));
        when(boards.findById(BOARD_B)).thenReturn(Optional.of(board(BOARD_B, B, "supB")));
        when(units.findByResidentUserId("res1")).thenReturn(List.of(unit(U1, A, "res1")));
        // S9-01 (ARQ-56): el operativo "op" tiene una tarea asignada en BOARD_A (y en ningún otro board)
        when(tasks.existsByBoardIdAndAssigneeIdAndStatusNot(BOARD_A, "op", com.condos.board.model.TaskStatus.ARCHIVED))
                .thenReturn(true);

        when(storage.putObject(any())).thenAnswer(i -> {
            PutObjectArgs a = i.getArgument(0);
            Map<String, String> meta = new HashMap<>();
            a.userMetadata().forEach((k, v) -> meta.put(k.toLowerCase().replace("x-amz-meta-", ""), v));
            objects.put(a.object(), meta);
            return null;
        });
        when(storage.statObject(any())).thenAnswer(i -> {
            StatObjectArgs a = i.getArgument(0);
            var meta = objects.get(a.object());
            if (meta == null) throw notFound();
            var h = new Headers.Builder().add("Content-Type", "text/html").add("Content-Length", "5")
                    .add("ETag", "\"e\"").add("Last-Modified", "Tue, 15 Dec 2026 10:00:00 GMT");
            meta.forEach((k, v) -> h.add("x-amz-meta-" + k, v));
            return new StatObjectResponse(h.build(), "bucket", "us-east-1", a.object());
        });
        when(storage.getObject(any())).thenAnswer(i -> new GetObjectResponse(Headers.of(), "bucket", "us-east-1",
                ((GetObjectArgs) i.getArgument(0)).object(), new ByteArrayInputStream("%PDF-".getBytes())));
    }

    static ErrorResponseException notFound() {
        return new ErrorResponseException(new ErrorResponse("NoSuchKey", "nf", "bucket", "o", "r", "id", "h"), null, "");
    }

    static Board board(String id, String org, String supervisor) {
        Board b = new Board();
        b.id = id;
        b.orgId = org;
        b.supervisorUserId = supervisor;
        return b;
    }

    static Unit unit(String id, String org, String resident) {
        Unit u = Unit.newUnit(org, BOARD_A, "A-" + id.charAt(0), "Owner", resident, BigDecimal.ONE);
        u.setId(id);
        return u;
    }

    static Authentication user(String id, String... orgRole) {
        List<Map<String, Object>> orgs = new ArrayList<>();
        for (int i = 0; i < orgRole.length; i += 2) orgs.add(Map.of("orgId", orgRole[i], "role", orgRole[i + 1]));
        var a = new UsernamePasswordAuthenticationToken(id, null, List.of(new SimpleGrantedAuthority("ROLE_USER")));
        a.setDetails(Map.of("orgs", orgs));
        return a;
    }

    static MockMultipartFile file(byte[] data, String name, String declaredType) {
        return new MockMultipartFile("file", name, declaredType, data);
    }

    private static int status(Throwable t) {
        return ((ResponseStatusException) t).getStatusCode().value();
    }

    private String uploadAs(Authentication who, String org, String purpose, String unit) {
        String board = "payment-receipt".equals(purpose) ? null : (B.equals(org) ? BOARD_B : BOARD_A);
        return uploadTo(who, org, purpose, unit, board);
    }

    private String uploadTo(Authentication who, String org, String purpose, String unit, String board) {
        return service.upload(who, org, purpose, unit, board, file(TestFiles.pdf(), "recibo.pdf", "application/pdf")).key();
    }

    // ---------- subida ----------

    @Test
    void uploadGeneratesServerKeyAndIgnoresClientNameAndType() {
        var adm = user("adm", A, "ADMINISTRADOR");
        var r = service.upload(adm, A, "payment-receipt", U1, null,
                file(TestFiles.png(), "../../etc/pa\u0000ss‮wd.html", "text/html"));
        assertThat(r.key()).matches("orgs/" + A + "/payment-receipt/" + U1 + "/[0-9a-f-]{36}\\.png");
        assertThat(r.key()).doesNotContain("etc").doesNotContain("html");
        assertThat(r.contentType()).isEqualTo("image/png");
        assertThat(r.fileName()).doesNotContain("/").doesNotContain("\u0000").doesNotContain("‮");
        assertThat(objects.get(r.key())).containsEntry("org", A).containsEntry("uploaded-by", "adm")
                .containsEntry("detected-type", "image/png");
    }

    @Test
    void uploadSendsKnownSize() throws Exception {
        uploadAs(user("adm", A, "ADMINISTRADOR"), A, "expense-receipt", null);
        var captor = ArgumentCaptor.forClass(PutObjectArgs.class);
        verify(storage).putObject(captor.capture());
        assertThat(captor.getValue().objectSize()).isEqualTo(TestFiles.pdf().length);
    }

    @Test
    void uploadToOtherOrgIs403AndInvalidSelectorsAre400() {
        var admA = user("adm", A, "ADMINISTRADOR");
        assertThatThrownBy(() -> uploadAs(admA, B, "expense-receipt", null)).satisfies(e -> assertThat(status(e)).isEqualTo(403));
        assertThatThrownBy(() -> uploadAs(admA, "not-an-id", "expense-receipt", null)).satisfies(e -> assertThat(status(e)).isEqualTo(400));
        assertThatThrownBy(() -> uploadAs(admA, null, "expense-receipt", null)).satisfies(e -> assertThat(status(e)).isEqualTo(400));
        assertThatThrownBy(() -> uploadAs(admA, A, "free-text", null)).satisfies(e -> assertThat(status(e)).isEqualTo(400));
        assertThatThrownBy(() -> uploadAs(admA, A, "payment-receipt", null)).satisfies(e -> assertThat(status(e)).isEqualTo(400));
        assertThat(objects).isEmpty();
    }

    @Test
    void uploadRules() {
        var res1 = user("res1", A, "CONDOMINO");
        // residente: su comprobante sí; el de otra unidad no; gastos/comunicados no; incidencia sí
        assertThat(uploadAs(res1, A, "payment-receipt", U1)).isNotNull();
        assertThatThrownBy(() -> uploadAs(res1, A, "payment-receipt", U2)).satisfies(e -> assertThat(status(e)).isEqualTo(403));
        assertThatThrownBy(() -> uploadAs(res1, A, "expense-receipt", null)).satisfies(e -> assertThat(status(e)).isEqualTo(403));
        assertThatThrownBy(() -> uploadAs(res1, A, "announcement", null)).satisfies(e -> assertThat(status(e)).isEqualTo(403));
        assertThat(uploadAs(res1, A, "task-attachment", null)).isNotNull();
        // operativo: no sube comunicados ni actas
        var op = user("op", A, "OPERATIVO");
        assertThatThrownBy(() -> uploadAs(op, A, "charge-act", null)).satisfies(e -> assertThat(status(e)).isEqualTo(403));
        assertThat(uploadAs(op, A, "payment-receipt", U2)).isNotNull();
        // unidad de otra org con orgId=A → 403
        var adm = user("adm", A, "ADMINISTRADOR");
        assertThatThrownBy(() -> uploadAs(adm, A, "payment-receipt", UB)).satisfies(e -> assertThat(status(e)).isEqualTo(403));
    }

    @Test
    void boardMustBelongToOrg() {
        var admB = user("adm", B, "ADMINISTRADOR");
        assertThatThrownBy(() -> service.upload(admB, B, "task-attachment", null, BOARD_A,
                file(TestFiles.pdf(), "a.pdf", "application/pdf"))).satisfies(e -> assertThat(status(e)).isEqualTo(403));
    }

    @Test
    void fakeTypesAndEmptyAre400AndNothingWritten() {
        var adm = user("adm", A, "ADMINISTRADOR");
        for (byte[] bad : List.of(TestFiles.html(), TestFiles.svg(), TestFiles.ole(), TestFiles.zip("a.txt"))) {
            assertThatThrownBy(() -> service.upload(adm, A, "expense-receipt", null, BOARD_A, file(bad, "x.png", "image/png")))
                    .satisfies(e -> assertThat(status(e)).isEqualTo(400));
        }
        assertThatThrownBy(() -> service.upload(adm, A, "expense-receipt", null, BOARD_A, file(new byte[0], "x.pdf", "application/pdf")))
                .satisfies(e -> assertThat(status(e)).isEqualTo(400));
        assertThat(objects).isEmpty();
    }

    @Test
    void sizeLimitExactly10MiBOkOneMoreIs413() {
        var adm = user("adm", A, "ADMINISTRADOR");
        int max = (int) FileStorageService.MAX_BYTES;
        assertThat(service.upload(adm, A, "expense-receipt", null, BOARD_A,
                file(TestFiles.pdfOfSize(max), "a.pdf", "application/pdf")).size()).isEqualTo(max);
        objects.clear();
        assertThatThrownBy(() -> service.upload(adm, A, "expense-receipt", null, BOARD_A,
                file(TestFiles.pdfOfSize(max + 1), "b.pdf", "application/pdf")))
                .satisfies(e -> assertThat(status(e)).isEqualTo(413));
        assertThat(objects).isEmpty();
    }

    // ---------- lectura ----------

    private MockHttpServletResponse get(Authentication who, String key) {
        var res = new MockHttpServletResponse();
        service.download(who, key, res);
        return res;
    }

    @Test
    void readMatrix() {
        var admA = user("adm", A, "ADMINISTRADOR");
        String receiptU1 = uploadAs(admA, A, "payment-receipt", U1);
        String expense = uploadAs(admA, A, "expense-receipt", null);
        String announcement = uploadAs(admA, A, "announcement", null);

        assertThat(get(admA, receiptU1).getStatus()).isEqualTo(200);                       // A → A
        assertThat(get(user("op", A, "OPERATIVO"), receiptU1).getStatus()).isEqualTo(200);  // OPERATIVO de A
        assertThat(get(user("res1", A, "CONDOMINO"), receiptU1).getStatus()).isEqualTo(200); // residente de la unidad
        assertThatThrownBy(() -> get(user("res2", A, "CONDOMINO"), receiptU1))             // otra unidad de A
                .satisfies(e -> assertThat(status(e)).isEqualTo(403));
        assertThatThrownBy(() -> get(user("admB", B, "ADMINISTRADOR"), receiptU1))          // B → A
                .satisfies(e -> assertThat(status(e)).isEqualTo(403));
        assertThatThrownBy(() -> get(user("res1", A, "CONDOMINO"), expense))
                .satisfies(e -> assertThat(status(e)).isEqualTo(403));
        assertThat(get(user("res1", A, "CONDOMINO"), announcement).getStatus()).isEqualTo(200);
    }

    @Test
    void otherOrgAndMissingObjectGiveSameResponse() {
        var admA = user("adm", A, "ADMINISTRADOR");
        String existingB = uploadAs(user("admB", B, "ADMINISTRADOR"), B, "expense-receipt", null);
        String missingB = "orgs/" + B + "/expense-receipt/0b7c1a52-3c1e-4b8a-9f5e-1a2b3c4d5e6f.pdf";
        String missingA = "orgs/" + A + "/expense-receipt/0b7c1a52-3c1e-4b8a-9f5e-1a2b3c4d5e6f.pdf";

        Throwable e1 = catchIt(() -> get(admA, existingB));
        Throwable e2 = catchIt(() -> get(admA, missingB));
        Throwable e3 = catchIt(() -> get(admA, missingA)); // autorizado pero no existe: tampoco revela
        for (Throwable e : List.of(e1, e2, e3)) {
            assertThat(e).isInstanceOf(FileAccessDeniedException.class);
            assertThat(e.getMessage()).isEqualTo(e1.getMessage());
        }
    }

    private static Throwable catchIt(Runnable r) {
        try { r.run(); return null; } catch (Throwable t) { return t; }
    }

    @Test
    void legacyKeysOnlySuperadmin() {
        objects.put("boards/b1/tasks/t1/x.png", new HashMap<>());
        assertThatThrownBy(() -> get(user("adm", A, "ADMINISTRADOR"), "boards/b1/tasks/t1/x.png"))
                .satisfies(e -> assertThat(status(e)).isEqualTo(403));
        var sa = user("root", "000000000000000000000000", "SUPERADMIN");
        var res = get(sa, "boards/b1/tasks/t1/x.png");
        assertThat(res.getStatus()).isEqualTo(200);
        assertThat(res.getContentType()).isEqualTo("application/octet-stream"); // nunca el del cliente/objeto
    }

    @Test
    void traversalAndMalformedKeysAre400WithoutTouchingStorage() throws Exception {
        var adm = user("adm", A, "ADMINISTRADOR");
        for (String k : List.of("orgs/" + A + "/../" + B + "/x", "orgs%2F" + B, "orgs/" + A + "//x",
                "orgs\\" + A + "\\x", "%2e%2e/x", "a/../b", "/etc/passwd", "x".repeat(600))) {
            assertThatThrownBy(() -> get(adm, k)).as(k).satisfies(e -> assertThat(status(e)).isIn(400, 403));
        }
        verify(storage, never()).statObject(any());
        verify(storage, never()).getObject(any());
    }

    @Test
    void downloadHeadersAreSafe() {
        var adm = user("adm", A, "ADMINISTRADOR");
        String key = service.upload(adm, A, "expense-receipt", null, BOARD_A,
                file(TestFiles.pdf(), "Recibo enero ñ.pdf", "text/html")).key();
        var res = get(adm, key);
        assertThat(res.getContentType()).isEqualTo("application/pdf");          // detectado, no text/html
        assertThat(res.getHeader("Content-Disposition")).startsWith("attachment; filename*=UTF-8''Recibo%20enero%20%C3%B1.pdf");
        assertThat(res.getHeader("X-Content-Type-Options")).isEqualTo("nosniff");
        assertThat(res.getHeader("Cache-Control")).isEqualTo("private, no-store");
        assertThat(res.getHeader("Content-Security-Policy")).isEqualTo("default-src 'none'; sandbox");
    }

    @Test
    void storageErrorsAreGeneric500() throws Exception {
        doThrow(new IllegalStateException("minio internals at http://minio:9000")).when(storage).putObject(any());
        assertThatThrownBy(() -> uploadAs(user("adm", A, "ADMINISTRADOR"), A, "expense-receipt", null))
                .satisfies(e -> assertThat(status(e)).isEqualTo(500))
                .hasMessageNotContaining("minio");
    }

    // ---------- complete de adjuntos de tarea ----------

    @Test
    void taskAttachmentCompleteRequiresServerIssuedKeyOfSameOrgAndBoard() {
        String key = uploadAs(user("res1", A, "CONDOMINO"), A, "task-attachment", null);
        assertThat(key).startsWith("orgs/" + A + "/boards/" + BOARD_A + "/task-attachment/");
        var stored = service.requireTaskAttachment(key, A, BOARD_A);
        assertThat(stored.contentType()).isEqualTo("application/pdf");

        assertThatThrownBy(() -> service.requireTaskAttachment(key, B, BOARD_A)).satisfies(e -> assertThat(status(e)).isEqualTo(400));
        assertThatThrownBy(() -> service.requireTaskAttachment(key, A, BOARD_A2)).satisfies(e -> assertThat(status(e)).isEqualTo(400)); // S8-02
        String receipt = uploadAs(user("adm", A, "ADMINISTRADOR"), A, "payment-receipt", U1);
        assertThatThrownBy(() -> service.requireTaskAttachment(receipt, A, BOARD_A)).satisfies(e -> assertThat(status(e)).isEqualTo(400));
        assertThatThrownBy(() -> service.requireTaskAttachment("boards/x/tasks/y/z.png", A, BOARD_A)).satisfies(e -> assertThat(status(e)).isEqualTo(400));
        assertThatThrownBy(() -> service.requireTaskAttachment(
                "orgs/" + A + "/task-attachment/0b7c1a52-3c1e-4b8a-9f5e-1a2b3c4d5e6f.png", A, BOARD_A))
                .satisfies(e -> assertThat(status(e)).isEqualTo(400)); // legada: no se adopta en un recurso nuevo
        assertThatThrownBy(() -> service.requireTaskAttachment(
                "orgs/" + A + "/boards/" + BOARD_A + "/task-attachment/0b7c1a52-3c1e-4b8a-9f5e-1a2b3c4d5e6f.png", A, BOARD_A))
                .satisfies(e -> assertThat(status(e)).isEqualTo(400)); // no emitida / no existe
    }

    // ---------- S2-10 / QA-S2-B3: prefijo de key por propósito (propio OK, otra org 403) ----------

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {
            "payment-receipt", "expense-receipt", "announcement", "charge-act", "task-attachment"})
    void readByPurposeOwnOrgOkOtherOrg403(String purpose) {
        var admA = user("adm", A, "ADMINISTRADOR");
        String key = uploadAs(admA, A, purpose, "payment-receipt".equals(purpose) ? U1 : null);

        assertThat(get(admA, key).getStatus()).isEqualTo(200);
        for (String role : List.of("ADMINISTRADOR", "SUPERVISOR", "OPERATIVO", "CONDOMINO")) {
            assertThatThrownBy(() -> get(user("x", B, role), key)).as("%s de B → %s de A", role, purpose)
                    .isInstanceOf(FileAccessDeniedException.class);
        }
        // un residente de A que vive en la unidad del comprobante pero cuyo JWT es solo de B tampoco
        assertThatThrownBy(() -> get(user("res1", B, "CONDOMINO"), key)).isInstanceOf(FileAccessDeniedException.class);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {
            "payment-receipt", "expense-receipt", "announcement", "charge-act", "task-attachment"})
    void uploadByPurposeToOtherOrgIs403(String purpose) {
        var admB = user("admB", B, "ADMINISTRADOR");
        assertThatThrownBy(() -> uploadAs(admB, A, purpose, "payment-receipt".equals(purpose) ? U1 : null))
                .satisfies(e -> assertThat(status(e)).isEqualTo(403));
        // residente de U1 pero sin asignación en A
        assertThatThrownBy(() -> uploadAs(user("res1", B, "CONDOMINO"), A, purpose, "payment-receipt".equals(purpose) ? U1 : null))
                .satisfies(e -> assertThat(status(e)).isEqualTo(403));
    }

    // ---------- S8-02 (ARQ-50): archivos autorizados por condominio ----------

    @Test
    void boardScopedPurposesRequireBoardOnUpload() {
        var adm = user("adm", A, "ADMINISTRADOR");
        for (String purpose : List.of("expense-receipt", "announcement", "charge-act", "task-attachment")) {
            assertThatThrownBy(() -> uploadTo(adm, A, purpose, null, null)).as(purpose)
                    .satisfies(e -> assertThat(status(e)).isEqualTo(400));
            assertThat(uploadTo(adm, A, purpose, null, BOARD_A)).startsWith("orgs/" + A + "/boards/" + BOARD_A + "/" + purpose + "/");
        }
    }

    @Test
    void supervisorOfOtherBoardCannotUploadNorRead() {
        var sup1 = user("sup1", A, "SUPERVISOR");
        var sup2 = user("sup2", A, "SUPERVISOR");
        for (String purpose : List.of("expense-receipt", "announcement", "charge-act", "task-attachment")) {
            String key = uploadTo(sup1, A, purpose, null, BOARD_A);
            assertThat(get(sup1, key).getStatus()).as("sup1 lee %s de su board", purpose).isEqualTo(200);
            assertThatThrownBy(() -> get(sup2, key)).as("sup2 lee %s del board ajeno", purpose)
                    .isInstanceOf(FileAccessDeniedException.class);
            assertThatThrownBy(() -> uploadTo(sup2, A, purpose, null, BOARD_A)).as("sup2 sube %s al board ajeno", purpose)
                    .satisfies(e -> assertThat(status(e)).isEqualTo(403));
            // ADMINISTRADOR de la org conserva su alcance (S7-01); el OPERATIVO, en boards con tareas (S9-01)
            assertThat(get(user("adm", A, "ADMINISTRADOR"), key).getStatus()).isEqualTo(200);
            assertThat(get(user("op", A, "OPERATIVO"), key).getStatus()).isEqualTo(200);
        }
    }

    @Test
    void residentsReadOnlyBoardWideFilesOfTheirBoard() {
        var adm = user("adm", A, "ADMINISTRADOR");
        var res1 = user("res1", A, "CONDOMINO");   // vive en BOARD_A
        var res2 = user("res2", A, "CONDOMINO");   // sin unidad en BOARD_A
        for (String purpose : List.of("announcement", "charge-act")) {
            String key = uploadTo(adm, A, purpose, null, BOARD_A);
            assertThat(get(res1, key).getStatus()).as(purpose).isEqualTo(200);
            assertThatThrownBy(() -> get(res2, key)).as(purpose).isInstanceOf(FileAccessDeniedException.class);
            String other = uploadTo(adm, A, purpose, null, BOARD_A2);
            assertThatThrownBy(() -> get(res1, other)).as("res1 → %s de otro board", purpose).isInstanceOf(FileAccessDeniedException.class);
        }
        String expense = uploadTo(adm, A, "expense-receipt", null, BOARD_A);
        assertThatThrownBy(() -> get(res1, expense)).isInstanceOf(FileAccessDeniedException.class);
    }

    @Test
    void taskEvidenceOnlyForStaffOfTheBoardOrReporterAndAssignee() {
        String key = uploadTo(user("adm", A, "ADMINISTRADOR"), A, "task-attachment", null, BOARD_A);
        // sin tarea dueña (no se completó): un condómino no la lee
        assertThatThrownBy(() -> get(user("res1", A, "CONDOMINO"), key)).isInstanceOf(FileAccessDeniedException.class);
    }

    @Test
    void legacyKeysResolveTheBoardFromTheOwnerDocument() {
        String legacy = "orgs/" + A + "/announcement/0b7c1a52-3c1e-4b8a-9f5e-1a2b3c4d5e6f.pdf";
        objects.put(legacy, new HashMap<>(Map.of("org", A, "detected-type", "application/pdf")));
        // sin documento dueño: solo ADMINISTRADOR de la org
        assertThat(get(user("adm", A, "ADMINISTRADOR"), legacy).getStatus()).isEqualTo(200);
        assertThatThrownBy(() -> get(user("sup1", A, "SUPERVISOR"), legacy)).isInstanceOf(FileAccessDeniedException.class);
        assertThatThrownBy(() -> get(user("op", A, "OPERATIVO"), legacy)).isInstanceOf(FileAccessDeniedException.class);
        // con el comunicado dueño en BOARD_A: su supervisor sí, el de otro board no
        when(owners.resolve(FilePurpose.ANNOUNCEMENT, legacy))
                .thenReturn(Optional.of(new FileOwnerResolver.Owner(A, BOARD_A, null)));
        assertThat(get(user("sup1", A, "SUPERVISOR"), legacy).getStatus()).isEqualTo(200);
        assertThat(get(user("op", A, "OPERATIVO"), legacy).getStatus()).isEqualTo(200);
        assertThatThrownBy(() -> get(user("sup2", A, "SUPERVISOR"), legacy)).isInstanceOf(FileAccessDeniedException.class);
        // dueño en un board de OTRA org: no se usa (regla conservadora)
        when(owners.resolve(FilePurpose.ANNOUNCEMENT, legacy))
                .thenReturn(Optional.of(new FileOwnerResolver.Owner(B, BOARD_B, null)));
        assertThatThrownBy(() -> get(user("sup1", A, "SUPERVISOR"), legacy)).isInstanceOf(FileAccessDeniedException.class);
    }

    @Test
    void legacyTaskEvidenceFollowsTheTask() {
        String legacy = "orgs/" + A + "/task-attachment/0b7c1a52-3c1e-4b8a-9f5e-1a2b3c4d5e6f.png";
        objects.put(legacy, new HashMap<>(Map.of("org", A, "detected-type", "image/png")));
        when(owners.taskAttachment(legacy)).thenReturn(Optional.of(new FileOwnerResolver.Owner(A, BOARD_A2, "t1")));
        assertThat(get(user("sup2", A, "SUPERVISOR"), legacy).getStatus()).isEqualTo(200);
        assertThatThrownBy(() -> get(user("sup1", A, "SUPERVISOR"), legacy)).isInstanceOf(FileAccessDeniedException.class);
        assertThatThrownBy(() -> get(user("res1", A, "CONDOMINO"), legacy)).isInstanceOf(FileAccessDeniedException.class);
    }

    // ---------- S9-01 (ARQ-56 / ARQ-55) ----------

    @Test
    void operativoOnlyReadsFilesOfBoardsWithAssignedTasks() {
        var adm = user("adm", A, "ADMINISTRADOR");
        var op = user("op", A, "OPERATIVO");          // tarea asignada en BOARD_A
        var opNone = user("op-none", A, "OPERATIVO"); // sin tareas
        for (String purpose : List.of("expense-receipt", "announcement", "charge-act", "task-attachment")) {
            String inA = uploadTo(adm, A, purpose, null, BOARD_A);
            String inA2 = uploadTo(adm, A, purpose, null, BOARD_A2);
            assertThat(get(op, inA).getStatus()).as("op → %s de su board", purpose).isEqualTo(200);
            assertThatThrownBy(() -> get(op, inA2)).as("op → %s sin tareas", purpose)
                    .isInstanceOf(FileAccessDeniedException.class);
            assertThatThrownBy(() -> get(opNone, inA)).as("op-none → %s", purpose)
                    .isInstanceOf(FileAccessDeniedException.class);
            assertThat(get(adm, inA2).getStatus()).isEqualTo(200);
        }
        // comprobante de pago: board de la unidad (U1 está en BOARD_A)
        String receipt = uploadAs(adm, A, "payment-receipt", U1);
        assertThat(get(op, receipt).getStatus()).isEqualTo(200);
        assertThatThrownBy(() -> get(opNone, receipt)).isInstanceOf(FileAccessDeniedException.class);
    }

    @Test
    void operativoKeepsUploadingAndReadsItsOwnUploads() {
        var opNone = user("op-none", A, "OPERATIVO");
        String mine = uploadTo(opNone, A, "expense-receipt", null, BOARD_A2);   // subir no cambia
        assertThat(get(opNone, mine).getStatus()).isEqualTo(200);                // lo subió él
        assertThatThrownBy(() -> get(user("op-other", A, "OPERATIVO"), mine)).isInstanceOf(FileAccessDeniedException.class);
        assertThatThrownBy(() -> get(user("op-none", B, "OPERATIVO"), mine))     // mismo sub, otra org
                .isInstanceOf(FileAccessDeniedException.class);
    }

    @Test
    void retiredEvidenceIs404ExceptForAudit() {
        String key = uploadTo(user("sup1", A, "SUPERVISOR"), A, "task-attachment", null, BOARD_A);
        when(owners.isRetiredEvidence(key)).thenReturn(true);
        assertThatThrownBy(() -> get(user("op", A, "OPERATIVO"), key)).satisfies(e -> assertThat(status(e)).isEqualTo(404));
        assertThatThrownBy(() -> get(user("sup1", A, "SUPERVISOR"), key)).satisfies(e -> assertThat(status(e)).isEqualTo(404));
        assertThatThrownBy(() -> get(user("sup1", A, "SUPERVISOR"), key)).isNotInstanceOf(FileAccessDeniedException.class);
        assertThat(get(user("adm", A, "ADMINISTRADOR"), key).getStatus()).isEqualTo(200);
        // sin acceso sigue siendo 403 (no se revela que existe)
        assertThatThrownBy(() -> get(user("admB", B, "ADMINISTRADOR"), key)).satisfies(e -> assertThat(status(e)).isEqualTo(403));
        assertThatThrownBy(() -> get(user("sup2", A, "SUPERVISOR"), key)).satisfies(e -> assertThat(status(e)).isEqualTo(403));
    }
}
