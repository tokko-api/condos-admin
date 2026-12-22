package com.condos.board.service;

import com.condos.board.api.dto.BoardReportRes;
import com.condos.board.api.dto.BoardReportRes.PerBoard;
import com.condos.board.api.dto.BoardReportRes.PerDay;
import com.condos.board.api.dto.BoardReportRes.BoardWork;
import com.condos.board.api.dto.BoardReportRes.DayDone;
import com.condos.board.model.Board;
import com.condos.board.model.Task;
import com.condos.board.model.TaskStatus;
import com.condos.board.report.SpanishDates;
import com.condos.board.stats.TaskStatsService;
import org.bson.Document;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.aggregation.*;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.stereotype.Service;

import java.io.ByteArrayOutputStream;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.*;
import java.util.stream.Collectors;

import static com.condos.board.stats.TaskStatsService.ACTIVE;
import static com.condos.board.stats.TaskStatsService.CDMX;
import static org.springframework.data.mongodb.core.aggregation.Aggregation.*;

/**
 * GET /board/reports y sus exportaciones. S9-05 (BE-9.5-2): días en hora de CDMX, vencidas = activas con fecha límite
 * anterior a hoy (CDMX, como DueBadge; las CANCELED nunca cuentan) y terminadas por {@code completedAt} (respaldo
 * {@code updatedAt}). S9-05 (BE-9.5-1): campos nuevos por condominio activo del alcance (S7-01).
 */
@Service
@SuppressWarnings("deprecation") // XLSX/PDF (deuda S10) y la respuesta siguen llenando los campos @Deprecated
public class BoardReportsServiceImpl implements BoardReportsService {

    private final MongoTemplate mongo;
    private final Clock clock;

    @org.springframework.beans.factory.annotation.Autowired
    public BoardReportsServiceImpl(MongoTemplate mongo) {
        this(mongo, Clock.systemUTC());
    }

    public BoardReportsServiceImpl(MongoTemplate mongo, Clock clock) {
        this.mongo = mongo;
        this.clock = clock;
    }

    /* ========================== OVERVIEW ========================== */

    @Override
    public BoardReportRes buildReport(String orgId, LocalDate from, LocalDate to) {
        return buildReport(orgId, from, to, null);
    }

    @Override
    public BoardReportRes buildReport(String orgId, LocalDate from, LocalDate to, java.util.Set<String> scope) {
        Instant start = from.atStartOfDay(CDMX).toInstant();
        Instant endExclusive = to.plusDays(1).atStartOfDay(CDMX).toInstant();

        Instant now = clock.instant();
        Instant last30d = now.minusSeconds(30L * 24 * 3600);

        long activeBoards  = countActiveBoards(orgId, scope);
        long openTasks     = countOpenTasks(orgId, scope);
        long overdueTasks  = countOverdueTasks(orgId, now, scope);
        long completed30   = countCompletedLast30d(orgId, last30d, scope);

        List<PerDay>   perDay   = tasksPerDay(orgId, start, endExclusive, from, to, scope);
        List<PerBoard> perBoard = tasksPerBoard(orgId, start, endExclusive, scope);

        // ---- statusPie (dona) — @Deprecated
        var statusPie = List.of(
                new BoardReportRes.LabelValue("Abiertas", openTasks),
                new BoardReportRes.LabelValue("Vencidas", overdueTasks),
                new BoardReportRes.LabelValue("Completadas", completed30)
        );

        // ---- overdueByColony (porcentaje por board usando N del periodo) — @Deprecated: NO son vencidas
        long total = perBoard.stream().mapToLong(PerBoard::count).sum();
        List<BoardReportRes.LabelValue> overdueByColony = perBoard.stream()
                .map(b -> new BoardReportRes.LabelValue(
                        b.boardName(),
                        total > 0 ? Math.round(b.count() * 100.0 / total) : 0
                ))
                .toList();

        List<BoardReportRes.LabelValue> topOverdueColonies = overdueByColony.stream()
                .sorted((a, b) -> Long.compare(b.value(), a.value()))
                .limit(5)
                .toList();

        Work w = work(orgId, from, to, start, endExclusive, now, scope);

        return new BoardReportRes(
                orgId,
                from.toString(),
                to.toString(),
                activeBoards,
                openTasks,
                overdueTasks,
                completed30,
                perDay,
                perBoard,
                statusPie,
                overdueByColony,
                topOverdueColonies,
                w.open, w.inProgress, w.overdue, w.doneInPeriod, w.avgCloseDays, w.perDayDone, w.byBoard
        );
    }

