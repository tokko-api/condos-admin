package com.condos.board.api.dto;

import com.condos.board.model.AttachmentPhase;
import com.condos.board.model.TaskEvent;

import java.time.Instant;

/** S8-01 (BE-8.4): evento de la bitácora de la tarea con el nombre del actor resuelto en user-api (BE-8.7). */
public record TaskEventDto(String id, TaskEvent.Type type, Instant at, String actorId, String actorName,
                           String attachmentId, AttachmentPhase phase, AttachmentPhase fromPhase,
                           AttachmentPhase toPhase, String reason, boolean byAuthor) {}
