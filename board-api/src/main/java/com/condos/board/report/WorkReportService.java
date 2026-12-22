package com.condos.board.report;

import com.condos.board.evidence.CodedException;
import com.condos.board.model.AttachmentDoc;
import com.condos.board.model.AttachmentPhase;
import com.condos.board.model.Board;
import com.condos.board.model.Task;
import com.condos.board.model.TaskStatus;
import com.condos.board.repository.BoardRepository;
import com.condos.board.users.UserNamesClient;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.time.*;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * S8-03 (BE-8.5): arma el reporte de trabajo de un condominio. Fechas de negocio en CDMX (límites de día en
 * {@code America/Mexico_City}, no UTC): las terminadas se cuentan por {@code completedAt} dentro del periodo; los
 * pendientes son los que siguen abiertos HOY. Evidencias retiradas (S8-01) excluidas. La autorización (ADMINISTRADOR,
 * SUPERVISOR del condominio, SUPERADMIN) la hace el controlador.
 */
@Service
public class WorkReportService {

    public static final int MAX_DAYS = 366;
    public static final int MAX_PHOTO_TASKS = 60;
    /** S9-02 (ARQ-54): tope del PDF. Terminadas en total (con foto + en lista) y fotos leídas de MinIO. */
    public static final int MAX_PDF_DONE = 200;
    public static final int MAX_PDF_PHOTOS = 120;
    public static final String UNKNOWN_PERSON = "Personal de la administración";

    private final MongoTemplate mongo;
    private final BoardRepository boards;
    private final UserNamesClient names;
    private final Clock clock;

    @org.springframework.beans.factory.annotation.Autowired
    public WorkReportService(MongoTemplate mongo, BoardRepository boards, UserNamesClient names) {
        this(mongo, boards, names, Clock.systemUTC());
    }

    public WorkReportService(MongoTemplate mongo, BoardRepository boards, UserNamesClient names, Clock clock) {
        this.mongo = mongo;
        this.boards = boards;
        this.names = names;
        this.clock = clock;
    }

    /** Valida el periodo: from ≤ to, ≤ 366 días, y no más allá del fin del mes en curso (CDMX). */
    public LocalDate[] period(String fromRaw, String toRaw) {
        LocalDate from, to;
        try {
            from = LocalDate.parse(fromRaw);
            to = LocalDate.parse(toRaw);
        } catch (Exception ex) {
            throw new CodedException(HttpStatus.BAD_REQUEST, "PERIOD_INVALID", "Las fechas deben tener el formato AAAA-MM-DD");
        }
        LocalDate today = LocalDate.now(clock.withZone(SpanishDates.CDMX));
        if (to.isBefore(from)) throw new CodedException(HttpStatus.BAD_REQUEST, "PERIOD_INVALID", "La fecha final debe ser igual o posterior a la inicial");
        if (to.isAfter(YearMonth.from(today).atEndOfMonth())) throw new CodedException(HttpStatus.BAD_REQUEST, "PERIOD_INVALID", "No se puede reportar un periodo futuro");
        if (ChronoUnit.DAYS.between(from, to) + 1 > MAX_DAYS) throw new CodedException(HttpStatus.BAD_REQUEST, "PERIOD_INVALID", "Elige un periodo de hasta un año");
        return new LocalDate[]{from, to};
    }

    /** Org dueña del board (para el límite de concurrencia). Board inexistente → 404 como en {@link #build}. */
    public String orgOf(String boardId) {
        return boards.findById(boardId).map(b -> b.orgId).orElseThrow(() ->
                new CodedException(HttpStatus.NOT_FOUND, "NOT_FOUND", "El condominio no existe"));
    }

