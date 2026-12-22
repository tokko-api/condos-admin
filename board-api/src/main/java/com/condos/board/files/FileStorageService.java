package com.condos.board.files;

import com.condos.board.repository.BoardRepository;
import com.condos.board.repository.UnitRepository;
import com.condos.board.security.JwtAuth;
import io.minio.GetObjectArgs;
import io.minio.MinioClient;
import io.minio.PutObjectArgs;
import io.minio.StatObjectArgs;
import io.minio.StatObjectResponse;
import io.minio.errors.ErrorResponseException;
import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * S2-04 (SEC-04): almacenamiento de archivos aislado por organización. Todo pasa por el backend
 * (sin presign). Cliente S3-compatible (MinIO en dev/CI, DigitalOcean Spaces en prod).
 * <p>
 * Autorización desde la KEY (nunca desde parámetros del GET):
 * <pre>
 * purpose           | subir                                   | leer
 * payment-receipt   | staff (ADMIN/SUP/OP) o residente unidad | staff o residente de la unidad de la key
 * expense-receipt   | ADMIN/SUP/OP                            | ADMIN/SUP/OP
 * announcement,
 * charge-act        | ADMIN/SUP                               | cualquier miembro de la org
 * task-attachment   | cualquier miembro de la org             | cualquier miembro de la org
 * key legada        | —                                       | solo SUPERADMIN
 * </pre>
 * S8-02 (ARQ-50): los archivos de un condominio ({@code expense-receipt, announcement, task-attachment,
 * charge-act}) se suben con {@code boardId} obligatorio y la key lleva {@code boards/{boardId}/}. La lectura se
 * autoriza contra ESE board con el alcance de S7-01 (SUPERVISOR solo en sus condominios):
 * <pre>
 * purpose           | subir (board del request)                  | leer (board de la key o del documento dueño)
 * expense-receipt   | staff del board                            | staff del board
 * announcement      | staff del board (igual que crear el aviso) | staff del board o residente del board
 * charge-act        | ADMIN/SUP del board                        | staff del board o residente del board
 * task-attachment   | staff del board o residente del board      | staff del board, o reportero/asignado de la tarea
 * </pre>
 * Keys sin board (anteriores a S8-02): el board se resuelve por el documento dueño ({@link FileOwnerResolver});
 * si no hay dueño único, solo ADMINISTRADOR de la org (y SUPERADMIN).
 * SUPERADMIN (plataforma) puede leer y subir en cualquier org, igual que en el resto de board-api.
 * <p>
 * S9-01 (ARQ-56): al LEER, "staff del board" para un OPERATIVO significa tener al menos una tarea asignada (no
 * archivada) en ese condominio ({@link JwtAuth#hasFileAccessOnBoard}); lo mismo para comprobantes de pago (board de
 * la unidad). Sus propias subidas siguen funcionando: subir no cambia y puede leer un objeto cuyo metadato
 * {@code uploaded-by} (escrito por el servidor) es su {@code sub}.
 * S9-01 (ARQ-55): una evidencia retirada (S8-01) devuelve 404 a todos salvo ADMINISTRADOR de la org y SUPERADMIN.
 */
@Slf4j
@Service
public class FileStorageService {

    public static final long MAX_BYTES = 10L * 1024 * 1024; // 10 MiB

    static final Set<String> STAFF = Set.of("ADMINISTRADOR", "SUPERVISOR", "OPERATIVO");
    static final Set<String> MANAGERS = Set.of("ADMINISTRADOR", "SUPERVISOR");
    static final Set<String> MEMBERS = Set.of("ADMINISTRADOR", "SUPERVISOR", "OPERATIVO", "CONDOMINO");

    /** Keys legadas que solo SUPERADMIN puede leer: conservadora y sin traversal. */
    private static final Pattern LEGACY = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._-]*(/[A-Za-z0-9][A-Za-z0-9._-]*)*$");

    static final String META_ORIGINAL_NAME = "original-name";
    static final String META_UPLOADED_BY = "uploaded-by";
    static final String META_DETECTED_TYPE = "detected-type";
    static final String META_ORG = "org";

    public record UploadResult(String key, String fileName, String contentType, long size) {}

    private final MinioClient storage;
    private final JwtAuth jwtAuth;
    private final UnitRepository units;
    private final BoardRepository boards;
    private final FileOwnerResolver owners;
    private final String bucket;

    public FileStorageService(MinioClient storage, JwtAuth jwtAuth, UnitRepository units, BoardRepository boards,
                              FileOwnerResolver owners, @Value("${minio.bucket}") String bucket) {
        this.storage = storage;
        this.jwtAuth = jwtAuth;
        this.units = units;
        this.boards = boards;
        this.owners = owners;
        this.bucket = bucket;
    }

    /** S8-02: propósitos que pertenecen a un condominio (key con board, boardId obligatorio al subir). */
    static boolean boardScoped(FilePurpose p) {
        return p != FilePurpose.PAYMENT_RECEIPT;
    }

    // ===================== Subida =====================

    public UploadResult upload(Authentication auth, String orgId, String purposeWire, String unitId, String boardId,
                               MultipartFile file) {
        if (!FileKey.isObjectId(orgId)) throw bad("orgId inválido");
        FilePurpose purpose = FilePurpose.fromWire(purposeWire).orElseThrow(() -> bad("purpose inválido"));
        if (purpose == FilePurpose.PAYMENT_RECEIPT && !FileKey.isObjectId(unitId)) throw bad("unitId inválido");
        if (boardId != null && !boardId.isBlank() && !FileKey.isObjectId(boardId)) throw bad("boardId inválido");
        if (boardScoped(purpose) && (boardId == null || boardId.isBlank())) throw bad("boardId requerido"); // S8-02

        // 1) autorización (el orgId del request es solo un selector; se valida contra el JWT)
        if (!canUpload(auth, orgId, purpose, unitId, boardId)) throw new FileAccessDeniedException();

        // 2) tamaño y tipo real (antes de escribir nada)
        if (file == null || file.isEmpty()) throw bad("Archivo vacío");
        if (file.getSize() > MAX_BYTES) throw tooLarge();
        byte[] data;
        try (InputStream in = file.getInputStream()) {
            data = in.readNBytes((int) MAX_BYTES + 1);
        } catch (IOException ex) {
            log.error("Unhandled exception", ex);
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "Error al leer el archivo");
        }
        if (data.length > MAX_BYTES) throw tooLarge();
        FileTypeSniffer.DetectedType type = FileTypeSniffer.detect(data)
                .orElseThrow(() -> bad("Tipo de archivo no permitido (PDF, PNG, JPEG, WEBP o DOCX)"));

        // 3) key generada por el servidor + metadatos
        FileKey key = FileKey.generate(orgId, purpose, unitId, boardScoped(purpose) ? boardId : null, type.ext());
        String fileName = sanitizeFileName(file.getOriginalFilename(), type.ext());
        Map<String, String> meta = new HashMap<>();
        meta.put(META_ORIGINAL_NAME, URLEncoder.encode(fileName, StandardCharsets.UTF_8));
        meta.put(META_UPLOADED_BY, auth != null ? String.valueOf(auth.getName()) : "unknown");
        meta.put(META_DETECTED_TYPE, type.mime());
        meta.put(META_ORG, orgId);
        try {
            storage.putObject(PutObjectArgs.builder()
                    .bucket(bucket).object(key.value())
                    .contentType(type.mime())
                    .userMetadata(meta)
                    .stream(new ByteArrayInputStream(data), data.length, -1) // tamaño conocido
                    .build());
        } catch (Exception ex) {
            log.error("Unhandled exception", ex);
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "No se pudo guardar el archivo");
        }
        return new UploadResult(key.value(), fileName, type.mime(), data.length);
    }

    boolean canUpload(Authentication auth, String orgId, FilePurpose purpose, String unitId, String boardId) {
        com.condos.board.model.Board board = null;
        if (boardId != null && !boardId.isBlank()) {
            board = boards.findById(boardId).orElse(null);
            if (board == null || !orgId.equals(board.orgId)) return false;
        }
        if (jwtAuth.isSuperadmin(auth)) {
            return purpose != FilePurpose.PAYMENT_RECEIPT || unitBelongsToOrg(unitId, orgId);
        }
        // S2-10: el orgId del request solo es un selector; sin asignación en esa org no se sube nada.
        if (!isMemberOfOrg(auth, orgId)) return false;
        if (purpose == FilePurpose.PAYMENT_RECEIPT) {
            return unitBelongsToOrg(unitId, orgId)
                    && (staffOfUnitBoard(auth, unitId, orgId) || jwtAuth.isResidentOfUnit(auth, unitId)); // S7-01 + S9-06
        }
        if (board == null) return false; // S8-02: los demás propósitos siempre son de un condominio
        return switch (purpose) {
            // S9-06 (decisión de Jorge, 2026-12-22): el OPERATIVO solo SUBE a condominios donde tiene tareas
            // asignadas, igual que al leer (hasFileAccessOnBoard); ADMINISTRADOR/SUPERVISOR sin cambios.
            case EXPENSE_RECEIPT, ANNOUNCEMENT -> jwtAuth.hasFileAccessOnBoard(auth, board);
            case CHARGE_ACT -> jwtAuth.hasRoleOnBoard(auth, board, MANAGERS);
            case TASK_ATTACHMENT -> jwtAuth.hasFileAccessOnBoard(auth, board) || jwtAuth.isResidentOfBoard(auth, board.id);
            case PAYMENT_RECEIPT -> false;
        };
    }

    // ===================== Lectura =====================

    /** Resultado de autorizar una lectura antes de tocar el almacenamiento. */
    enum ReadAccess { ALLOWED, IF_OWN_UPLOAD, DENIED }

    /**
     * Valida formato y permisos de una key; lanza 400 o el 403 uniforme. {@code IF_OWN_UPLOAD}: solo si el objeto
     * lo subió quien pregunta (S9-01, OPERATIVO fuera de sus condominios con tareas); lo resuelve {@link #download}.
     */
    ReadAccess authorizeRead(Authentication auth, String rawKey) {
        if (rawKey == null || rawKey.isEmpty() || rawKey.length() > FileKey.MAX_LENGTH) throw bad("Key inválida");
        if (!rawKey.startsWith(FileKey.PREFIX)) {
            // key legada: solo SUPERADMIN (en prod no hay legados, D3)
            if (!LEGACY.matcher(rawKey).matches() || rawKey.contains("..")) throw bad("Key inválida");
            if (!jwtAuth.isSuperadmin(auth)) throw new FileAccessDeniedException();
            return ReadAccess.ALLOWED;
        }
        FileKey key = FileKey.parse(rawKey).orElseThrow(() -> bad("Key inválida"));
        if (canRead(auth, key)) return ReadAccess.ALLOWED;
        // S9-01: un OPERATIVO de la org de la key aún puede leer lo que él mismo subió.
        if (jwtAuth.hasRoleInOrg(auth, key.orgId(), java.util.List.of("OPERATIVO"))) return ReadAccess.IF_OWN_UPLOAD;
        throw new FileAccessDeniedException();
    }

    boolean canRead(Authentication auth, FileKey key) {
        if (jwtAuth.isSuperadmin(auth)) return true;
        String org = key.orgId();
        // S2-10: autorización por PREFIJO de key para TODOS los propósitos: sin una asignación en la org
        // de la key (orgs/{orgId}/...) no se lee nada, antes de evaluar la regla del propósito.
        if (!isMemberOfOrg(auth, org)) return false;
        if (key.purpose() == FilePurpose.PAYMENT_RECEIPT) {
            return unitBelongsToOrg(key.unitId(), org)
                    && (staffOfUnitBoard(auth, key.unitId(), org) || jwtAuth.isResidentOfUnit(auth, key.unitId())); // S7-01 + S9-01
        }
        // S8-02: board de la key o, si es legada, del documento dueño.
        String rawKey = key.value();
        String boardId = key.boardId();
        String taskId = null;
        if (key.purpose() == FilePurpose.TASK_ATTACHMENT) {
            var owner = owners.taskAttachment(rawKey).orElse(null);
            if (owner != null && (boardId == null || boardId.equals(owner.boardId()))) {
                boardId = owner.boardId();
                taskId = owner.taskId();
            }
        } else if (boardId == null) {
            boardId = owners.resolve(key.purpose(), rawKey).map(FileOwnerResolver.Owner::boardId).orElse(null);
        }
        var board = boardId == null ? null : boards.findById(boardId).orElse(null);
        if (board == null || !org.equals(board.orgId)) {
            // Sin condominio resoluble: solo quien administra toda la org.
            return jwtAuth.hasRoleInOrg(auth, org, java.util.List.of("ADMINISTRADOR"));
        }
        // S7-01: SUPERVISOR solo en sus condominios; S9-01: OPERATIVO solo donde tiene tareas asignadas.
        if (jwtAuth.hasFileAccessOnBoard(auth, board)) return true;
        return switch (key.purpose()) {
            case ANNOUNCEMENT, CHARGE_ACT -> jwtAuth.isResidentOfBoard(auth, board.id);
            case TASK_ATTACHMENT -> taskId != null
                    && (jwtAuth.isReporterOfTask(auth, taskId) || jwtAuth.isAssignedToTask(auth, taskId));
            default -> false;
        };
    }

    /**
     * S9-01: staff con acceso a archivos del board de la unidad (comprobantes de pago). Unidad sin board resoluble:
     * solo ADMINISTRADOR de la org (fail-closed).
     */
    private boolean staffOfUnitBoard(Authentication auth, String unitId, String org) {
        if (!jwtAuth.hasAccessToUnit(auth, unitId, STAFF)) return false;
        var unit = units.findById(unitId).orElse(null);
        var board = unit == null || unit.getBoardId() == null ? null : boards.findById(unit.getBoardId()).orElse(null);
        if (board == null || !org.equals(board.orgId)) {
            return jwtAuth.hasRoleInOrg(auth, org, java.util.List.of("ADMINISTRADOR"));
        }
        return jwtAuth.hasFileAccessOnBoard(auth, board);
    }

    /** Descarga con cabeceras seguras. Objeto inexistente → el mismo 403 que una org ajena. */
    public void download(Authentication auth, String rawKey, HttpServletResponse resp) {
        ReadAccess access = authorizeRead(auth, rawKey);
        StatObjectResponse stat;
        try {
            stat = storage.statObject(StatObjectArgs.builder().bucket(bucket).object(rawKey).build());
        } catch (ErrorResponseException ex) {
            String code = ex.errorResponse() != null ? ex.errorResponse().code() : "";
            if ("NoSuchKey".equals(code) || "NoSuchObject".equals(code) || "NotFound".equals(code)) {
                throw new FileAccessDeniedException();
            }
            log.error("Unhandled exception", ex);
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "No se pudo leer el archivo");
        } catch (Exception ex) {
            log.error("Unhandled exception", ex);
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "No se pudo leer el archivo");
        }

        Map<String, String> meta = lower(stat.userMetadata());
        // Para keys orgs/: el org grabado por el servidor debe coincidir con el de la key.
        if (rawKey.startsWith(FileKey.PREFIX) && meta.containsKey(META_ORG)
                && !rawKey.startsWith(FileKey.PREFIX + meta.get(META_ORG) + "/")) {
            throw new FileAccessDeniedException();
        }
        // S9-01 (ARQ-56): fuera de sus condominios con tareas, el OPERATIVO solo lee lo que él subió.
        if (access == ReadAccess.IF_OWN_UPLOAD
                && (auth == null || auth.getName() == null || !auth.getName().equals(meta.get(META_UPLOADED_BY)))) {
            throw new FileAccessDeniedException();
        }
        // S9-01 (ARQ-55): evidencia retirada → 404 salvo auditoría (ADMINISTRADOR de la org o SUPERADMIN).
        if (rawKey.startsWith(FileKey.PREFIX) && FileKey.parse(rawKey).map(FileKey::purpose)
                .filter(p -> p == FilePurpose.TASK_ATTACHMENT).isPresent()
                && owners.isRetiredEvidence(rawKey) && !canAudit(auth, rawKey)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "El archivo ya no está disponible");
        }
        String contentType = detectedTypeOf(meta, rawKey);
        String fileName = meta.containsKey(META_ORIGINAL_NAME)
                ? sanitizeFileName(URLDecoder.decode(meta.get(META_ORIGINAL_NAME), StandardCharsets.UTF_8), null)
                : sanitizeFileName(rawKey.substring(rawKey.lastIndexOf('/') + 1), null);

        resp.setStatus(HttpServletResponse.SC_OK);
        resp.setContentType(contentType);
        if (stat.size() > 0) resp.setContentLengthLong(stat.size());
        resp.setHeader("Content-Disposition", "attachment; filename*=UTF-8''"
                + URLEncoder.encode(fileName, StandardCharsets.UTF_8).replace("+", "%20"));
        resp.setHeader("X-Content-Type-Options", "nosniff");
        resp.setHeader("Cache-Control", "private, no-store");
        resp.setHeader("Content-Security-Policy", "default-src 'none'; sandbox");

        try (InputStream in = storage.getObject(GetObjectArgs.builder().bucket(bucket).object(rawKey).build())) {
            in.transferTo(resp.getOutputStream());
            resp.getOutputStream().flush();
        } catch (Exception ex) {
            log.error("Unhandled exception", ex);
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "No se pudo leer el archivo");
        }
    }

    /**
     * S2-04: {@code complete} de adjuntos de tarea solo acepta keys emitidas por este servidor para
     * {@code task-attachment} en la org del board. Devuelve los metadatos REALES del objeto.
     */
    public StoredObject requireTaskAttachment(String rawKey, String boardOrgId, String boardId) {
        requireBoardFile(rawKey, FilePurpose.TASK_ATTACHMENT, boardOrgId, boardId);
        try {
            var stat = storage.statObject(StatObjectArgs.builder().bucket(bucket).object(rawKey).build());
            Map<String, String> meta = lower(stat.userMetadata());
            if (!boardOrgId.equals(meta.get(META_ORG))) throw bad("La key no corresponde a un adjunto de esta organización");
            return new StoredObject(rawKey, detectedTypeOf(meta, rawKey), stat.size());
        } catch (ResponseStatusException ex) {
            throw ex;
        } catch (ErrorResponseException ex) {
            throw bad("El archivo no existe");
        } catch (Exception ex) {
            log.error("Unhandled exception", ex);
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "No se pudo leer el archivo");
        }
    }

    public record StoredObject(String key, String contentType, long size) {}

    /**
     * S8-02: un recurso NUEVO de un condominio solo acepta keys emitidas para ese propósito, esa org y ESE board
     * ({@code orgs/{org}/boards/{board}/{purpose}/...}). Así una key legada o de otro condominio no se puede
     * "adoptar" para heredar su lectura. null/vacío = sin archivo (lo decide el llamador).
     */
    public static void requireBoardFile(String rawKey, FilePurpose purpose, String orgId, String boardId) {
        FileKey key = FileKey.parse(rawKey).orElseThrow(() -> bad("Key inválida"));
        if (key.purpose() != purpose || !key.orgId().equals(orgId) || boardId == null
                || !boardId.equals(key.boardId())) {
            throw bad("El archivo no corresponde a este condominio");
        }
    }

    // ===================== utilidades =====================

    /** ARQ-55: quien puede seguir viendo una evidencia retirada (auditoría). */
    private boolean canAudit(Authentication auth, String rawKey) {
        if (jwtAuth.isSuperadmin(auth)) return true;
        return FileKey.parse(rawKey)
                .map(k -> jwtAuth.hasRoleInOrg(auth, k.orgId(), java.util.List.of("ADMINISTRADOR")))
                .orElse(false);
    }

    private boolean isMemberOfOrg(Authentication auth, String orgId) {
        return jwtAuth.hasRoleInOrg(auth, orgId, MEMBERS);
    }

    private boolean unitBelongsToOrg(String unitId, String orgId) {
        if (!FileKey.isObjectId(unitId)) return false;
        return units.findById(unitId).map(u -> orgId.equals(u.getOrgId())).orElse(false);
    }

    private static String detectedTypeOf(Map<String, String> meta, String key) {
        String t = meta.get(META_DETECTED_TYPE);
        if (t != null && Set.of(FileTypeSniffer.PDF.mime(), FileTypeSniffer.PNG.mime(), FileTypeSniffer.JPEG.mime(),
                FileTypeSniffer.WEBP.mime(), FileTypeSniffer.DOCX.mime()).contains(t)) {
            return t;
        }
        return "application/octet-stream"; // legados o sin metadato: nunca el content-type del cliente
    }

    private static Map<String, String> lower(Map<String, String> in) {
        Map<String, String> out = new HashMap<>();
        if (in != null) in.forEach((k, v) -> out.put(k.toLowerCase(java.util.Locale.ROOT), v));
        return out;
    }

    /** Nombre original saneado (sin rutas ni caracteres de control, máx. 255) — solo metadato, nunca la key. */
    static String sanitizeFileName(String original, String ext) {
        String name = original == null ? "" : original;
        int slash = Math.max(name.lastIndexOf('/'), name.lastIndexOf('\\'));
        if (slash >= 0) name = name.substring(slash + 1);
        StringBuilder sb = new StringBuilder();
        name.codePoints().forEach(cp -> {
            if (!Character.isISOControl(cp) && cp != '"' && cp != '/' && cp != '\\'
                    && Character.getType(cp) != Character.FORMAT) {
                sb.appendCodePoint(cp);
            }
        });
        name = sb.toString().trim().replaceAll("^\\.+", "");
        if (name.isBlank()) name = "archivo" + (ext != null ? "." + ext : "");
        if (name.length() > 255) name = name.substring(0, 255);
        return name;
    }

    private static ResponseStatusException bad(String msg) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, msg);
    }

    private static ResponseStatusException tooLarge() {
        return new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE, "El archivo excede 10 MB");
    }
}
