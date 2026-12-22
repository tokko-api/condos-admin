package com.condos.board.api.dto;

import java.util.List;

/**
 * GET /board/reports. S9-05 (BE-9.5-1): la pantalla Reportes usa {@code open}, {@code inProgress}, {@code overdue},
 * {@code doneInPeriod}, {@code avgCloseDays}, {@code perDayDone} y {@code byBoard} (condominios ACTIVOS del alcance,
 * incluidos los que tienen 0). Días en hora de CDMX; terminadas por {@code completedAt} (respaldo {@code updatedAt}).
 * Los campos marcados {@code @Deprecated} ya no los usa el frontend y se borran en el Sprint 10.
 */
public record BoardReportRes(
        String orgId,
        String from,  // ISO date
        String to,    // ISO date
        @Deprecated long activeBoards,
        @Deprecated long openTasks,
        @Deprecated long overdueTasks,
        @Deprecated long completedLast30d,
        @Deprecated List<PerDay> tasksPerDay,
        @Deprecated List<PerBoard> tasksPerBoard,
        @Deprecated List<LabelValue> statusPie,
        @Deprecated List<LabelValue> overdueByColony,
        @Deprecated List<LabelValue> topOverdueColonies,

        // S9-05 (BE-9.5-1)
        /** Abiertas a hoy: OPEN + IN_PROGRESS. */
        long open,
        /** De las abiertas, IN_PROGRESS. */
        long inProgress,
        /** Vencidas a hoy: OPEN/IN_PROGRESS con fecha límite anterior a hoy (CDMX). Canceladas no cuentan. */
        long overdue,
        /** Terminadas dentro de [from, to] (CDMX). */
        long doneInPeriod,
        /** Promedio de días (creación → término) de las terminadas en el periodo; null si no hay. */
        Double avgCloseDays,
        /** Todos los días de [from, to] con las terminadas de ese día (CDMX). */
        List<DayDone> perDayDone,
        /** Condominios activos del alcance, ordenados por nombre. */
        List<BoardWork> byBoard
) {
    public record PerDay(String date, long count) {}
    public record PerBoard(String boardId, String boardName, long count) {}

    public record LabelValue(String label, long value) {}

    public record DayDone(String date, long done) {}

    public record BoardWork(String boardId, String boardName, long open, long inProgress, long overdue, long doneInPeriod) {}
}