    /* ========================== S9-05 (BE-9.5-1): trabajo por condominio ========================== */

    private record Work(long open, long inProgress, long overdue, long doneInPeriod, Double avgCloseDays,
                        List<DayDone> perDayDone, List<BoardWork> byBoard) {}

    /**
     * Una consulta de condominios activos del alcance y una de tareas (activas + terminadas en el periodo) con solo
     * los campos necesarios; el conteo se hace aquí. Los totales son la suma de los condominios activos, para que
     * cuadren con la tabla de la pantalla.
     */
    private Work work(String orgId, LocalDate from, LocalDate to, Instant start, Instant endExclusive, Instant now,
                      java.util.Set<String> scope) {
        var bc = Criteria.where("orgId").is(orgId).and("status").is("ACTIVE");
        if (scope != null) bc = bc.and("_id").in(objectIds(scope));
        var bq = new org.springframework.data.mongodb.core.query.Query(bc);
        bq.fields().include("_id").include("name");
        Map<String, String> nameById = new LinkedHashMap<>();
        mongo.find(bq, Board.class).stream()
                .filter(b -> b.id != null)
                .sorted(Comparator.comparing((Board b) -> b.name == null ? "" : b.name.toLowerCase(Locale.ROOT)))
                .forEach(b -> nameById.put(b.id, b.name == null || b.name.isBlank() ? "Condominio sin nombre" : b.name));

        List<DayDone> perDayDone = new ArrayList<>();
        Map<LocalDate, long[]> doneByDay = new LinkedHashMap<>();
        for (LocalDate d = from; !d.isAfter(to); d = d.plusDays(1)) doneByDay.put(d, new long[1]);

        Map<String, long[]> acc = new LinkedHashMap<>(); // [open, inProgress, overdue, done]
        nameById.keySet().forEach(id -> acc.put(id, new long[4]));
        double closeSum = 0;
        int closeN = 0;

        if (!nameById.isEmpty()) {
            var tc = new Criteria().andOperator(
                    Criteria.where("orgId").is(orgId).and("boardId").in(nameById.keySet()),
                    new Criteria().orOperator(
                            Criteria.where("status").in(ACTIVE),
                            new Criteria().andOperator(Criteria.where("status").is("DONE"),
                                    TaskStatsService.doneSince(Date.from(start), Date.from(endExclusive)))));
            var tq = new org.springframework.data.mongodb.core.query.Query(tc);
            tq.fields().include("boardId").include("status").include("dueDate").include("createdAt")
                    .include("completedAt").include("updatedAt");
            Instant startOfToday = TaskStatsService.startOfTodayCdmx(now);

            for (Task t : mongo.find(tq, Task.class)) {
                long[] a = acc.get(t.getBoardId());
                if (a == null || t.getStatus() == null) continue;
                switch (t.getStatus()) {
                    case OPEN, IN_PROGRESS -> {
                        a[0]++;
                        if (t.getStatus() == TaskStatus.IN_PROGRESS) a[1]++;
                        if (t.getDueDate() != null && t.getDueDate().isBefore(startOfToday)) a[2]++;
                    }
                    case DONE -> {
                        Instant doneAt = t.getCompletedAt() != null ? t.getCompletedAt() : t.getUpdatedAt();
                        if (doneAt == null || doneAt.isBefore(start) || !doneAt.isBefore(endExclusive)) continue;
                        a[3]++;
                        long[] day = doneByDay.get(LocalDate.ofInstant(doneAt, CDMX));
                        if (day != null) day[0]++;
                        if (t.getCreatedAt() != null && !doneAt.isBefore(t.getCreatedAt())) {
                            closeSum += Duration.between(t.getCreatedAt(), doneAt).toMinutes() / 1440.0;
                            closeN++;
                        }
                    }
                    default -> { /* CANCELED / ARCHIVED: no cuentan */ }
                }
            }
        }

        long open = 0, inProgress = 0, overdue = 0, done = 0;
        List<BoardWork> byBoard = new ArrayList<>();
        for (var e : acc.entrySet()) {
            long[] a = e.getValue();
            open += a[0]; inProgress += a[1]; overdue += a[2]; done += a[3];
            byBoard.add(new BoardWork(e.getKey(), nameById.get(e.getKey()), a[0], a[1], a[2], a[3]));
        }
        doneByDay.forEach((d, n) -> perDayDone.add(new DayDone(d.toString(), n[0])));
        Double avg = closeN == 0 ? null : Math.round(closeSum / closeN * 10.0) / 10.0;
        return new Work(open, inProgress, overdue, done, avg, perDayDone, byBoard);
    }

