package com.condos.board.evidence;

import com.condos.board.api.dto.AttachmentDto;
import com.condos.board.api.dto.TaskEventDto;
import com.condos.board.model.AttachmentDoc;
import com.condos.board.model.AttachmentPhase;
import com.condos.board.model.Task;
import com.condos.board.model.TaskEvent;
import com.condos.board.model.TaskStatus;
import com.condos.board.repository.TaskRepository;
import com.condos.board.security.JwtAuth;
import com.condos.board.users.UserNamesClient;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Instant;
import java.util.*;

/**
 * S8-01 (ARQ-53, BE-8.1..8.4): quitar o mover evidencias con borrado lógico auditado y bitácora.
 * <ul>
 *   <li>Autor (staff de la tarea) con la tarea abierta: quita sin motivo y cambia la fase (solo imágenes).</li>
 *   <li>ADMINISTRADOR / SUPERADMIN / SUPERVISOR de ese condominio (S7-01): retira cualquier evidencia en cualquier
 *       estado, con motivo obligatorio ({@link RemovalReason}).</li>
 *   <li>OPERATIVO no autor y condómino: nada.</li>
 * </ul>
 * El llamador ya validó con {@code @PreAuthorize} que la tarea es del board de la ruta y que el usuario la alcanza.
 */
@Service
public class EvidenceService {

    static final List<String> STAFF = List.of("ADMINISTRADOR", "SUPERVISOR", "OPERATIVO");
    static final Set<TaskStatus> CLOSED = EnumSet.of(TaskStatus.DONE, TaskStatus.CANCELED, TaskStatus.ARCHIVED);
    public static final String STAFF_FALLBACK_NAME = "Personal de la administración";

    private final MongoTemplate mongo;
    private final TaskRepository tasks;
    private final JwtAuth jwtAuth;
    private final UserNamesClient names;
    private final String publicApiBase;
    private final Clock clock;

    @org.springframework.beans.factory.annotation.Autowired
    public EvidenceService(MongoTemplate mongo, TaskRepository tasks, JwtAuth jwtAuth, UserNamesClient names,
                           @Value("${public.api.base}") String publicApiBase) {
        this(mongo, tasks, jwtAuth, names, publicApiBase, Clock.systemUTC());
    }

    EvidenceService(MongoTemplate mongo, TaskRepository tasks, JwtAuth jwtAuth, UserNamesClient names,
                    String publicApiBase, Clock clock) {
        this.mongo = mongo;
        this.tasks = tasks;
        this.jwtAuth = jwtAuth;
        this.names = names;
        this.publicApiBase = publicApiBase;
        this.clock = clock;
    }

    /** Contexto del usuario frente a UNA tarea (se calcula una vez por petición, en el hilo del controlador). */
    public record Ctx(String sub, boolean open, boolean manager, boolean staff) {}

    public Ctx context(Authentication auth, Task task) {
        boolean manager = jwtAuth.canManageTask(auth, task.getId());
        boolean staff = manager || jwtAuth.hasAccessToBoard(auth, task.getBoardId(), STAFF)
                || jwtAuth.isAssignedToTask(auth, task.getId());
        return new Ctx(auth != null ? auth.getName() : null, task.getStatus() == null || !CLOSED.contains(task.getStatus()),
                manager, staff);
    }

    public Ctx context(Authentication auth, String taskId) {
        return context(auth, task(taskId));
    }

    /** BE-8.3: permisos de una evidencia para el usuario del contexto. */
    public static AttachmentDto.Permissions permissions(Ctx c, AttachmentDoc doc) {
        boolean author = c.staff() && c.sub() != null && c.sub().equals(doc.getCreatedBy());
        if (author && c.open()) {
            return new AttachmentDto.Permissions(true, false, isImage(doc));
        }
        if (c.manager()) return new AttachmentDto.Permissions(true, true, false);
        return AttachmentDto.Permissions.NONE;
    }

