package com.condos.board.report;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

/** S8-03 (BE-8.5): reporte de trabajo de un condominio en un periodo (fechas de negocio en CDMX). */
public record WorkReport(BoardRef board, LocalDate from, LocalDate to, Instant generatedAt, String generatedByName,
                         Summary summary, List<DoneTask> done, List<PendingTask> pending, boolean truncated) {

    public record BoardRef(String id, String name) {}

    /** {@code open} = pendientes sin iniciar; {@code overdue} = abiertas o en curso con fecha límite pasada. */
    public record Summary(int done, int inProgress, int open, int overdue, Double avgCloseDays, int doneWithBeforeAfter) {}

    public record Photo(String id, String key, String contentType) {}

    /** {@code assigneeName} null = sin asignar. {@code extraPhotos} = fotos del antes/después además de la primera de cada fase. */
    public record DoneTask(String id, String title, String description, String assigneeName, Instant createdAt,
                           Instant completedAt, Double closeDays, List<Photo> before, List<Photo> after, int extraPhotos) {}

    /** {@code status}: OPEN | IN_PROGRESS (el FE lo traduce). {@code dueDate} = "YYYY-MM-DD" o null. */
    public record PendingTask(String id, String title, String status, String assigneeName, LocalDate dueDate,
                              boolean overdue, int daysOverdue) {}
}