    private static List<org.bson.types.ObjectId> objectIds(java.util.Set<String> ids) {
        return ids.stream().filter(x -> x != null && x.matches("^[0-9a-fA-F]{24}$"))
                .map(org.bson.types.ObjectId::new).toList();
    }

    /* ========================== CSV ========================== */

    @Override
    public String buildCsv(String orgId, LocalDate from, LocalDate to) {
        return buildCsv(orgId, from, to, null);
    }

    /**
     * S9-05 (BE-9.5-3): CSV en español y sin ids. BOM UTF-8 para que Excel respete los acentos; primera línea con el
     * periodo en palabras, una fila por condominio activo del alcance y la fila "Total".
     */
    @Override
    public String buildCsv(String orgId, LocalDate from, LocalDate to, java.util.Set<String> scope) {
        BoardReportRes r = buildReport(orgId, from, to, scope);

        StringBuilder sb = new StringBuilder("\uFEFF");
        sb.append("Periodo,").append(esc(SpanishDates.period(from, to))).append("\n");
        sb.append("Condominio,Abiertas,En curso,Vencidas,Terminadas en el periodo\n");
        for (BoardWork b : r.byBoard()) {
            sb.append(esc(b.boardName())).append(',').append(b.open()).append(',').append(b.inProgress()).append(',')
                    .append(b.overdue()).append(',').append(b.doneInPeriod()).append("\n");
        }
        sb.append("Total,").append(r.open()).append(',').append(r.inProgress()).append(',')
                .append(r.overdue()).append(',').append(r.doneInPeriod()).append("\n");
        return sb.toString();
    }

    /**
     * Celda de TEXTO para CSV (los números se escriben aparte, sin pasar por aquí).
     * S9-REV-01 (inyección CSV): si empieza con {@code = + - @}, tab o CR se antepone {@code '} para que Excel/Sheets
     * no la ejecuten como fórmula; después, escape RFC 4180.
     */
    static String esc(String s) {
        if (s == null) return "";
        if (!s.isEmpty() && "=+-@\t\r".indexOf(s.charAt(0)) >= 0) s = "'" + s;
        if (s.contains(",") || s.contains("\"") || s.contains("\n") || s.contains("\r")) {
            return "\"" + s.replace("\"", "\"\"") + "\"";
        }
        return s;
    }

    /* ========================== XLSX ========================== */

    @Override
    public byte[] buildXlsx(String orgId, LocalDate from, LocalDate to) {
        return buildXlsx(orgId, from, to, null);
    }