    public WorkReport build(String boardId, LocalDate from, LocalDate to, String requesterId) {
        Board board = boards.findById(boardId).orElseThrow(() ->
                new CodedException(HttpStatus.NOT_FOUND, "NOT_FOUND", "El condominio no existe"));
        Instant start = from.atStartOfDay(SpanishDates.CDMX).toInstant();
        Instant end = to.plusDays(1).atStartOfDay(SpanishDates.CDMX).toInstant();
        Instant now = clock.instant();
        LocalDate today = LocalDate.ofInstant(now, SpanishDates.CDMX);

        // Terminadas en el periodo (orden cronológico ascendente: el reporte narra el periodo).
        var dq = Query.query(Criteria.where("boardId").is(boardId).and("status").is(TaskStatus.DONE)
                .and("completedAt").gte(start).lt(end)).with(Sort.by(Sort.Direction.ASC, "completedAt"));
        List<Task> doneTasks = mongo.find(dq, Task.class);
        // Pendientes al día de hoy: abiertas o en curso.
        var pq = Query.query(Criteria.where("boardId").is(boardId).and("status").in(TaskStatus.OPEN, TaskStatus.IN_PROGRESS));
        List<Task> open = mongo.find(pq, Task.class);

        Map<String, String> nameById = names.names(board.orgId, Stream.concat(
                Stream.concat(doneTasks.stream(), open.stream()).map(Task::getAssigneeId), Stream.of(requesterId))
                .filter(Objects::nonNull).collect(Collectors.toSet()));

        // Evidencia visible (no retirada) de las terminadas, solo imágenes, en orden de subida.
        Map<String, List<AttachmentDoc>> byTask = new HashMap<>();
        if (!doneTasks.isEmpty()) {
            var aq = Query.query(Criteria.where("taskId").in(doneTasks.stream().map(Task::getId).toList())
                    .and("removedAt").is(null)).with(Sort.by(Sort.Direction.ASC, "createdAt"));
            for (AttachmentDoc a : mongo.find(aq, AttachmentDoc.class)) {
                if (a.getContentType() != null && a.getContentType().startsWith("image/") && a.getPhase() != null) {
                    byTask.computeIfAbsent(a.getTaskId(), k -> new ArrayList<>()).add(a);
                }
            }
        }

        List<WorkReport.DoneTask> done = new ArrayList<>();
        double closeSum = 0;
        int closeN = 0, withBoth = 0;
        for (Task t : doneTasks) {
            var atts = byTask.getOrDefault(t.getId(), List.of());
            var before = atts.stream().filter(a -> a.getPhase() == AttachmentPhase.BEFORE).map(WorkReportService::photo).toList();
            var after = atts.stream().filter(a -> a.getPhase() == AttachmentPhase.AFTER).map(WorkReportService::photo).toList();
            if (!before.isEmpty() && !after.isEmpty()) withBoth++;
            Double days = null;
            if (t.getCreatedAt() != null && t.getCompletedAt() != null && !t.getCompletedAt().isBefore(t.getCreatedAt())) {
                days = Duration.between(t.getCreatedAt(), t.getCompletedAt()).toMinutes() / 1440.0;
                closeSum += days;
                closeN++;
                days = round1(days);
            }
            int extra = Math.max(0, before.size() - 1) + Math.max(0, after.size() - 1);
            done.add(new WorkReport.DoneTask(t.getId(), t.getTitle(), t.getDescription(), person(t.getAssigneeId(), nameById),
                    t.getCreatedAt(), t.getCompletedAt(), days, before, after, extra));
        }

        List<WorkReport.PendingTask> pending = open.stream().map(t -> {
            LocalDate due = t.getDueDate() == null ? null : LocalDate.ofInstant(t.getDueDate(), ZoneOffset.UTC);
            boolean overdue = due != null && due.isBefore(today);
            int daysOver = overdue ? (int) ChronoUnit.DAYS.between(due, today) : 0;
            return new WorkReport.PendingTask(t.getId(), t.getTitle(), t.getStatus().name(), person(t.getAssigneeId(), nameById),
                    due, overdue, daysOver);
        }).sorted(Comparator.comparing((WorkReport.PendingTask p) -> !p.overdue())
                .thenComparing(WorkReport.PendingTask::dueDate, Comparator.nullsLast(Comparator.naturalOrder()))
                .thenComparing(WorkReport.PendingTask::title, Comparator.nullsLast(Comparator.naturalOrder()))).toList();

        var summary = new WorkReport.Summary(done.size(),
                (int) open.stream().filter(t -> t.getStatus() == TaskStatus.IN_PROGRESS).count(),
                (int) open.stream().filter(t -> t.getStatus() == TaskStatus.OPEN).count(),
                (int) pending.stream().filter(WorkReport.PendingTask::overdue).count(),
                closeN == 0 ? null : round1(closeSum / closeN), withBoth);

        String by = requesterId == null ? UNKNOWN_PERSON : nameById.getOrDefault(requesterId, UNKNOWN_PERSON);
        return new WorkReport(new WorkReport.BoardRef(board.id, board.name), from, to, now, by, summary, done, pending,
                done.size() > MAX_PHOTO_TASKS);
    }

    /** Nombre para mostrar: null si no hay responsable; respaldo sin id ni correo si user-api no lo conoce. */
    static String person(String id, Map<String, String> names) {
        if (id == null || id.isBlank()) return null;
        return names.getOrDefault(id, UNKNOWN_PERSON);
    }

    private static WorkReport.Photo photo(AttachmentDoc a) {
        return new WorkReport.Photo(a.getId(), a.getKey(), a.getContentType());
    }

    private static double round1(double v) {
        return Math.round(v * 10.0) / 10.0;
    }

    /** Nombre del archivo: reporte-trabajo-{condominio}-{YYYY-MM | YYYY-MM-DD_YYYY-MM-DD}.pdf. */
    public static String fileName(String boardName, LocalDate from, LocalDate to) {
        String slug = java.text.Normalizer.normalize(boardName == null ? "condominio" : boardName, java.text.Normalizer.Form.NFD)
                .replaceAll("\\p{M}", "").toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "-").replaceAll("(^-|-$)", "");
        if (slug.isEmpty()) slug = "condominio";
        if (slug.length() > 60) slug = slug.substring(0, 60).replaceAll("-$", "");
        String period = SpanishDates.isWholeMonth(from, to) ? YearMonth.from(from).toString() : from + "_" + to;
        return "reporte-trabajo-" + slug + "-" + period + ".pdf";
    }
}
