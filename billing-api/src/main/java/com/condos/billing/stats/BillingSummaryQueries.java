package com.condos.billing.stats;

import com.condos.billing.api.dto.BillingSummaryRes.BoardSummary;
import com.condos.billing.model.ChargeStatus;
import com.condos.billing.model.ReconciliationStatus;
import org.bson.Document;
import org.bson.types.Decimal128;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * S5-01 (S3-08): agregaciones del resumen de cobranza.
 * <ul>
 *   <li>Primer stage SIEMPRE {@code $match {orgId}} con el orgId ya autorizado (criterio de Seguridad).</li>
 *   <li>Montos guardados como string → {@code $toDecimal} con {@code $ifNull "0"} (A1); se leen a escala 2.</li>
 *   <li>Cargos CANCELLED no cuentan. Vencido = OVERDUE, o PENDING/PARTIALLY_PAID con {@code dueDate < hoy 00:00}
 *       (misma regla que el estado de cuenta, correcta aunque el job no haya corrido).</li>
 *   <li>"Periodo ≤ p": cargos con {@code period ≤ p}, o extraordinarios sin periodo con vencimiento antes del fin de p.</li>
 * </ul>
 */
@Component
public class BillingSummaryQueries {

    private static final Decimal128 ZERO = Decimal128.parse("0");

    /** Totales de cargos hasta el periodo. */
    public record ChargeSummary(BigDecimal outstanding, BigDecimal overdueRemaining, BigDecimal liveAmount,
                                int unitsWithBalance, List<BoardRow> byBoard) {}

    /** Fila por board antes de calcular porcentajes. */
    public record BoardRow(String boardId, int units, BigDecimal billed, BigDecimal paid, int delinquentUnits,
                           long pendingPayments) {
        BoardSummary toSummary() {
            return new BoardSummary(boardId, units, SummaryMath.percent(paid, billed), delinquentUnits, pendingPayments);
        }

        BoardRow withPending(long n) {
            return new BoardRow(boardId, units, billed, paid, delinquentUnits, n);
        }
    }

    /** Totales de pagos; {@code pendingByBoard}: pagos por conciliar por boardId (S5-02). */
    public record PaymentSummary(BigDecimal collected, BigDecimal collectedPrevious, long pendingCount,
                                 BigDecimal pendingAmount, Map<String, Long> pendingByBoard) {}

    /** S5-02: agrega a las filas por board los pagos por conciliar (incluye boards sin cargos en el periodo). */
    public static List<BoardRow> mergePending(List<BoardRow> rows, Map<String, Long> pendingByBoard) {
        Map<String, BoardRow> out = new TreeMap<>();
        for (BoardRow r : rows) out.put(r.boardId(), r);
        pendingByBoard.forEach((b, n) -> {
            BoardRow r = out.get(b);
            out.put(b, (r == null ? new BoardRow(b, 0, money(null), money(null), 0, 0) : r).withPending(n));
        });
        return new ArrayList<>(out.values());
    }

    private final MongoTemplate mongo;

    public BillingSummaryQueries(MongoTemplate mongo) {
        this.mongo = mongo;
    }

    /**
     * @param period       "yyyy-MM" ya validado
     * @param periodEnd    00:00 CDMX del primer día del mes siguiente a {@code period}
     * @param startOfToday 00:00 CDMX de hoy
     * @param boardScope   S6-01: null = toda la org; si no, {@code boardId ∈ boardScope} en el primer $match
     */
    public ChargeSummary charges(String orgId, Collection<String> boardScope, String period, Instant periodEnd,
                                 Instant startOfToday) {
        Document amount = new Document("$toDecimal", new Document("$ifNull", List.of("$amount", "0")));
        Document paid = new Document("$toDecimal", new Document("$ifNull", List.of("$paidAmount", "0")));
        Document isOverdue = new Document("$or", List.of(
                new Document("$eq", List.of("$status", ChargeStatus.OVERDUE.name())),
                new Document("$and", List.of(
                        new Document("$in", List.of("$status",
                                List.of(ChargeStatus.PENDING.name(), ChargeStatus.PARTIALLY_PAID.name()))),
                        new Document("$eq", List.of(new Document("$type", "$dueDate"), "date")),
                        new Document("$lt", List.of("$dueDate", Date.from(startOfToday)))))));

        List<Document> pipeline = List.of(
                new Document("$match", scoped(orgId, boardScope)
                        .append("status", new Document("$ne", ChargeStatus.CANCELLED.name()))
                        .append("$or", List.of(
                                new Document("period", new Document("$lte", period)),
                                new Document("period", null)
                                        .append("dueDate", new Document("$lt", Date.from(periodEnd)))))),
                new Document("$project", new Document("boardId", 1).append("unitId", 1).append("period", 1)
                        .append("amount", amount)
                        .append("paid", new Document("$min", List.of(paid, amount)))
                        .append("remaining", new Document("$max", List.of(
                                new Document("$subtract", List.of(amount, paid)), ZERO)))
                        .append("overdue", isOverdue)),
                new Document("$facet", new Document()
                        .append("totals", List.of(new Document("$group", new Document("_id", null)
                                .append("outstanding", new Document("$sum", "$remaining"))
                                .append("overdueRemaining", new Document("$sum",
                                        new Document("$cond", List.of("$overdue", "$remaining", ZERO))))
                                .append("liveAmount", new Document("$sum", new Document("$cond", List.of(
                                        new Document("$gt", List.of("$remaining", ZERO)), "$amount", ZERO)))))))
                        .append("unitsWithBalance", List.of(
                                new Document("$match", new Document("remaining", new Document("$gt", ZERO))),
                                new Document("$group", new Document("_id", "$unitId")),
                                new Document("$count", "n")))
                        .append("byBoard", List.of(
                                new Document("$match", new Document("period", period)),
                                new Document("$group", new Document("_id", "$boardId")
                                        .append("units", new Document("$addToSet", "$unitId"))
                                        .append("billed", new Document("$sum", "$amount"))
                                        .append("paid", new Document("$sum", "$paid"))),
                                new Document("$project", new Document("units", new Document("$size", "$units"))
                                        .append("billed", 1).append("paid", 1))))
                        .append("delinquent", List.of(
                                new Document("$match", new Document("overdue", true)
                                        .append("remaining", new Document("$gt", ZERO))),
                                new Document("$group", new Document("_id",
                                        new Document("b", "$boardId").append("u", "$unitId"))),
                                new Document("$group", new Document("_id", "$_id.b")
                                        .append("n", new Document("$sum", 1)))))));

        Document out = mongo.getCollection("charges").aggregate(pipeline).first();
        Document t = first(out, "totals");
        Document u = first(out, "unitsWithBalance");

        Map<String, BoardRow> rows = new TreeMap<>();
        for (Document d : list(out, "byBoard")) {
            String b = String.valueOf(d.get("_id"));
            rows.put(b, new BoardRow(b, intOf(d.get("units")), money(d.get("billed")), money(d.get("paid")), 0, 0));
        }
        for (Document d : list(out, "delinquent")) {
            String b = String.valueOf(d.get("_id"));
            BoardRow r = rows.get(b);
            rows.put(b, r == null
                    ? new BoardRow(b, 0, money(null), money(null), intOf(d.get("n")), 0)
                    : new BoardRow(b, r.units(), r.billed(), r.paid(), intOf(d.get("n")), 0));
        }
        return new ChargeSummary(money(t.get("outstanding")), money(t.get("overdueRemaining")),
                money(t.get("liveAmount")), intOf(u.get("n")), new ArrayList<>(rows.values()));
    }

