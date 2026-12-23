// src/main/java/com/condos/board/service/TaskService.java
package com.condos.board.service;

import com.condos.board.model.Task;
import com.condos.board.model.TaskStatus;
import com.condos.board.repository.TaskRepository;
import org.springframework.data.domain.*;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.NoSuchElementException;
import java.util.Optional;

@Service
public class TaskService {

    private final TaskRepository repo;
    private final MongoTemplate mongo; // S10-03: incidencias por unidad

    @org.springframework.beans.factory.annotation.Autowired
    public TaskService(TaskRepository repo, MongoTemplate mongo) {
        this.repo = repo;
        this.mongo = mongo;
    }

    /** Para pruebas que no usan la consulta por unidad. */
    public TaskService(TaskRepository repo) {
        this(repo, null);
    }

    public Task create(String orgId, String boardId, String title, String description,
                       String assigneeId, String dueDate, String reportedBy) {
        Task t = Task.newTask(orgId, boardId, title, description, assigneeId, parseDueDate(dueDate), reportedBy);
        return repo.save(t);
    }

    public Optional<Task> get(String id) {
        return repo.findById(id);
    }

    public Task update(String id, String title, String description, String assigneeId, Instant dueDate) {
        Task t = repo.findById(id).orElseThrow(NoSuchElementException::new);

        if (title != null)        t.setTitle(title);
        if (description != null)  t.setDescription(description);
        if (assigneeId != null)   t.setAssigneeId(assigneeId);
        if (dueDate != null)      t.setDueDate(dueDate);

        t.setUpdatedAt(Instant.now());
        return repo.save(t);
    }

    private Instant parseDueDate(String s) {
        if (!StringUtils.hasText(s)) return null;
        return LocalDate.parse(s, DateTimeFormatter.ISO_LOCAL_DATE)
                .atStartOfDay(ZoneOffset.UTC).toInstant();
    }

    public Page<Task> list(String boardId, String q, int page, int size, String sortBy, Sort.Direction dir) {
        Pageable pageable = PageRequest.of(page, size, Sort.by(dir, sortBy));
        if (q == null || q.isBlank()) {
            return repo.findByBoardId(boardId, pageable);
        }
        String regex = ".*" + q + ".*";
        return repo.findByBoardIdAndTitleRegexIgnoreCase(boardId, regex, pageable);
    }

    public Page<Task> listActive(String boardId, String q, int page, int size, String sortBy, Sort.Direction dir) {
        Pageable pageable = PageRequest.of(page, size, Sort.by(dir, sortBy));
        if (q == null || q.isBlank()) {
            return repo.findByBoardIdAndStatusNot(boardId, TaskStatus.ARCHIVED, pageable);
        }
        String regex = ".*" + q + ".*";
        return repo.findByBoardIdAndStatusNotAndTitleRegexIgnoreCase(boardId, TaskStatus.ARCHIVED, regex, pageable);
    }

    public Task changeStatus(String id, TaskStatus status) {
        Task t = repo.findById(id).orElseThrow(NoSuchElementException::new);
        Instant now = Instant.now();
        // BE-4: completedAt se fija al pasar a DONE y se limpia al salir de DONE.
        if (status == TaskStatus.DONE && t.getStatus() != TaskStatus.DONE) t.setCompletedAt(now);
        else if (status != TaskStatus.DONE) t.setCompletedAt(null);
        t.setStatus(status);
        t.setUpdatedAt(now);
        return repo.save(t);
    }

    /** Soft delete = ARCHIVED */
    public void delete(String id) {
        Task t = repo.findById(id).orElseThrow(NoSuchElementException::new);
        t.setStatus(TaskStatus.ARCHIVED);
        t.setUpdatedAt(Instant.now());
        repo.save(t);
    }
    public Page<Task> listByAssignee(String orgId, String assigneeId,
                                     TaskStatus status, boolean overdue, String q,
                                     int page, int size, String sortBy, Sort.Direction dir) {
        return listByAssignee(orgId, assigneeId, status, overdue, q, page, size, sortBy, dir, null);
    }