    @Override
    public byte[] buildXlsx(String orgId, LocalDate from, LocalDate to, java.util.Set<String> scope) {
        var r = buildReport(orgId, from, to, scope);

        try (var wb = new org.apache.poi.xssf.usermodel.XSSFWorkbook();
             var bos = new ByteArrayOutputStream()) {

            var headerStyle = wb.createCellStyle();
            var headerFont = wb.createFont();
            headerFont.setBold(true);
            headerStyle.setFont(headerFont);
            headerStyle.setFillForegroundColor(org.apache.poi.ss.usermodel.IndexedColors.GREY_25_PERCENT.getIndex());
            headerStyle.setFillPattern(org.apache.poi.ss.usermodel.FillPatternType.SOLID_FOREGROUND);

            // Hoja KPIs
            var s1 = wb.createSheet("KPIs");
            int rIdx = 0;
            var title = s1.createRow(rIdx++); title.createCell(0).setCellValue("Condos Admin — Reporte");
            var headers = s1.createRow(rIdx++);
            String[] k = {"orgId","from","to","activeBoards","openTasks","overdueTasks","completedLast30d"};
            for (int i=0;i<k.length;i++) { var c=headers.createCell(i); c.setCellValue(k[i]); c.setCellStyle(headerStyle); }
            var row = s1.createRow(rIdx++);
            row.createCell(0).setCellValue(r.orgId());
            row.createCell(1).setCellValue(r.from());
            row.createCell(2).setCellValue(r.to());
            row.createCell(3).setCellValue(r.activeBoards());
            row.createCell(4).setCellValue(r.openTasks());
            row.createCell(5).setCellValue(r.overdueTasks());
            row.createCell(6).setCellValue(r.completedLast30d());
            for (int i=0;i<k.length;i++) s1.autoSizeColumn(i);

            // Hoja Per Day
            var s2 = wb.createSheet("TasksPerDay");
            rIdx = 0;
            var h2 = s2.createRow(rIdx++);
            String[] h2c = {"date","count"};
            for (int i=0;i<h2c.length;i++){ var c=h2.createCell(i); c.setCellValue(h2c[i]); c.setCellStyle(headerStyle); }
            for (PerDay d : r.tasksPerDay()) {
                var rr = s2.createRow(rIdx++);
                rr.createCell(0).setCellValue(d.date());
                rr.createCell(1).setCellValue(d.count());
            }
            s2.autoSizeColumn(0); s2.autoSizeColumn(1);

            // Hoja Per Board
            var s3 = wb.createSheet("TasksPerBoard");
            rIdx = 0;
            var h3 = s3.createRow(rIdx++);
            String[] h3c = {"boardId","boardName","count"};
            for (int i=0;i<h3c.length;i++){ var c=h3.createCell(i); c.setCellValue(h3c[i]); c.setCellStyle(headerStyle); }
            for (PerBoard b : r.tasksPerBoard()) {
                var rr = s3.createRow(rIdx++);
                rr.createCell(0).setCellValue(b.boardId());
                rr.createCell(1).setCellValue(b.boardName());
                rr.createCell(2).setCellValue(b.count());
            }
            for (int i=0;i<h3c.length;i++) s3.autoSizeColumn(i);

            wb.write(bos);
            return bos.toByteArray();
        } catch (Exception e) {
            throw new RuntimeException("Failed to build XLSX", e);
        }
    }

    /* ========================== PDF ========================== */

    @Override
    public byte[] buildPdf(String orgId, LocalDate from, LocalDate to) {
        return buildPdf(orgId, from, to, null);
    }

    @Override
    public byte[] buildPdf(String orgId, LocalDate from, LocalDate to, java.util.Set<String> scope) {
        var r = buildReport(orgId, from, to, scope);

        try (var bos = new ByteArrayOutputStream()) {
            var doc = new com.lowagie.text.Document(com.lowagie.text.PageSize.A4.rotate(), 24,24,24,24);
            com.lowagie.text.pdf.PdfWriter.getInstance(doc, bos);
            doc.open();

            var titleFont  = com.lowagie.text.FontFactory.getFont(com.lowagie.text.FontFactory.HELVETICA_BOLD, 16);
            var headerFont = com.lowagie.text.FontFactory.getFont(com.lowagie.text.FontFactory.HELVETICA_BOLD, 10);
            var cellFont   = com.lowagie.text.FontFactory.getFont(com.lowagie.text.FontFactory.HELVETICA, 9);

            doc.add(new com.lowagie.text.Paragraph("Condos Admin — Reporte (" + from + " → " + to + ")", titleFont));
            doc.add(new com.lowagie.text.Paragraph("Org: " + orgId));
            doc.add(new com.lowagie.text.Paragraph(" "));

            // KPIs
            table(doc, headerFont, cellFont,
                    new String[]{"Métrica","Valor"},
                    List.of(
                            new String[]{"Colonias activas", String.valueOf(r.activeBoards())},
                            new String[]{"Tareas abiertas", String.valueOf(r.openTasks())},
                            new String[]{"Vencidas", String.valueOf(r.overdueTasks())},
                            new String[]{"Completadas (30d)", String.valueOf(r.completedLast30d())}
                    ));

            doc.add(new com.lowagie.text.Paragraph(" "));

            // PerDay
            table(doc, headerFont, cellFont,
                    new String[]{"Fecha","Conteo"},
                    r.tasksPerDay().stream()
                            .map(d -> new String[]{d.date(), String.valueOf(d.count())})
                            .toList());

            doc.add(new com.lowagie.text.Paragraph(" "));

            // PerBoard
            table(doc, headerFont, cellFont,
                    new String[]{"BoardId","BoardName","Conteo"},
                    r.tasksPerBoard().stream()
                            .map(b -> new String[]{b.boardId(), b.boardName(), String.valueOf(b.count())})
                            .toList());

            doc.close();
            return bos.toByteArray();
        } catch (Exception e) {
            throw new RuntimeException("Failed to build PDF", e);
        }
    }

