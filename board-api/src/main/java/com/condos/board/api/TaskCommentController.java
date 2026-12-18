package com.condos.board.api;

import com.condos.board.api.dto.*;
import com.condos.board.service.AttachService;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

@RestController
@RequestMapping("/condos/api/board/{boardId}/tasks/{taskId}")
@RequiredArgsConstructor
public class TaskCommentController {

    private final AttachService service;
    private final com.condos.board.evidence.EvidenceService evidence;

    private static final String READ_TASK = """
      @jwtAuth.isTaskOfBoard(#taskId, #boardId) and (
        @jwtAuth.isSuperadmin(authentication) or
        @jwtAuth.hasAccessToBoard(authentication, #boardId, {'ADMINISTRADOR','SUPERVISOR','OPERATIVO'}) or
        @jwtAuth.isReporterOfTask(authentication, #taskId) or
        @jwtAuth.isAssignedToTask(authentication, #taskId))
    """;

    /** S8-01: solo staff de la tarea puede intentar retirar/mover; la regla fina la aplica EvidenceService. */
    private static final String STAFF_TASK = """
      @jwtAuth.isTaskOfBoard(#taskId, #boardId) and (
        @jwtAuth.isSuperadmin(authentication) or
        @jwtAuth.hasAccessToBoard(authentication, #boardId, {'ADMINISTRADOR','SUPERVISOR','OPERATIVO'}) or
        @jwtAuth.isAssignedToTask(authentication, #taskId))
    """;

    // ======== Presign / Complete (adjuntos) ========

    // S2-04: se eliminó POST /attachments/presign; la subida es POST /condos/api/files (purpose=task-attachment).

    @PostMapping("/attachments/complete")
    @PreAuthorize("""
      @jwtAuth.isTaskOfBoard(#taskId, #boardId) and (
        @jwtAuth.isSuperadmin(authentication) or
        @jwtAuth.hasAccessToBoard(authentication, #boardId, {'ADMINISTRADOR','SUPERVISOR','OPERATIVO'}) or
        @jwtAuth.isReporterOfTask(authentication, #taskId) or
        @jwtAuth.isAssignedToTask(authentication, #taskId))
    """)
    public Mono<AttachmentDto> complete(@PathVariable String boardId,
                                        @PathVariable String taskId,
                                        @RequestBody CompleteUploadDto req,
                                        Authentication authentication) {
        String user = authentication != null ? authentication.getName() : "system";
        return service.complete(boardId, taskId, req, user, evidence.context(authentication, taskId));
    }

    @GetMapping("/attachments")
    @PreAuthorize("""
      @jwtAuth.isTaskOfBoard(#taskId, #boardId) and (
        @jwtAuth.isSuperadmin(authentication) or
        @jwtAuth.hasAccessToBoard(authentication, #boardId, {'ADMINISTRADOR','SUPERVISOR','OPERATIVO'}) or
        @jwtAuth.isReporterOfTask(authentication, #taskId) or
        @jwtAuth.isAssignedToTask(authentication, #taskId))
    """)
    public Flux<AttachmentDto> listAttachments(@PathVariable String boardId,
                                               @PathVariable String taskId,
                                               @RequestParam(defaultValue = "0") int page,
                                               @RequestParam(defaultValue = "20") int size,
                                               Authentication authentication) {
        // S8-01: sin las retiradas y con los permisos del usuario del JWT
        return service.listAttachments(taskId, page, size, evidence.context(authentication, taskId));
    }

    // ======== S8-01: quitar / mover evidencia y bitácora ========

    /** BE-8.1: retirar una evidencia (borrado lógico auditado). 204; 400/403/404/409 con {@code code}. */
    @PostMapping("/attachments/{attachmentId}/remove")
    @PreAuthorize(STAFF_TASK)
    @ResponseStatus(org.springframework.http.HttpStatus.NO_CONTENT)
    public void removeAttachment(@PathVariable String boardId, @PathVariable String taskId,
                                 @PathVariable String attachmentId,
                                 @RequestBody(required = false) EvidenceRequests.Remove req,
                                 Authentication authentication) {
        evidence.remove(authentication, boardId, taskId, attachmentId, req != null ? req.reason() : null);
    }

    /** BE-8.2: mover una foto entre Antes y Después (solo su autor, con la tarea abierta). */
    @PatchMapping("/attachments/{attachmentId}")
    @PreAuthorize(STAFF_TASK)
    public AttachmentDto changePhase(@PathVariable String boardId, @PathVariable String taskId,
                                     @PathVariable String attachmentId,
                                     @RequestBody EvidenceRequests.ChangePhase req,
                                     Authentication authentication) {
        return evidence.changePhase(authentication, boardId, taskId, attachmentId, req != null ? req.phase() : null);
    }

    /** BE-8.4: bitácora de movimientos de evidencia de la tarea. */
    @GetMapping("/events")
    @PreAuthorize(READ_TASK)
    public java.util.List<TaskEventDto> events(@PathVariable String boardId, @PathVariable String taskId) {
        return evidence.events(taskId);
    }

    // ======== Comentarios (independientes de adjuntos) ========

    @PostMapping("/comments")
    @PreAuthorize("""
      @jwtAuth.isTaskOfBoard(#taskId, #boardId) and (
        @jwtAuth.isSuperadmin(authentication) or
        @jwtAuth.hasAccessToBoard(authentication, #boardId, {'ADMINISTRADOR','SUPERVISOR','OPERATIVO'}) or
        @jwtAuth.isAssignedToTask(authentication, #taskId))
    """)
    public Mono<TaskCommentDto> addComment(@PathVariable String boardId,
                                           @PathVariable String taskId,
                                           @RequestBody CreateCommentDto req,
                                           Authentication authentication) {
        // BE-3 (SEC-11): el autor sale del JWT; cualquier authorId del body se ignora.
        if (req == null || req.text() == null || req.text().isBlank() || req.text().length() > 1000) {
            throw new org.springframework.web.server.ResponseStatusException(
                    org.springframework.http.HttpStatus.BAD_REQUEST, "El comentario debe tener de 1 a 1000 caracteres");
        }
        return service.addComment(taskId, authentication.getName(), req.text().trim());
    }

    @GetMapping("/comments")
    @PreAuthorize("""
      @jwtAuth.isTaskOfBoard(#taskId, #boardId) and (
        @jwtAuth.isSuperadmin(authentication) or
        @jwtAuth.hasAccessToBoard(authentication, #boardId, {'ADMINISTRADOR','SUPERVISOR','OPERATIVO'}) or
        @jwtAuth.isAssignedToTask(authentication, #taskId))
    """)
    public Flux<TaskCommentDto> listComments(@PathVariable String boardId,
                                             @PathVariable String taskId,
                                             @RequestParam(defaultValue = "0") int page,
                                             @RequestParam(defaultValue = "20") int size) {
        return service.listComments(taskId, page, size);
    }
}