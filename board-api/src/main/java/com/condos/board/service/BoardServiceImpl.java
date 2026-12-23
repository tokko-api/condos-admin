package com.condos.board.service;

import com.condos.board.model.Board;
import com.condos.board.model.BoardStatus;
import com.condos.board.model.Task;
import com.condos.board.model.TaskEvent;
import com.condos.board.model.TaskStatus;
import com.condos.board.repository.BoardRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.*;
import org.springframework.data.mongodb.core.FindAndModifyOptions;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

@Slf4j
@Service
@RequiredArgsConstructor
public class BoardServiceImpl implements BoardService {

    private final BoardRepository repo;
    // S3-15 (S3-SEC-01): ediciones con $set de los campos editables; nunca se reescribe el documento completo,
    // así un PUT /boards/{id} concurrente con un cambio de CLABE no revierte paymentInfo.
    private final MongoTemplate mongo;

    @Override
    public Board create(String orgId, String name, String description, String supervisorUserId, String supervisorName) {
        var b = new Board();
        b.orgId = orgId;
        b.name = name;
        b.description = description;
        b.supervisorUserId = StringUtils.hasText(supervisorUserId) ? supervisorUserId : null;
        b.supervisorName = StringUtils.hasText(supervisorName) ? supervisorName : null;
        b.status = BoardStatus.ACTIVE;
        b.createdAt = Instant.now();
        b.updatedAt = Instant.now();
        return repo.save(b);
    }

    @Override
    public Optional<Board> get(String id) {
        return repo.findById(id);
    }

    @Override
    public Board update(String id, String name, String description, String supervisorUserId, String supervisorName) {
        Update u = new Update().set("updatedAt", Instant.now());
        if (name != null) u.set("name", name);
        if (description != null) u.set("description", description);
        // supervisorUserId viaja siempre desde el frontend en el update ("" = quitar supervisor)
        String previous = null;
        String next = null;
        if (supervisorUserId != null) {
            next = StringUtils.hasText(supervisorUserId) ? supervisorUserId : null;
            previous = repo.findById(id).map(b -> b.supervisorUserId).orElse(null);
            u.set("supervisorUserId", next);
            u.set("supervisorName", next != null ? supervisorName : null);
        }
        Board saved = setFields(id, u);
        if (previous != null && !previous.equals(next)) clearTasksOfPreviousSupervisor(saved, previous);
        return saved;
    }

    /**
     * S10-04 (ARQ-48): al cambiar (o quitar) el supervisor, sus tareas ABIERTAS de ese board (OPEN / IN_PROGRESS)
     * quedan sin asignar y cada una registra {@code ASSIGNEE_CLEARED} en su actividad. Las terminadas no se tocan.
     */
    void clearTasksOfPreviousSupervisor(Board board, String previous) {
        var open = Query.query(Criteria.where("boardId").is(board.id).and("assigneeId").is(previous)
                .and("status").in(TaskStatus.OPEN, TaskStatus.IN_PROGRESS));
        List<Task> affected = mongo.find(open, Task.class);
        if (affected.isEmpty()) return;
        mongo.updateMulti(Query.query(Criteria.where("_id").in(affected.stream().map(Task::getId).toList())
                        .and("assigneeId").is(previous)),
                new Update().set("assigneeId", null).set("updatedAt", Instant.now()), Task.class);
        var auth = org.springframework.security.core.context.SecurityContextHolder.getContext().getAuthentication();
        String actor = auth != null ? auth.getName() : null;
        Instant now = Instant.now();
        for (Task t : affected) {
            mongo.insert(TaskEvent.builder().taskId(t.getId()).boardId(board.id).orgId(board.orgId)
                    .type(TaskEvent.Type.ASSIGNEE_CLEARED).at(now).actorId(actor).build());
        }
        log.info("S10-04: {} tarea(s) abiertas del supervisor anterior quedaron sin asignar (board {})", affected.size(), board.id);
    }

    @Override
    public Board archive(String id) {
        return setFields(id, new Update().set("status", BoardStatus.ARCHIVED).set("updatedAt", Instant.now()));
    }

    @Override
    public Board activate(String id) {
        return setFields(id, new Update().set("status", BoardStatus.ACTIVE).set("updatedAt", Instant.now()));
    }

    /** $set atómico de los campos dados; 404 si no existe. Devuelve el documento actualizado. */
    private Board setFields(String id, Update u) {
        Board b = mongo.findAndModify(new Query(Criteria.where("_id").is(id)), u,
                FindAndModifyOptions.options().returnNew(true), Board.class);
        if (b == null) throw notFound(id);
        return b;
    }

    @Override
    public Page<Board> list(String orgId, String q, int page, int size, String sortBy, Sort.Direction dir) {
        var pageable = PageRequest.of(page, size, Sort.by(dir, defaultSort(sortBy)));
        var pageData = repo.findByOrgId(orgId, pageable);

        if (!StringUtils.hasText(q)) return pageData;

        var filtered = pageData.getContent().stream()
                .filter(b -> contains(b.name, q) || contains(b.description, q))
                .toList();

        return toPage(filtered, pageable, filtered.size());
    }

    @Override
    public Page<Board> listActive(String orgId, String q, int page, int size, String sortBy, Sort.Direction dir) {
        var pageable = PageRequest.of(page, size, Sort.by(dir, defaultSort(sortBy)));
        var pageData = repo.findByOrgIdAndStatusNot(orgId, BoardStatus.ARCHIVED, pageable);

        if (!StringUtils.hasText(q)) return pageData;

        var filtered = pageData.getContent().stream()
                .filter(b -> contains(b.name, q) || contains(b.description, q))
                .toList();

        return toPage(filtered, pageable, filtered.size());
    }

    @Override
    public Page<Board> listForSupervisor(String orgId, String supervisorUserId, String q, int page, int size,
                                         String sortBy, Sort.Direction dir, boolean includeArchived) {
        var pageable = PageRequest.of(page, size, Sort.by(dir, defaultSort(sortBy)));
        var pageData = includeArchived
                ? repo.findByOrgIdAndSupervisorUserId(orgId, supervisorUserId, pageable)
                : repo.findByOrgIdAndSupervisorUserIdAndStatusNot(orgId, supervisorUserId, BoardStatus.ARCHIVED, pageable);
        if (!StringUtils.hasText(q)) return pageData;
        var filtered = pageData.getContent().stream()
                .filter(b -> contains(b.name, q) || contains(b.description, q))
                .toList();
        return toPage(filtered, pageable, filtered.size());
    }

    // -------- helpers --------

    private RuntimeException notFound(String id) {
        return new org.springframework.web.server.ResponseStatusException(
                org.springframework.http.HttpStatus.NOT_FOUND, "board not found: " + id
        );
    }

    private boolean contains(String s, String q) {
        return s != null && q != null && s.toLowerCase().contains(q.toLowerCase());
    }

    private String defaultSort(String sortBy) {
        return (sortBy == null || sortBy.isBlank()) ? "createdAt" : sortBy;
    }

    private <T> Page<T> toPage(List<T> data, Pageable pageable, long total) {
        return new PageImpl<>(data, pageable, total);
    }
}