    /** S7-01: {@code boardScope} != null limita a esos boards (SUPERVISOR consultando tareas de otra persona). */
    public Page<Task> listByAssignee(String orgId, String assigneeId,
                                     TaskStatus status, boolean overdue, String q,
                                     int page, int size, String sortBy, Sort.Direction dir,
                                     java.util.Set<String> boardScope) {
        var pageable = PageRequest.of(page, size, Sort.by(dir, sortBy));
        Page<Task> p;

        if (status != null) {
            p = repo.findByOrgIdAndAssigneeIdAndStatus(orgId, assigneeId, status, pageable);
        } else {
            p = repo.findByOrgIdAndAssigneeId(orgId, assigneeId, pageable);
        }

        // filtros simples en memoria (si no quieres query compleja)
        var now = Instant.now();
        var filtered = p.getContent().stream()
                .filter(t -> boardScope == null || boardScope.contains(t.getBoardId()))
                .filter(t -> !overdue || (t.getDueDate() != null && t.getDueDate().isBefore(now)
                        && t.getStatus() != TaskStatus.DONE && t.getStatus() != TaskStatus.CANCELED))
                .filter(t -> q == null || q.isBlank()
                        || (t.getTitle()!=null && t.getTitle().toLowerCase().contains(q.toLowerCase()))
                        || (t.getDescription()!=null && t.getDescription().toLowerCase().contains(q.toLowerCase())))
                .toList();

        return new PageImpl<>(filtered, pageable, filtered.size());
    }

    public Page<Task> listByReporter(String orgId, String reportedBy, TaskStatus status,
                                      int page, int size, String sortBy, Sort.Direction dir) {
        var pageable = PageRequest.of(page, size, Sort.by(dir, sortBy));
        return status != null
                ? repo.findByOrgIdAndReportedByAndStatus(orgId, reportedBy, status, pageable)
                : repo.findByOrgIdAndReportedBy(orgId, reportedBy, pageable);
    }

    /**
     * S10-03 (ARQ-68): "mis incidencias" del condómino = las que reportó él y, en cada board donde comparte unidad, las que
     * reportaron las otras personas de esa unidad ({@code housematesByBoard}: boardId → ids). Sin compañeros → igual que
     * {@link #listByReporter}.
     */
    public Page<Task> listByReporterOrHousemates(String orgId, String me, java.util.Map<String, java.util.Set<String>> housematesByBoard,
                                                 TaskStatus status, int page, int size, String sortBy, Sort.Direction dir) {
        return listByReporterOrHousemates(orgId, me, null, housematesByBoard, status, page, size, sortBy, dir);
    }

    /**
     * S10-05 (S10-REV-02): {@code ownBoards} != null limita lo reportado por {@code me} a esos boards (los de un condómino
     * que ya no está en una unidad dejan de aparecer); {@code null} = sin límite (personal de la org).
     */
    public Page<Task> listByReporterOrHousemates(String orgId, String me, java.util.Set<String> ownBoards,
                                                 java.util.Map<String, java.util.Set<String>> housematesByBoard,
                                                 TaskStatus status, int page, int size, String sortBy, Sort.Direction dir) {
        boolean noHousemates = housematesByBoard == null || housematesByBoard.isEmpty();
        if (ownBoards == null && (noHousemates || mongo == null)) {
            return listByReporter(orgId, me, status, page, size, sortBy, dir);
        }
        var pageable = PageRequest.of(page, size, Sort.by(dir, sortBy));
        if (mongo == null) {
            // sin MongoTemplate (tests unitarios): filtra en memoria lo propio por board
            var all = listByReporter(orgId, me, status, 0, Integer.MAX_VALUE, sortBy, dir).getContent().stream()
                    .filter(t -> ownBoards.contains(t.getBoardId())).toList();
            int from = (int) Math.min(pageable.getOffset(), all.size());
            return new PageImpl<>(all.subList(from, Math.min(from + size, all.size())), pageable, all.size());
        }
        java.util.List<Criteria> ors = new java.util.ArrayList<>();
        if (ownBoards == null) ors.add(Criteria.where("reportedBy").is(me));
        else if (!ownBoards.isEmpty()) ors.add(Criteria.where("reportedBy").is(me).and("boardId").in(ownBoards));
        if (housematesByBoard == null) housematesByBoard = java.util.Map.of();
        housematesByBoard.forEach((boardId, ids) -> ors.add(Criteria
                .where("boardId").is(boardId).and("reportedBy").in(ids)));
        if (ors.isEmpty()) return new PageImpl<>(java.util.List.of(), pageable, 0);
        var c = Criteria.where("orgId").is(orgId)
                .orOperator(ors.toArray(new Criteria[0]));
        if (status != null) c = c.and("status").is(status);
        var q = new Query(c);
        long total = mongo.count(q, Task.class);
        var list = mongo.find(q.with(pageable), Task.class);
        return new PageImpl<>(list, pageable, total);
    }
}