    private static void table(com.lowagie.text.Document doc,
                              com.lowagie.text.Font headerFont,
                              com.lowagie.text.Font cellFont,
                              String[] headers,
                              List<String[]> rows) throws com.lowagie.text.DocumentException {
        var table = new com.lowagie.text.pdf.PdfPTable(headers.length);
        table.setWidthPercentage(100);
        for (String h : headers) {
            var hc = new com.lowagie.text.pdf.PdfPCell(new com.lowagie.text.Phrase(h, headerFont));
            hc.setGrayFill(0.90f);
            table.addCell(hc);
        }
        for (String[] r : rows) for (String c : r) table.addCell(new com.lowagie.text.Phrase(c, cellFont));
        doc.add(table);
    }

    /* ========================== Aggregations ========================== */

    private long countActiveBoards(String orgId, java.util.Set<String> scope) {
        var c = Criteria.where("orgId").is(orgId).and("status").is("ACTIVE");
        if (scope != null) {   // S7-01: solo los boards del SUPERVISOR
            c = c.and("_id").in(scope.stream().filter(x -> x.matches("^[0-9a-fA-F]{24}$"))
                    .map(org.bson.types.ObjectId::new).toList());
        }
        return mongo.count(new org.springframework.data.mongodb.core.query.Query(c), "boards");
    }

    private long countOpenTasks(String orgId, java.util.Set<String> scope) {
        var c = com.condos.board.stats.TaskStatsService.base(orgId, scope).and("status").in(List.of("OPEN","IN_PROGRESS"));
        return mongo.count(new org.springframework.data.mongodb.core.query.Query(c), "tasks");
    }

    private long countOverdueTasks(String orgId, Instant now, java.util.Set<String> scope) {
        // S9-05 (BE-9.5-2): el enum es CANCELED (no "CANCELLED"); vencida = activa con fecha límite antes de hoy (CDMX).
        var c = TaskStatsService.base(orgId, scope)
                .and("dueDate").lt(Date.from(TaskStatsService.startOfTodayCdmx(now)))
                .and("status").in(ACTIVE);
        return mongo.count(new org.springframework.data.mongodb.core.query.Query(c), "tasks");
    }

    private long countCompletedLast30d(String orgId, Instant since, java.util.Set<String> scope) {
        var c = TaskStatsService.base(orgId, scope).and("status").is("DONE")
                .andOperator(TaskStatsService.doneSince(Date.from(since), null));
        return mongo.count(new org.springframework.data.mongodb.core.query.Query(c), "tasks");
    }

    /* ======= Serie por día usando “fecha de actividad” y rellenando días ======= */

    private static Document activityDateExpr() {
        // updatedAt si existe; de lo contrario createdAt
        return new Document("$ifNull", List.of("$updatedAt", "$createdAt"));
    }

    private static List<String> dayBuckets(LocalDate from, LocalDate to) {
        List<String> out = new ArrayList<>();
        for (LocalDate d = from; !d.isAfter(to); d = d.plusDays(1)) out.add(d.toString());
        return out;
    }

