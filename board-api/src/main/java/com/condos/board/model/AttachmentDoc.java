package com.condos.board.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.mapping.Document;

import java.time.Instant;

@Document("attachments")
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class AttachmentDoc {
    @Id
    String id;
    String taskId;
    String key;               // boards/{boardId}/tasks/{taskId}/{uuid}.jpg
    String contentType;
    Long size;
    Instant createdAt;
    String createdBy;
    AttachmentPhase phase;   // S7 BE-2: BEFORE | AFTER | null (otros)

    // S8-01 (BE-8.3): borrado lógico auditado. El objeto en MinIO se conserva; el listado excluye las retiradas.
    Instant removedAt;
    String removedBy;        // sub del JWT de quien la retiró
    String removalReason;    // texto plano 3–300 (null si la quitó su autor con la tarea abierta)
}