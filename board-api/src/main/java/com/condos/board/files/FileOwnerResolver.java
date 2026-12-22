package com.condos.board.files;

import org.bson.Document;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * S8-02 (ARQ-50): para keys LEGADAS (sin {@code boards/{boardId}} en el prefijo) resuelve el condominio por el
 * documento dueño de la key. Solo lectura y solo los campos necesarios.
 * <pre>
 * task-attachment  → attachments.key            → tasks.boardId (y el taskId para reportero/asignado)
 * announcement     → announcements.attachmentFileId → boardId
 * expense-receipt,
 * charge-act       → sin resolver: sus documentos son de billing-api y board-api NO tiene permiso de leer esas
 *                    colecciones (S5-04, mínimo privilegio). Quedan con la regla conservadora (solo ADMINISTRADOR).
 * </pre>
 * Si la key aparece en documentos de MÁS de un board (no debería: desde S8-02 los recursos nuevos exigen keys con
 * board) no se resuelve: el llamador aplica la regla conservadora.
 */
@Component
public class FileOwnerResolver {

    /** Dueño resuelto: board del recurso y, para evidencias, la tarea. */
    public record Owner(String orgId, String boardId, String taskId) {}

    private final MongoTemplate mongo;

    public FileOwnerResolver(MongoTemplate mongo) {
        this.mongo = mongo;
    }

    public Optional<Owner> resolve(FilePurpose purpose, String key) {
        return switch (purpose) {
            case TASK_ATTACHMENT -> taskAttachment(key);
            case ANNOUNCEMENT -> single("announcements", "attachmentFileId", key);
            // S5-04: board-api no lee colecciones de billing → regla conservadora en FileStorageService.
            case EXPENSE_RECEIPT, CHARGE_ACT -> Optional.empty();
            case PAYMENT_RECEIPT -> Optional.empty(); // se autoriza por la unidad de la key
        };
    }

    /** Tarea dueña de una evidencia (también para keys con board: reportero/asignado). */
    public Optional<Owner> taskAttachment(String key) {
        Query q = Query.query(Criteria.where("key").is(key));
        q.fields().include("taskId");
        List<Document> atts = mongo.find(q, Document.class, "attachments");
        var taskIds = atts.stream().map(d -> d.getString("taskId")).filter(Objects::nonNull).distinct().toList();
        if (taskIds.size() != 1) return Optional.empty();
        Query tq = Query.query(Criteria.where("_id").is(toId(taskIds.get(0))));
        tq.fields().include("boardId").include("orgId");
        Document task = mongo.findOne(tq, Document.class, "tasks");
        if (task == null || task.getString("boardId") == null) return Optional.empty();
        return Optional.of(new Owner(task.getString("orgId"), task.getString("boardId"), taskIds.get(0)));
    }

    /**
     * S9-01 (ARQ-55): la key es de una evidencia retirada (S8-01) si TODOS los adjuntos con esa key tienen
     * {@code removedAt} (al menos uno). Una key sin documento dueño no se considera retirada.
     */
    public boolean isRetiredEvidence(String key) {
        Query q = Query.query(Criteria.where("key").is(key));
        q.fields().include("removedAt");
        List<Document> atts = mongo.find(q, Document.class, "attachments");
        return !atts.isEmpty() && atts.stream().allMatch(d -> d.get("removedAt") != null);
    }

    private Optional<Owner> single(String collection, String field, String key) {
        Query q = Query.query(Criteria.where(field).is(key));
        q.fields().include("boardId").include("orgId");
        List<Document> docs = mongo.find(q, Document.class, collection);
        var boards = docs.stream().map(d -> d.getString("boardId")).filter(Objects::nonNull).distinct().toList();
        if (boards.size() != 1) return Optional.empty();
        String org = docs.stream().map(d -> d.getString("orgId")).filter(Objects::nonNull).findFirst().orElse(null);
        return Optional.of(new Owner(org, boards.get(0), null));
    }

    /** Los _id de Mongo son ObjectId; si el valor no lo es se busca tal cual. */
    private static Object toId(String id) {
        return org.bson.types.ObjectId.isValid(id) ? new org.bson.types.ObjectId(id) : id;
    }
}
