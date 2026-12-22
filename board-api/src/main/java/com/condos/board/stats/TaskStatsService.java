// com.condos.board.stats.TaskStatsService
package com.condos.board.stats;

import com.condos.board.stats.dto.BoardRes;
import com.condos.board.stats.dto.CountRes;
import com.condos.board.stats.dto.DayRes;
import org.bson.Document;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.aggregation.*;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.*;
import java.util.stream.Collectors;

import static org.springframework.data.mongodb.core.aggregation.Aggregation.*;

@Service
public class TaskStatsService {

    /** S9-05 (BE-9.5-2): los días de negocio son de CDMX, no UTC. */
    public static final ZoneId CDMX = ZoneId.of("America/Mexico_City");
    /** Estados activos: los únicos que pueden estar vencidos (CANCELED, DONE y ARCHIVED nunca). */
    public static final List<String> ACTIVE = List.of("OPEN", "IN_PROGRESS");

    private final MongoTemplate mongo;
    private final java.time.Clock clock;

    @org.springframework.beans.factory.annotation.Autowired
    public TaskStatsService(MongoTemplate mongo) {
        this(mongo, java.time.Clock.systemUTC());
    }

    public TaskStatsService(MongoTemplate mongo, java.time.Clock clock) {
        this.mongo = mongo;
        this.clock = clock;
    }

    // === contadores simples ===

    public CountRes openCount(String orgId) {
        return openCount(orgId, null);
    }

    public CountRes openCount(String orgId, Set<String> scope) {
        var c = base(orgId, scope)
                .and("status").in(List.of("OPEN", "IN_PROGRESS"));
        long n = mongo.count(new org.springframework.data.mongodb.core.query.Query(c), "tasks");
        return new CountRes(n);
    }

    public CountRes overdueCount(String orgId) {
        return overdueCount(orgId, null);
    }

    public CountRes overdueCount(String orgId, Set<String> scope) {
        // S9-05 (BE-9.5-2): vencida = activa con fecha límite anterior a hoy (CDMX), igual que DueBadge. Antes se
        // excluía "CANCELLED" (el enum es CANCELED) y las canceladas con fecha pasada contaban como vencidas.
        var c = base(orgId, scope)
                .and("dueDate").lt(Date.from(startOfTodayCdmx(clock.instant())))
                .and("status").in(ACTIVE);
        long n = mongo.count(new org.springframework.data.mongodb.core.query.Query(c), "tasks");
        return new CountRes(n);
    }

    public CountRes doneLast30d(String orgId) {
        return doneLast30d(orgId, null);
    }

    public CountRes doneLast30d(String orgId, Set<String> scope) {
        var since = Date.from(clock.instant().minusSeconds(30L*24*3600));
        var c = base(orgId, scope).and("status").is("DONE").andOperator(doneSince(since, null));
        long n = mongo.count(new org.springframework.data.mongodb.core.query.Query(c), "tasks");
        return new CountRes(n);
    }

    // === series por día (en rango [from, to]) ===
    // open = creadas ese día con status OPEN/IN_PROGRESS
    // overdue = con dueDate ese día y aún activas (OPEN/IN_PROGRESS)
    // done = terminadas ese día (completedAt; respaldo updatedAt). Días de CDMX (S9-05).
    public List<DayRes> byDay(String orgId, LocalDate from, LocalDate to) {
        return byDay(orgId, from, to, null);
    }

    public List<DayRes> byDay(String orgId, LocalDate from, LocalDate to, Set<String> scope) {
        var start = Date.from(from.atStartOfDay(CDMX).toInstant());
        var end   = Date.from(to.plusDays(1).atStartOfDay(CDMX).toInstant());
        // dueDate se guarda como la fecha (yyyy-MM-dd) a las 00:00 UTC: su rango y su día van en UTC.
        var dueStart = Date.from(from.atStartOfDay().toInstant(ZoneOffset.UTC));
        var dueEnd   = Date.from(to.plusDays(1).atStartOfDay().toInstant(ZoneOffset.UTC));

        // 1) abiertas por día (createdAt)
        var openDocs = groupByDay("$createdAt", CDMX.getId(),
                base(orgId, scope)
                        .and("createdAt").gte(start).lt(end)
                        .and("status").in(ACTIVE));

        // 2) vencidas por día (dueDate)
        var overdueDocs = groupByDay("$dueDate", "UTC",
                base(orgId, scope)
                        .and("dueDate").gte(dueStart).lt(dueEnd)
                        .and("status").in(ACTIVE));

        // 3) terminadas por día (completedAt; respaldo updatedAt)
        var doneDocs = groupByDay(new Document("$ifNull", List.of("$completedAt", "$updatedAt")), CDMX.getId(),
                base(orgId, scope).and("status").is("DONE").andOperator(doneSince(start, end)));

        Map<String, long[]> map = new TreeMap<>();
        for (var d : openDocs)   map.computeIfAbsent(d.getString("_id"), k -> new long[3])[0] = d.get("count", Number.class).longValue();
        for (var d : overdueDocs)map.computeIfAbsent(d.getString("_id"), k -> new long[3])[1] = d.get("count", Number.class).longValue();
        for (var d : doneDocs)   map.computeIfAbsent(d.getString("_id"), k -> new long[3])[2] = d.get("count", Number.class).longValue();

        return map.entrySet().stream()
                .map(e -> new DayRes(e.getKey(), e.getValue()[0], e.getValue()[1], e.getValue()[2]))
                .collect(Collectors.toList());
    }

