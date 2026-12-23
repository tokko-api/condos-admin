package com.condos.board.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.index.Indexed;
import org.springframework.data.mongodb.core.mapping.Document;

import java.time.Instant;

/** S8-01 (BE-8.4): bitácora de movimientos de una tarea (evidencia; S10-04: asignación). Solo se agrega, nunca se edita. */
@Document("task_events")
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class TaskEvent {

    public enum Type {
        EVIDENCE_REMOVED, EVIDENCE_PHASE_CHANGED,
        /** S10-04 (ARQ-48): cambió el supervisor del board y la tarea abierta asignada al anterior quedó sin asignar. */
        ASSIGNEE_CLEARED
    }

    @Id
    String id;
    @Indexed
    String taskId;
    String boardId;
    String orgId;
    Type type;
    Instant at;
    String actorId;          // sub del JWT
    String attachmentId;
    AttachmentPhase phase;   // fase de la evidencia al momento del evento (null = otros)
    AttachmentPhase fromPhase;
    AttachmentPhase toPhase;
    String reason;           // solo EVIDENCE_REMOVED con motivo
    boolean byAuthor;        // la retiró su autor (sin motivo)
}
