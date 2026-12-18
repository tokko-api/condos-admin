package com.condos.board.service;

import com.condos.board.model.Task;
import com.condos.board.model.TaskStatus;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.aggregation.Aggregation;
import org.springframework.data.mongodb.core.aggregation.AggregationOperation;
import org.bson.Document;
import java.util.Arrays;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * TAREAS-ORG: todas las tareas de una org (vista del ADMINISTRADOR/SUPERVISOR), con los filtros en la consulta
 * de Mongo y paginada. La autorización y el alcance del SUPERVISOR los resuelve el controlador; aquí solo se
 * aplican ({@code boardScope} != null limita a esos boards; vacío = ninguna tarea).
 */
@Service
public class OrgTaskQueryService {

    /** Campos por los que se permite ordenar (evita ordenar por campos arbitrarios del cliente). */
    public static final Set<String> SORTABLE = Set.of("createdAt", "updatedAt", "dueDate", "completedAt", "title", "status");
    public static final int MAX_SIZE = 200;
    static final ZoneId CDMX = ZoneId.of("America/Mexico_City");
    static final List<TaskStatus> ACTIVE = List.of(TaskStatus.OPEN, TaskStatus.IN_PROGRESS);

    private final MongoTemplate mongo;

    public OrgTaskQueryService(MongoTemplate mongo) {
        this.mongo = mongo;
    }

    public record Filter(String orgId, String boardId, Set<String> boardScope, Collection<TaskStatus> statuses,
                         String assigneeId, boolean unassigned, boolean overdue, String q) {}

    public Page<Task> list(Filter f, int page, int size, String sortBy, Sort.Direction dir) {
        int p = Math.max(page, 0);
        int s = Math.min(Math.max(size, 1), MAX_SIZE);
        String sort = SORTABLE.contains(sortBy) ? sortBy : "createdAt";
        var pageable = PageRequest.of(p, s, Sort.by(dir == null ? Sort.Direction.DESC : dir, sort).and(Sort.by("_id")));
        if (f.boardScope() != null && f.boardScope().isEmpty()) return new PageImpl<>(List.of(), pageable, 0);

        var where = criteria(f, Instant.now());
        long total = mongo.count(new Query(where), Task.class);
        if (total == 0) return new PageImpl<>(List.of(), pageable, 0);
        List<Task> content;
        if ("dueDate".equals(sort) || "completedAt".equals(sort)) {
            // Fechas opcionales: las tareas sin fecha van al final en ambos sentidos (Mongo las pondría primero en ASC).
            int order = pageable.getSort().getOrderFor(sort).isAscending() ? 1 : -1;
            AggregationOperation noDate = ctx -> new Document("$addFields", new Document("_noDate",
                    new Document("$cond", Arrays.asList(new Document("$gt", Arrays.asList("$" + sort, null)), 0, 1))));
            AggregationOperation sortOp = ctx -> new Document("$sort",
                    new Document("_noDate", 1).append(sort, order).append("_id", 1));
            var agg = Aggregation.newAggregation(
                    Aggregation.match(where), noDate, sortOp,
                    Aggregation.skip(pageable.getOffset()),
                    Aggregation.limit(pageable.getPageSize()));
            content = mongo.aggregate(agg, Task.class, Task.class).getMappedResults();
        } else {
            content = mongo.find(new Query(where).with(pageable), Task.class);
        }
        return new PageImpl<>(content, pageable, total);
    }

    /** Inicio de "hoy" en CDMX como la fecha UTC 00:00 con la que se guarda {@code dueDate} (yyyy-MM-dd). */
    static Instant startOfTodayCdmx(Instant now) {
        LocalDate today = now.atZone(CDMX).toLocalDate();
        return today.atStartOfDay(ZoneOffset.UTC).toInstant();
    }

    static Criteria criteria(Filter f, Instant now) {
        List<Criteria> and = new ArrayList<>();
        and.add(Criteria.where("orgId").is(f.orgId()));
        if (f.boardId() != null && !f.boardId().isBlank()) and.add(Criteria.where("boardId").is(f.boardId()));
        if (f.boardScope() != null) and.add(Criteria.where("boardId").in(f.boardScope()));

        if (f.overdue()) {
            // Vencida = activa con fecha límite anterior a hoy (CDMX), igual que DueBadge en el frontend.
            and.add(Criteria.where("status").in(ACTIVE));
            and.add(Criteria.where("dueDate").lt(startOfTodayCdmx(now)));
        } else if (f.statuses() != null && !f.statuses().isEmpty()) {
            and.add(Criteria.where("status").in(f.statuses()));
        } else {
            and.add(Criteria.where("status").ne(TaskStatus.ARCHIVED));
        }

        if (f.unassigned()) {
            and.add(new Criteria().orOperator(Criteria.where("assigneeId").is(null), Criteria.where("assigneeId").is("")));
        } else if (f.assigneeId() != null && !f.assigneeId().isBlank()) {
            and.add(Criteria.where("assigneeId").is(f.assigneeId()));
        }

        if (f.q() != null && !f.q().isBlank()) {
            String rx = Pattern.quote(f.q().trim());
            and.add(new Criteria().orOperator(
                    Criteria.where("title").regex(rx, "i"),
                    Criteria.where("description").regex(rx, "i")));
        }
        return new Criteria().andOperator(and.toArray(new Criteria[0]));
    }
}
