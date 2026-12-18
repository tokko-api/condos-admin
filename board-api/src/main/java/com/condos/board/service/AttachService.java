package com.condos.board.service;

import com.condos.board.api.dto.AttachmentDto;
import com.condos.board.api.dto.CompleteUploadDto;
import com.condos.board.api.dto.CreateCommentDto;
import com.condos.board.api.dto.TaskCommentDto;
import com.condos.board.api.model.TaskCommentDoc;
import com.condos.board.model.AttachmentDoc;
import com.condos.board.repository.AttachmentRepo;
import com.condos.board.repository.TaskCommentRepo;
import com.condos.board.files.FileStorageService;
import com.condos.board.repository.BoardRepository;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Instant;

@Service
@RequiredArgsConstructor
public class AttachService {

    // S2-04: valida que la key de un adjunto la haya emitido el servidor para task-attachment en la org.
    private final FileStorageService files;

    private final BoardRepository boards;
    private final AttachmentRepo attachmentRepo;
    private final TaskCommentRepo commentRepo;

    /**
     * Base pública de la API, por ejemplo:
     *   public.api.base = http://206.189.69.68
     *
     * SIN el path /condos/api. Ese se agrega aquí.
     */
    @Value("${public.api.base}")
    private String publicApiBase;

    // ========= 1) COMENTARIOS =========

    public Mono<TaskCommentDto> addComment(String taskId, String authorId, String text) {
        TaskCommentDoc doc = TaskCommentDoc.builder()
                .taskId(taskId)
                .authorId(authorId)
                .text(text)
                .createdAt(Instant.now())
                .build();

        return commentRepo.save(doc)
                .map(saved -> TaskCommentDto.builder()
                        .id(saved.getId())
                        .taskId(saved.getTaskId())
                        .authorId(saved.getAuthorId())
                        .text(saved.getText())
                        .createdAt(saved.getCreatedAt() != null ? saved.getCreatedAt().toEpochMilli() : null)
                        .build());
    }

    public Flux<TaskCommentDto> listComments(String taskId, int page, int size) {
        var pageable = PageRequest.of(page, size, Sort.by(Sort.Direction.ASC, "createdAt"));
        return commentRepo.findByTaskIdOrderByCreatedAtAsc(taskId, pageable)
                .map(doc -> TaskCommentDto.builder()
                        .id(doc.getId())
                        .taskId(doc.getTaskId())
                        .authorId(doc.getAuthorId())
                        .text(doc.getText())
                        .createdAt(doc.getCreatedAt() != null ? doc.getCreatedAt().toEpochMilli() : null)
                        .build());
    }

    // ========= 2) ARCHIVOS =========

    /**
     * Marca en Mongo que la subida terminó y devuelve el DTO
     * con la URL pública de lectura, que también es SIEMPRE
     * vía la API:
     *
     *   GET {publicApiBase}/condos/api/files/{key}
     */
    public Mono<AttachmentDto> complete(String boardId, String taskId, CompleteUploadDto req, String user) {
        // S2-04: solo keys emitidas por POST /condos/api/files (purpose=task-attachment) en la org del board.
        // contentType y size se toman del objeto guardado (detectados por el servidor), no del cliente.
        var board = boards.findById(boardId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "board not found"));
        var stored = files.requireTaskAttachment(req.key(), board.orgId, boardId);
        var doc = AttachmentDoc.builder()
                .taskId(taskId)
                .key(stored.key())
                .contentType(stored.contentType())
                .size(stored.size())
                .createdAt(Instant.now())
                .createdBy(user)
                .phase(req.phase())
                .build();

        return attachmentRepo.save(doc)
                .map(saved -> {
                    String readUrl = "%s/condos/api/files/%s".formatted(publicApiBase, saved.getKey());
                    return toDto(saved, readUrl);
                });
    }

    /** S8-01: complete con los permisos del autor (la evidencia recién subida ya muestra su menú). */
    public Mono<AttachmentDto> complete(String boardId, String taskId, CompleteUploadDto req, String user,
                                        com.condos.board.evidence.EvidenceService.Ctx ctx) {
        return complete(boardId, taskId, req, user).map(dto -> {
            var doc = AttachmentDoc.builder().createdBy(dto.createdBy()).contentType(dto.contentType()).build();
            return new AttachmentDto(dto.id(), dto.key(), dto.contentType(), dto.size(), dto.url(), dto.createdAt(),
                    dto.createdBy(), dto.phase(), com.condos.board.evidence.EvidenceService.permissions(ctx, doc));
        });
    }

    /**
     * Lista adjuntos de una tarea, devolviendo siempre URLs de lectura
     * vía la API (mismo formato que complete()).
     */
    public Flux<AttachmentDto> listAttachments(String taskId, int page, int size) {
        return listAttachments(taskId, page, size, null);
    }

    /**
     * S8-01 (BE-8.3): sin las retiradas y con los permisos del usuario. El contexto se calcula ANTES (en el hilo del
     * controlador) para no bloquear dentro del flujo reactivo.
     */
    public Flux<AttachmentDto> listAttachments(String taskId, int page, int size,
                                               com.condos.board.evidence.EvidenceService.Ctx ctx) {
        var pageable = PageRequest.of(page, size, Sort.by(Sort.Direction.DESC, "createdAt"));
        return attachmentRepo.findByTaskIdAndRemovedAtIsNull(taskId, pageable)
                .map(doc -> {
                    var dto = toDto(doc, String.format("%s/condos/api/files/%s", publicApiBase, doc.getKey()));
                    if (ctx == null) return dto;
                    return new AttachmentDto(dto.id(), dto.key(), dto.contentType(), dto.size(), dto.url(),
                            dto.createdAt(), dto.createdBy(), dto.phase(),
                            com.condos.board.evidence.EvidenceService.permissions(ctx, doc));
                });
    }

    /** BE-1/BE-2 (S7): quién y cuándo subió la evidencia, y su fase (antes/después; null = otros). */
    private static AttachmentDto toDto(AttachmentDoc doc, String url) {
        return new AttachmentDto(doc.getId(), doc.getKey(), doc.getContentType(), doc.getSize(), url,
                doc.getCreatedAt(), doc.getCreatedBy(), doc.getPhase());
    }
}