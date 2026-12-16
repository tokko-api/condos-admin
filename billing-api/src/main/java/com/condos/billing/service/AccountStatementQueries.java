package com.condos.billing.service;

import com.condos.billing.api.dto.AccountStatementResponse.NextDue;
import com.condos.billing.model.ChargeStatus;
import com.condos.billing.model.ReconciliationStatus;
import org.bson.Document;
import org.bson.types.Decimal128;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.Date;
import java.util.List;

/**
 * S3-05 (QA-B3/B4, A1): totales del estado de cuenta con agregaciones de Mongo, sin truncar.
 * <ul>
 *   <li>Primer stage SIEMPRE {@code $match {orgId, unitId}} (criterio de Seguridad).</li>
 *   <li>Los montos se guardan como string: se suman con {@code $toDecimal} ({@code paidAmount} con
 *       {@code $ifNull "0"}) y se leen como Decimal128 → BigDecimal escala 2.</li>
 *   <li>Los cargos CANCELLED no suman a nada. Vencido = OVERDUE, o PENDING/PARTIALLY_PAID con
 *       {@code dueDate < 00:00 de hoy CDMX} (la misma regla que el job, correcta aunque no haya corrido).</li>
 * </ul>
 */
@Component
public class AccountStatementQueries {

    /** Totales de cargos (sin cancelados). */
    public record ChargeTotals(BigDecimal totalCharged, BigDecimal balance, BigDecimal overdue, int overdueCount,
                               NextDue nextDue) {}

    private final MongoTemplate mongo;

    public AccountStatementQueries(MongoTemplate mongo) {
        this.mongo = mongo;
    }

    public ChargeTotals chargeTotals(String orgId, String unitId, Instant startOfToday) {
        Date today = Date.from(startOfToday);
        Document isOverdue = new Document("$or", List.of(
                new Document("$eq", List.of("$status", ChargeStatus.OVERDUE.name())),
                new Document("$and", List.of(
                        new Document("$in", List.of("$status",
                                List.of(ChargeStatus.PENDING.name(), ChargeStatus.PARTIALLY_PAID.name()))),
                        new Document("$eq", List.of(new Document("$type", "$dueDate"), "date")),
                        new Document("$lt", List.of("$dueDate", today))))));
        Document amount = new Document("$toDecimal", new Document("$ifNull", List.of("$amount", "0")));
        Document paid = new Document("$toDecimal", new Document("$ifNull", List.of("$paidAmount", "0")));

        List<Document> pipeline = List.of(
                new Document("$match", new Document("orgId", orgId).append("unitId", unitId)
                        .append("status", new Document("$ne", ChargeStatus.CANCELLED.name()))),
                new Document("$project", new Document("concept", 1).append("dueDate", 1)
                        .append("amount", amount)
                        .append("remaining", new Document("$subtract", List.of(amount, paid)))
                        .append("overdue", isOverdue)),
                new Document("$facet", new Document()
                        .append("totals", List.of(new Document("$group", new Document("_id", null)
                                .append("totalCharged", new Document("$sum", "$amount"))
                                .append("balance", new Document("$sum", "$remaining"))
                                .append("overdue", new Document("$sum",
                                        new Document("$cond", List.of("$overdue", "$remaining", Decimal128.parse("0")))))
                                .append("overdueCount", new Document("$sum", new Document("$cond", List.of(
                                        new Document("$and", List.of("$overdue",
                                                new Document("$gt", List.of("$remaining", Decimal128.parse("0"))))),
                                        1, 0)))))))
                        .append("nextDue", List.of(
                                new Document("$match", new Document("overdue", false)
                                        .append("remaining", new Document("$gt", Decimal128.parse("0")))
                                        .append("dueDate", new Document("$type", "date"))),
                                new Document("$sort", new Document("dueDate", 1).append("_id", 1)),
                                new Document("$limit", 1)))));

        Document out = mongo.getCollection("charges").aggregate(pipeline).first();
        List<Document> totals = out == null ? List.of() : out.getList("totals", Document.class);
        List<Document> next = out == null ? List.of() : out.getList("nextDue", Document.class);
        Document t = totals.isEmpty() ? new Document() : totals.get(0);
        NextDue nextDue = null;
        if (!next.isEmpty()) {
            Document n = next.get(0);
            nextDue = new NextDue(String.valueOf(n.get("_id")), n.getString("concept"),
                    n.getDate("dueDate").toInstant(), money(n.get("remaining")));
        }
        Object count = t.get("overdueCount");
        return new ChargeTotals(money(t.get("totalCharged")), money(t.get("balance")), money(t.get("overdue")),
                count instanceof Number nb ? nb.intValue() : 0, nextDue);
    }

    /** Σ de pagos conciliados de la unidad (org + unidad). */
    public BigDecimal totalReconciled(String orgId, String unitId) {
        List<Document> pipeline = List.of(
                new Document("$match", new Document("orgId", orgId).append("unitId", unitId)
                        .append("reconciliationStatus", ReconciliationStatus.RECONCILED.name())),
                new Document("$group", new Document("_id", null).append("total",
                        new Document("$sum", new Document("$toDecimal", new Document("$ifNull", List.of("$amount", "0")))))));
        Document out = mongo.getCollection("payments").aggregate(pipeline).first();
        return money(out == null ? null : out.get("total"));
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
