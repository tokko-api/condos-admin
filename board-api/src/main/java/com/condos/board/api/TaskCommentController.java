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
        return service.complete(boardId, taskId, req, user);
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
                                               @RequestParam(defaultValue = "20") int size) {
        // Re-firma GET y regresa URL fresca
        return service.listAttachments(taskId, page, size);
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