    /** BE-8.1: retirar (borrado lógico) y registrar el evento. */
    public void remove(Authentication auth, String boardId, String taskId, String attachmentId, String rawReason) {
        Task task = task(taskId);
        AttachmentDoc doc = visibleAttachment(taskId, attachmentId);
        Ctx c = context(auth, task);
        var p = permissions(c, doc);
        if (!p.remove()) {
            boolean author = c.staff() && Objects.equals(c.sub(), doc.getCreatedBy());
            if (author && !c.open()) {
                throw new CodedException(HttpStatus.CONFLICT, "TASK_CLOSED",
                        "La tarea ya se cerró; pide a la administración que retire la evidencia");
            }
            throw new CodedException(HttpStatus.FORBIDDEN, "FORBIDDEN", "No puedes quitar esta evidencia");
        }
        String reason = p.reasonRequired() ? RemovalReason.validate(rawReason) : null;
        Instant now = clock.instant();
        doc.setRemovedAt(now);
        doc.setRemovedBy(c.sub());
        doc.setRemovalReason(reason);
        mongo.save(doc);
        mongo.insert(TaskEvent.builder().taskId(taskId).boardId(boardId).orgId(task.getOrgId())
                .type(TaskEvent.Type.EVIDENCE_REMOVED).at(now).actorId(c.sub()).attachmentId(doc.getId())
                .phase(doc.getPhase()).reason(reason).byAuthor(!p.reasonRequired()).build());
    }

    /** BE-8.2: cambiar la fase de una imagen (solo su autor, con la tarea abierta). Misma fase → sin evento. */
    public AttachmentDto changePhase(Authentication auth, String boardId, String taskId, String attachmentId,
                                     AttachmentPhase phase) {
        if (phase == null) {
            throw new CodedException(HttpStatus.BAD_REQUEST, "PHASE_INVALID", "La fase debe ser Antes o Después");
        }
        Task task = task(taskId);
        AttachmentDoc doc = visibleAttachment(taskId, attachmentId);
        Ctx c = context(auth, task);
        boolean author = c.staff() && Objects.equals(c.sub(), doc.getCreatedBy());
        if (!author) throw new CodedException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Solo quien subió la evidencia puede moverla");
        if (!c.open()) throw new CodedException(HttpStatus.CONFLICT, "TASK_CLOSED", "La tarea ya se cerró");
        if (!isImage(doc)) throw new CodedException(HttpStatus.BAD_REQUEST, "NOT_IMAGE", "Solo las fotos se pueden mover");
        if (phase != doc.getPhase()) {
            AttachmentPhase from = doc.getPhase();
            doc.setPhase(phase);
            mongo.save(doc);
            mongo.insert(TaskEvent.builder().taskId(taskId).boardId(boardId).orgId(task.getOrgId())
                    .type(TaskEvent.Type.EVIDENCE_PHASE_CHANGED).at(clock.instant()).actorId(c.sub())
                    .attachmentId(doc.getId()).phase(phase).fromPhase(from).toPhase(phase).byAuthor(true).build());
        }
        return toDto(doc, permissions(c, doc));
    }

    /** BE-8.4: bitácora de la tarea, en orden cronológico, con el nombre del actor (respaldo sin id ni correo). */
    public List<TaskEventDto> events(String taskId) {
        Task task = task(taskId);
        var q = Query.query(Criteria.where("taskId").is(taskId)).with(Sort.by(Sort.Direction.ASC, "at")).limit(500);
        List<TaskEvent> list = mongo.find(q, TaskEvent.class);
        Map<String, String> byId = names.names(task.getOrgId(), list.stream().map(TaskEvent::getActorId).toList());
        return list.stream().map(e -> new TaskEventDto(e.getId(), e.getType(), e.getAt(), e.getActorId(),
                byId.getOrDefault(e.getActorId(), STAFF_FALLBACK_NAME), e.getAttachmentId(), e.getPhase(),
                e.getFromPhase(), e.getToPhase(), e.getReason(), e.isByAuthor())).toList();
    }

    public AttachmentDto toDto(AttachmentDoc doc, AttachmentDto.Permissions p) {
        return new AttachmentDto(doc.getId(), doc.getKey(), doc.getContentType(), doc.getSize(),
                "%s/condos/api/files/%s".formatted(publicApiBase, doc.getKey()),
                doc.getCreatedAt(), doc.getCreatedBy(), doc.getPhase(), p);
    }

    private Task task(String taskId) {
        return tasks.findById(taskId).orElseThrow(() ->
                new CodedException(HttpStatus.NOT_FOUND, "NOT_FOUND", "La tarea no existe"));
    }

    /** La evidencia existe, es de ESTA tarea y no está retirada (retirar dos veces → 404). */
    private AttachmentDoc visibleAttachment(String taskId, String attachmentId) {
        AttachmentDoc doc = attachmentId == null ? null : mongo.findById(attachmentId, AttachmentDoc.class);
        if (doc == null || !Objects.equals(taskId, doc.getTaskId()) || doc.getRemovedAt() != null) {
            throw new CodedException(HttpStatus.NOT_FOUND, "NOT_FOUND", "La evidencia no existe");
        }
        return doc;
    }

    static boolean isImage(AttachmentDoc doc) {
        return doc.getContentType() != null && doc.getContentType().startsWith("image/");
    }
}