    /** Recaudado del mes [from, to), del mes anterior [prevFrom, from) y pagos por conciliar. */
    /** S6-01: {@code boardScope} como en {@link #charges}. */
    public PaymentSummary payments(String orgId, Collection<String> boardScope, Instant prevFrom, Instant from,
                                   Instant to) {
        Document amount = new Document("$toDecimal", new Document("$ifNull", List.of("$amount", "0")));
        List<Document> pipeline = List.of(
                new Document("$match", scoped(orgId, boardScope)),
                new Document("$facet", new Document()
                        .append("collected", reconciledBetween(from, to, amount))
                        .append("previous", reconciledBetween(prevFrom, from, amount))
                        .append("pending", List.of(
                                new Document("$match", pendingMatch()),
                                new Document("$group", new Document("_id", null)
                                        .append("n", new Document("$sum", 1))
                                        .append("total", new Document("$sum", amount)))))
                        .append("pendingByBoard", List.of(
                                new Document("$match", pendingMatch()),
                                new Document("$group", new Document("_id", "$boardId")
                                        .append("n", new Document("$sum", 1)))))));
        Document out = mongo.getCollection("payments").aggregate(pipeline).first();
        Document pending = first(out, "pending");
        Object n = pending.get("n");
        Map<String, Long> byBoard = new TreeMap<>();
        for (Document d : list(out, "pendingByBoard")) {
            if (d.get("_id") != null) byBoard.put(String.valueOf(d.get("_id")), (long) intOf(d.get("n")));
        }
        return new PaymentSummary(money(first(out, "collected").get("total")),
                money(first(out, "previous").get("total")),
                n instanceof Number nb ? nb.longValue() : 0L, money(pending.get("total")), byBoard);
    }

    /** Primer $match: orgId autorizado y, si hay alcance, {@code boardId ∈ boardScope}. */
    private static Document scoped(String orgId, Collection<String> boardScope) {
        Document m = new Document("orgId", orgId);
        if (boardScope != null) m.append("boardId", new Document("$in", new ArrayList<>(boardScope)));
        return m;
    }

    private static Document pendingMatch() {
        return new Document("reconciliationStatus",
                new Document("$in", Arrays.asList(ReconciliationStatus.PENDING.name(), null)));
    }

    private static List<Document> reconciledBetween(Instant from, Instant to, Document amount) {
        return List.of(
                new Document("$match", new Document("reconciliationStatus", ReconciliationStatus.RECONCILED.name())
                        .append("reconciledAt", new Document("$gte", Date.from(from)).append("$lt", Date.from(to)))),
                new Document("$group", new Document("_id", null).append("total", new Document("$sum", amount))));
    }

    private static List<Document> list(Document out, String key) {
        return out == null ? List.of() : out.getList(key, Document.class, List.of());
    }

    private static Document first(Document out, String key) {
        List<Document> l = list(out, key);
        return l.isEmpty() ? new Document() : l.get(0);
    }

    private static int intOf(Object v) {
        return v instanceof Number n ? n.intValue() : 0;
    }

    static BigDecimal money(Object v) {
        BigDecimal b;
        if (v instanceof Decimal128 d) b = d.bigDecimalValue();
        else if (v instanceof Number n) b = new BigDecimal(n.toString());
        else if (v instanceof String s) b = new BigDecimal(s);
        else b = BigDecimal.ZERO;
        return b.setScale(2, RoundingMode.HALF_UP);
    }
}