    private List<PerDay> tasksPerDay(String orgId, Instant start, Instant endExclusive, LocalDate from, LocalDate to,
                                     java.util.Set<String> scope) {
        // actividad dentro del rango (updatedAt en rango o, si no existe, createdAt en rango)
        MatchOperation match = match(new Criteria().andOperator(
                com.condos.board.stats.TaskStatsService.base(orgId, scope),
                new Criteria().orOperator(
                        Criteria.where("updatedAt").gte(Date.from(start)).lt(Date.from(endExclusive)),
                        new Criteria().andOperator(
                                Criteria.where("updatedAt").exists(false),
                                Criteria.where("createdAt").gte(Date.from(start)).lt(Date.from(endExclusive))
                        )
                )
        ));

        AddFieldsOperation dayField = AddFieldsOperation.addField("day")
                .withValue(new Document("$dateToString",
                        new Document("format", "%Y-%m-%d").append("date", activityDateExpr())
                                .append("timezone", CDMX.getId())))
                .build();

        GroupOperation group = group("day").count().as("count");
        SortOperation sort = sort(Sort.Direction.ASC, "_id");
        Aggregation agg = newAggregation(match, dayField, group, sort);

        List<Document> docs = mongo.aggregate(agg, "tasks", Document.class).getMappedResults();
        Map<String, Long> byDay = docs.stream()
                .collect(Collectors.toMap(d -> d.getString("_id"),
                        d -> d.get("count", Number.class).longValue()));

        // Rellenar todos los días del rango con 0
        List<PerDay> out = new ArrayList<>();
        for (String day : dayBuckets(from, to)) {
            out.add(new PerDay(day, byDay.getOrDefault(day, 0L)));
        }
        return out;
    }

    /* ======= Serie por board: tareas activas en el periodo ======= */

    private List<PerBoard> tasksPerBoard(String orgId, Instant start, Instant endExclusive, java.util.Set<String> scope) {
        Criteria activeInWindow = new Criteria().andOperator(
                com.condos.board.stats.TaskStatsService.base(orgId, scope),
                Criteria.where("createdAt").lt(Date.from(endExclusive)),
                new Criteria().orOperator(
                        Criteria.where("updatedAt").gte(Date.from(start)).lt(Date.from(endExclusive)),
                        Criteria.where("status").in(List.of("OPEN","IN_PROGRESS"))
                )
        );

        MatchOperation match = match(activeInWindow);
        GroupOperation group = group("boardId").count().as("count");
        Aggregation agg = newAggregation(match, group);

        List<Document> grouped = mongo.aggregate(agg, "tasks", Document.class).getMappedResults();
        if (grouped.isEmpty()) return List.of();

        // ids tal como vienen del group (pueden ser ObjectId o String)
        List<String> boardIds = grouped.stream()
                .map(d -> String.valueOf(d.get("_id")))
                .toList();

        // Convierte a ObjectId donde aplique
        List<org.bson.types.ObjectId> objIds = boardIds.stream()
                .filter(s -> s != null && s.matches("^[0-9a-fA-F]{24}$"))
                .map(org.bson.types.ObjectId::new)
                .toList();

        // Busca por _id (ObjectId) O por id (String), y siempre mismo orgId
        Criteria cb = new Criteria().andOperator(
                Criteria.where("orgId").is(orgId),
                new Criteria().orOperator(
                        Criteria.where("_id").in(objIds),   // boards con _id:ObjectId
                        Criteria.where("id").in(boardIds)   // boards con id:String
                )
        );

        List<Document> boards = mongo.find(new org.springframework.data.mongodb.core.query.Query(cb),
                Document.class, "boards");

        // Construye mapa id->name resolviendo _id o id
        Map<String, String> nameById = boards.stream().collect(Collectors.toMap(
                d -> {
                    Object raw = d.get("id");
                    if (raw == null) raw = d.get("_id"); // puede ser ObjectId
                    return String.valueOf(raw);
                },
                d -> {
                    Object nm = d.get("name");
                    if (nm == null) nm = d.get("title"); // por si acaso
                    Object rawId = d.get("id") != null ? d.get("id") : d.get("_id");
                    return String.valueOf(nm != null ? nm : rawId);
                }
        ));

        // Mapea cada grupo usando el nombre (si no existe, deja el id)
        return grouped.stream()
                .map(d -> {
                    String id = String.valueOf(d.get("_id")); // puede ser hex de ObjectId
                    long count = d.get("count", Number.class).longValue();
                    String name = nameById.getOrDefault(id, id);
                    return new PerBoard(id, name, count);
                })
                .sorted(Comparator.comparing(PerBoard::boardName))
                .toList();
    }
}