    // === serie por colonia (board) en rango [from, to], por status ===
    public List<BoardRes> byBoard(String orgId, LocalDate from, LocalDate to) {
        return byBoard(orgId, from, to, null);
    }

    public List<BoardRes> byBoard(String orgId, LocalDate from, LocalDate to, Set<String> scope) {
        var start = Date.from(from.atStartOfDay(CDMX).toInstant());
        var end   = Date.from(to.plusDays(1).atStartOfDay(CDMX).toInstant());

        // agrupar por boardId y status para tareas creadas en el rango
        MatchOperation match = match(new Criteria().andOperator(
                base(orgId, scope),
                Criteria.where("createdAt").gte(start).lt(end)
        ));
        GroupOperation group = group(fields().and("boardId").and("status")).count().as("count");
        Aggregation agg = newAggregation(match, group);
        var rows = mongo.aggregate(agg, "tasks", Document.class).getMappedResults();

        // sumar por board
        Map<String,long[]> acc = new HashMap<>(); // [open, inProgress, done]
        for (var d : rows) {
            var id = ((Document)d.get("_id")).get("boardId");
            var status = String.valueOf(((Document)d.get("_id")).get("status"));
            var arr = acc.computeIfAbsent(String.valueOf(id), k -> new long[3]);
            long c = d.get("count", Number.class).longValue();
            if ("OPEN".equals(status)) arr[0]+=c;
            else if ("IN_PROGRESS".equals(status)) arr[1]+=c;
            else if ("DONE".equals(status)) arr[2]+=c;
        }

        // nombres de board
        var boardIds = acc.keySet().stream().toList();
        Map<String,String> nameById = resolveBoardNames(orgId, boardIds);

        return acc.entrySet().stream()
                .map(e -> new BoardRes(e.getKey(), nameById.getOrDefault(e.getKey(), e.getKey()),
                        e.getValue()[0], e.getValue()[1], e.getValue()[2]))
                .sorted(Comparator.comparing(BoardRes::boardName))
                .toList();
    }

    // ---- helpers ----

    /** S7-01 (ARQ-39b): org y, si {@code scope} != null (SUPERVISOR), solo esos boards. */
    public static Criteria base(String orgId, Set<String> scope) {
        var c = Criteria.where("orgId").is(orgId);
        return scope == null ? c : c.and("boardId").in(scope);
    }

    /** Inicio de "hoy" en CDMX expresado como la fecha a las 00:00 UTC, que es como se guarda {@code dueDate}. */
    public static Instant startOfTodayCdmx(Instant now) {
        return LocalDate.ofInstant(now, CDMX).atStartOfDay(ZoneOffset.UTC).toInstant();
    }

    /**
     * Terminada en [since, until): por {@code completedAt} y, si no existe (tareas anteriores a BE-4), por
     * {@code updatedAt}. {@code until} null = sin tope.
     */
    public static Criteria doneSince(Date since, Date until) {
        var byCompleted = Criteria.where("completedAt").gte(since);
        var byUpdated = Criteria.where("updatedAt").gte(since);
        if (until != null) {
            byCompleted = byCompleted.lt(until);
            byUpdated = byUpdated.lt(until);
        }
        return new Criteria().orOperator(byCompleted,
                new Criteria().andOperator(Criteria.where("completedAt").is(null), byUpdated));
    }

    private List<Document> groupByDay(Object dateExpr, String timezone, Criteria base) {
        MatchOperation match = match(base);
        AddFieldsOperation dayField = AddFieldsOperation.addField("day")
                .withValue(new Document("$dateToString",
                        new Document("format", "%Y-%m-%d").append("date", dateExpr).append("timezone", timezone)))
                .build();
        GroupOperation group = group("day").count().as("count");
        SortOperation sort = sort(Sort.Direction.ASC, "_id");
        var agg = newAggregation(match, dayField, group, sort);
        return mongo.aggregate(agg, "tasks", Document.class).getMappedResults();
    }

    private Map<String,String> resolveBoardNames(String orgId, List<String> boardIds) {
        if (boardIds.isEmpty()) return Map.of();
        var c = Criteria.where("orgId").is(orgId).and("id").in(boardIds);
        var docs = mongo.find(new org.springframework.data.mongodb.core.query.Query(c), Document.class, "boards");
        return docs.stream().collect(Collectors.toMap(
                d -> String.valueOf(d.get("id")),
                d -> String.valueOf(d.getOrDefault("name", d.get("id")))
        ));
    }
}