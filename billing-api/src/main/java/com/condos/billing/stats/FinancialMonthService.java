package com.condos.billing.stats;

import com.condos.billing.model.*;
import com.condos.billing.time.BusinessCalendar;
import com.condos.shared.dto.FinancialMonth;
import org.bson.Document;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.temporal.ChronoUnit;
import java.util.*;

/**
 * S11-06 (BE-11.6-1): cifras de un condominio en un mes para el reporte financiero, con las fórmulas de
 * sprint-11-diseno-reporte-financiero.md §4 (todo en la zona de negocio, CDMX):
 * <ul>
 *   <li>Toda consulta filtra primero por {@code {orgId, boardId}} que da board-api (ya autorizado allá).</li>
 *   <li>Corte de cobro = min(fin del mes, ahora); corte de vencimiento = min(fin del mes, hoy 00:00).</li>
 *   <li>Lo cobrado de un cargo al corte se reconstruye con {@code allocations.appliedAt}: el reporte de un mes cerrado no
 *       cambia cuando alguien paga después (el comité compara contra el PDF que firmó).</li>
 *   <li>Cargos de datos previos a S2-03 sin allocations: su {@code paidAmount} cuenta como aplicado en {@code updatedAt}.</li>
 * </ul>
 * Limitación aceptada (diseño §4.7): un cargo cancelado después del corte deja de contar (no hay {@code cancelledAt}).
 */
@Service
public class FinancialMonthService {

    public static final int MAX_MONTHS_BACK = 24;
    /** Tope defensivo de documentos leídos por consulta (un condominio tiene a lo más 5,000 unidades). */
    static final int MAX_DOCS = 20_000;
    static final int MAX_EXTRAORDINARY_ROWS = 3;

    private final MongoTemplate mongo;
    private final BusinessCalendar calendar;

    public FinancialMonthService(MongoTemplate mongo, BusinessCalendar calendar) {
        this.mongo = mongo;
        this.calendar = calendar;
    }

    /** "yyyy-MM" válido, no futuro y de hasta 24 meses atrás; si no → 400 PERIOD_INVALID. */
    public YearMonth period(String raw) {
        YearMonth p;
        try {
            p = YearMonth.parse(raw == null ? "" : raw);
        } catch (Exception ex) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "PERIOD_INVALID");
        }
        YearMonth now = calendar.currentPeriod();
        if (p.isAfter(now) || p.isBefore(now.minusMonths(MAX_MONTHS_BACK))) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "PERIOD_INVALID");
        }
        return p;
    }

    /**
     * @param fundFrom día 1 del mes del saldo inicial (o null): si es ≤ inicio del mes, se suman los movimientos de
     *                 [fundFrom, inicio del mes) para que board-api calcule el saldo inicial del mes.
     */
    public FinancialMonth build(String orgId, String boardId, YearMonth p, LocalDate fundFrom) {
        Instant ini = calendar.startOfDay(p.atDay(1));
        Instant fin = calendar.startOfDay(p.plusMonths(1).atDay(1));
        Instant now = calendar.now();
        Instant cutPay = fin.isBefore(now) ? fin : now;
        Instant today0 = calendar.startOfToday();
        Instant cutDue = fin.isBefore(today0) ? fin : today0;
        boolean inProgress = fin.isAfter(now);
        LocalDate cutoffDate = inProgress ? calendar.today() : p.atEndOfMonth();

        var income = income(orgId, boardId, p, ini, cutPay);
        var expenses = expenses(orgId, boardId, p);
        var monthCharges = monthCharges(orgId, boardId, p, ini, fin, cutPay);
        var delinquency = delinquency(orgId, boardId, cutDue, cutPay, cutoffDate);
        var cumulative = cumulative(orgId, boardId, p, cutPay);
        FinancialMonth.Fund fund = null;
        if (fundFrom != null && !fundFrom.isAfter(p.atDay(1))) {
            Instant from = calendar.startOfDay(fundFrom);
            fund = new FinancialMonth.Fund(fundFrom,
                    sumPayments(orgId, boardId, from, ini),
                    sumExpenses(orgId, boardId, YearMonth.from(fundFrom).toString(), p.toString(), false));
        }
        return new FinancialMonth(p.toString(), cutoffDate, inProgress, income, expenses, monthCharges, delinquency,
                cumulative, fund);
    }

    /* ------------------------------------------------------------------ §4.1 / §4.2 ingresos */

    FinancialMonth.Income income(String orgId, String boardId, YearMonth p, Instant ini, Instant cutPay) {
        var pq = Query.query(scope(orgId, boardId).and("reconciliationStatus").is(ReconciliationStatus.RECONCILED)
                .and("reconciledAt").gte(ini).lt(cutPay)).limit(MAX_DOCS);
        pq.fields().include("amount");
        List<Payment> paid = mongo.find(pq, Payment.class);
        Map<String, BigDecimal> amountById = new HashMap<>();
        BigDecimal total = BigDecimal.ZERO;
        for (Payment x : paid) {
            BigDecimal a = nz(x.getAmount());
            amountById.put(x.getId(), a);
            total = total.add(a);
        }

        // Abonos de esos pagos, clasificados por el cargo al que fueron (sin importar su estado actual: el dinero entró).
        BigDecimal current = BigDecimal.ZERO, arrears = BigDecimal.ZERO, advance = BigDecimal.ZERO;
        Map<String, BigDecimal> extra = new HashMap<>();
        Map<String, BigDecimal> allocatedByPayment = new HashMap<>();
        if (!amountById.isEmpty()) {
            var cq = Query.query(scope(orgId, boardId).and("allocations.paymentId").in(amountById.keySet())).limit(MAX_DOCS);
            cq.fields().include("type").include("period").include("concept").include("allocations");
            String ps = p.toString();
            for (Charge c : mongo.find(cq, Charge.class)) {
                for (ChargeAllocation a : Optional.ofNullable(c.getAllocations()).orElse(List.of())) {
                    if (a.getPaymentId() == null || !amountById.containsKey(a.getPaymentId())) continue;
                    BigDecimal v = nz(a.getAmount());
                    allocatedByPayment.merge(a.getPaymentId(), v, BigDecimal::add);
                    if (c.getType() == ChargeType.EXTRAORDINARY) {
                        extra.merge(c.getConcept() == null || c.getConcept().isBlank() ? "Cuota extraordinaria" : c.getConcept().trim(), v, BigDecimal::add);
                    } else if (c.getPeriod() == null || c.getPeriod().equals(ps)) {
                        current = current.add(v);
                    } else if (c.getPeriod().compareTo(ps) < 0) {
                        arrears = arrears.add(v);
                    } else {
                        advance = advance.add(v);
                    }
                }
            }
        }
        BigDecimal credit = BigDecimal.ZERO;
        for (var e : amountById.entrySet()) {
            BigDecimal rest = e.getValue().subtract(allocatedByPayment.getOrDefault(e.getKey(), BigDecimal.ZERO));
            if (rest.signum() > 0) credit = credit.add(rest);
        }

        List<FinancialMonth.Concept> rows = new ArrayList<>();
        addRow(rows, "CURRENT_FEES", null, current);
        addRow(rows, "ARREARS", null, arrears);
        addRow(rows, "ADVANCE", null, advance);
        var ex = extra.entrySet().stream()
                .sorted(Map.Entry.<String, BigDecimal>comparingByValue().reversed().thenComparing(Map.Entry.comparingByKey()))
                .toList();
        BigDecimal otherExtra = BigDecimal.ZERO;
        for (int i = 0; i < ex.size(); i++) {
            if (i < MAX_EXTRAORDINARY_ROWS) addRow(rows, "EXTRAORDINARY", ex.get(i).getKey(), ex.get(i).getValue());
            else otherExtra = otherExtra.add(ex.get(i).getValue());
        }
        addRow(rows, "EXTRAORDINARY_OTHER", null, otherExtra);
        addRow(rows, "CREDIT", null, credit);

        return new FinancialMonth.Income(money(total), paid.size(), rows, pending(orgId, boardId, cutPay));
    }

    private static void addRow(List<FinancialMonth.Concept> rows, String key, String concept, BigDecimal v) {
        if (v.signum() > 0) rows.add(new FinancialMonth.Concept(key, concept, money(v)));
    }

    /**
     * Pagos por conciliar AL CORTE, creados antes del corte (informativo: no suman a ingresos). Legado sin estado = PENDING.
     * S11-07 (S11-REV-02): también cuentan los conciliados o rechazados DESPUÉS del corte (reconciledAt se fija en ambas
     * transiciones), para que un mes cerrado no cambie cuando se resuelven sus pagos pendientes.
     */
    FinancialMonth.Pending pending(String orgId, String boardId, Instant cutPay) {
        Document match = new Document("orgId", orgId).append("boardId", boardId)
                .append("createdAt", new Document("$lt", Date.from(cutPay)))
                .append("$or", List.of(
                        new Document("reconciliationStatus", new Document("$in", Arrays.asList(ReconciliationStatus.PENDING.name(), null))),
                        new Document("reconciliationStatus", new Document("$in", List.of(ReconciliationStatus.RECONCILED.name(),
                                ReconciliationStatus.REJECTED.name())))
                                .append("reconciledAt", new Document("$gte", Date.from(cutPay)))));
        Document out = mongo.getCollection("payments").aggregate(List.of(new Document("$match", match),
                new Document("$group", new Document("_id", null).append("n", new Document("$sum", 1))
                        .append("total", new Document("$sum", decimal("$amount")))))).first();
        if (out == null) return new FinancialMonth.Pending(0, money(BigDecimal.ZERO));
        return new FinancialMonth.Pending(((Number) out.get("n")).longValue(), BillingSummaryQueries.money(out.get("total")));
    }

    /* ------------------------------------------------------------------ §4.3 egresos */

    FinancialMonth.Expenses expenses(String orgId, String boardId, YearMonth p) {
        var q = Query.query(scope(orgId, boardId).and("status").is(ExpenseStatus.ACTIVE).and("period").is(p.toString()))
                .with(Sort.by(Sort.Order.asc("expenseDate"), Sort.Order.asc("createdAt"), Sort.Order.asc("_id"))).limit(MAX_DOCS);
        List<Expense> list = mongo.find(q, Expense.class);
        BigDecimal total = BigDecimal.ZERO;
        int withReceipt = 0;
        Map<String, BigDecimal> byCat = new HashMap<>();
        Map<String, Integer> countByCat = new HashMap<>();
        List<FinancialMonth.Item> items = new ArrayList<>();
        for (Expense e : list) {
            BigDecimal a = nz(e.getAmount());
            total = total.add(a);
            boolean receipt = e.getReceiptFileId() != null && !e.getReceiptFileId().isBlank();
            if (receipt) withReceipt++;
            String cat = (e.getCategory() == null ? ExpenseCategory.OTHER : e.getCategory()).name();
            byCat.merge(cat, a, BigDecimal::add);
            countByCat.merge(cat, 1, Integer::sum);
            items.add(new FinancialMonth.Item(e.getId(), e.getExpenseDate(), e.getConcept(), cat, e.getProviderName(), money(a),
                    receipt ? e.getReceiptFileId() : null, receipt ? e.getReceiptFileName() : null));
        }
        var cats = byCat.entrySet().stream()
                .sorted(Map.Entry.<String, BigDecimal>comparingByValue().reversed().thenComparing(Map.Entry.comparingByKey()))
                .map(en -> new FinancialMonth.Category(en.getKey(), money(en.getValue()), countByCat.get(en.getKey())))
                .toList();
        return new FinancialMonth.Expenses(money(total), list.size(), withReceipt, cats, items);
    }

    /* ------------------------------------------------------------------ §4.5 cuotas del mes */

    FinancialMonth.MonthCharges monthCharges(String orgId, String boardId, YearMonth p, Instant ini, Instant fin, Instant cutPay) {
        String ps = p.toString();
        var q = Query.query(scope(orgId, boardId).and("status").ne(ChargeStatus.CANCELLED).orOperator(
                Criteria.where("type").is(ChargeType.REGULAR).and("period").is(ps),
                Criteria.where("type").is(ChargeType.EXTRAORDINARY).and("period").is(ps),
                Criteria.where("type").is(ChargeType.EXTRAORDINARY).and("period").is(null).and("dueDate").gte(ini).lt(fin)))
                .limit(MAX_DOCS);
        int[] n = new int[2];
        BigDecimal[] billed = {BigDecimal.ZERO, BigDecimal.ZERO};
        BigDecimal[] collected = {BigDecimal.ZERO, BigDecimal.ZERO};
        for (Charge c : mongo.find(q, Charge.class)) {
            int i = c.getType() == ChargeType.EXTRAORDINARY ? 1 : 0;
            BigDecimal amount = nz(c.getAmount());
            n[i]++;
            billed[i] = billed[i].add(amount);
            collected[i] = collected[i].add(paidAt(c, cutPay).min(amount));
        }
        return new FinancialMonth.MonthCharges(
                new FinancialMonth.ChargeTotals(n[0], money(billed[0]), money(collected[0])),
                new FinancialMonth.ChargeTotals(n[1], money(billed[1]), money(collected[1])));
    }

    /** Lo pagado de un cargo antes de {@code cutoff}: abonos con appliedAt < corte (+ legado sin allocations). */
    static BigDecimal paidAt(Charge c, Instant cutoff) {
        BigDecimal sum = BigDecimal.ZERO, all = BigDecimal.ZERO;
        for (ChargeAllocation a : Optional.ofNullable(c.getAllocations()).orElse(List.of())) {
            BigDecimal v = nz(a.getAmount());
            all = all.add(v);
            if (a.getAppliedAt() == null || a.getAppliedAt().isBefore(cutoff)) sum = sum.add(v);
        }
        BigDecimal legacy = nz(c.getPaidAmount()).subtract(all);
        if (legacy.signum() > 0 && (c.getUpdatedAt() == null || c.getUpdatedAt().isBefore(cutoff))) sum = sum.add(legacy);
        return sum;
    }

    /* ------------------------------------------------------------------ §4.7 morosidad */

    FinancialMonth.Delinquency delinquency(String orgId, String boardId, Instant cutDue, Instant cutPay, LocalDate cutoffDate) {
        // Candidatos: vencidos al corte y, o con saldo hoy, o con un abono/cambio posterior al corte (pudo deber al corte).
        var q = Query.query(scope(orgId, boardId).and("status").ne(ChargeStatus.CANCELLED).and("dueDate").lt(cutDue)
                .orOperator(Criteria.where("status").in(ChargeStatus.PENDING, ChargeStatus.PARTIALLY_PAID, ChargeStatus.OVERDUE),
                        Criteria.where("allocations.appliedAt").gte(cutPay),
                        Criteria.where("updatedAt").gte(cutPay)))
                .limit(MAX_DOCS);
        q.fields().include("unitId").include("amount").include("paidAmount").include("allocations").include("dueDate").include("updatedAt");
        String[] keys = {"D1_30", "D31_60", "D61_90", "D90_PLUS"};
        int[] agingN = new int[4];
        BigDecimal[] agingA = {BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO};
        Map<String, BigDecimal> unitAmount = new HashMap<>();
        Map<String, Integer> unitCharges = new HashMap<>();
        Map<String, LocalDate> unitOldest = new HashMap<>();
        BigDecimal total = BigDecimal.ZERO;
        for (Charge c : mongo.find(q, Charge.class)) {
            if (c.getDueDate() == null) continue;
            BigDecimal amount = nz(c.getAmount());
            BigDecimal remaining = amount.subtract(paidAt(c, cutPay).min(amount));
            if (remaining.signum() <= 0) continue;
            LocalDate due = LocalDate.ofInstant(c.getDueDate(), calendar.zone());
            long days = Math.max(1, ChronoUnit.DAYS.between(due, cutoffDate));
            int b = days <= 30 ? 0 : days <= 60 ? 1 : days <= 90 ? 2 : 3;
            agingN[b]++;
            agingA[b] = agingA[b].add(remaining);
            total = total.add(remaining);
            String u = c.getUnitId() == null ? "" : c.getUnitId();
            unitAmount.merge(u, remaining, BigDecimal::add);
            unitCharges.merge(u, 1, Integer::sum);
            unitOldest.merge(u, due, (a, d) -> a.isBefore(d) ? a : d);
        }
        List<FinancialMonth.Aging> aging = new ArrayList<>();
        for (int i = 0; i < 4; i++) aging.add(new FinancialMonth.Aging(keys[i], agingN[i], money(agingA[i])));
        List<FinancialMonth.UnitDebt> byUnit = unitAmount.entrySet().stream()
                .filter(e -> !e.getKey().isEmpty())
                .map(e -> new FinancialMonth.UnitDebt(e.getKey(), unitCharges.get(e.getKey()), money(e.getValue()), unitOldest.get(e.getKey())))
                .sorted(Comparator.comparing(FinancialMonth.UnitDebt::amount).reversed()
                        .thenComparing(FinancialMonth.UnitDebt::oldestDueDate).thenComparing(FinancialMonth.UnitDebt::unitId))
                .toList();
        return new FinancialMonth.Delinquency(money(total), byUnit.size(), aging, byUnit);
    }

    /* ------------------------------------------------------------------ §4.6 acumulado */

    FinancialMonth.Cumulative cumulative(String orgId, String boardId, YearMonth p, Instant cutPay) {
        var fp = Query.query(scope(orgId, boardId).and("reconciliationStatus").is(ReconciliationStatus.RECONCILED)
                .and("reconciledAt").lt(cutPay)).with(Sort.by(Sort.Direction.ASC, "reconciledAt")).limit(1);
        fp.fields().include("reconciledAt");
        Payment first = mongo.findOne(fp, Payment.class);
        var fe = Query.query(scope(orgId, boardId).and("status").is(ExpenseStatus.ACTIVE).and("period").lte(p.toString()))
                .with(Sort.by(Sort.Direction.ASC, "period")).limit(1);
        fe.fields().include("period");
        Expense firstE = mongo.findOne(fe, Expense.class);
        String since = null;
        if (first != null && first.getReconciledAt() != null) {
            since = YearMonth.from(LocalDate.ofInstant(first.getReconciledAt(), calendar.zone())).toString();
        }
        if (firstE != null && firstE.getPeriod() != null && (since == null || firstE.getPeriod().compareTo(since) < 0)) {
            since = firstE.getPeriod();
        }
        BigDecimal in = sumPayments(orgId, boardId, null, cutPay);
        BigDecimal out = sumExpenses(orgId, boardId, null, p.toString(), true);
        return new FinancialMonth.Cumulative(since, in, out, money(in.subtract(out)));
    }

    /** Σ pagos conciliados con reconciledAt en [from, to) (from null = sin límite inferior). */
    BigDecimal sumPayments(String orgId, String boardId, Instant from, Instant to) {
        Document range = new Document("$lt", Date.from(to));
        if (from != null) range.append("$gte", Date.from(from));
        Document match = new Document("orgId", orgId).append("boardId", boardId)
                .append("reconciliationStatus", ReconciliationStatus.RECONCILED.name()).append("reconciledAt", range);
        return sum("payments", match);
    }

    /** Σ egresos ACTIVE con period en [fromPeriod, toPeriod) o [.., toPeriod] si {@code inclusive}. */
    BigDecimal sumExpenses(String orgId, String boardId, String fromPeriod, String toPeriod, boolean inclusive) {
        Document range = new Document(inclusive ? "$lte" : "$lt", toPeriod);
        if (fromPeriod != null) range.append("$gte", fromPeriod);
        Document match = new Document("orgId", orgId).append("boardId", boardId)
                .append("status", ExpenseStatus.ACTIVE.name()).append("period", range);
        return sum("expenses", match);
    }

    private BigDecimal sum(String collection, Document match) {
        Document out = mongo.getCollection(collection).aggregate(List.of(new Document("$match", match),
                new Document("$group", new Document("_id", null).append("total", new Document("$sum", decimal("$amount")))))).first();
        return BillingSummaryQueries.money(out == null ? null : out.get("total"));
    }

    private static Document decimal(String field) {
        return new Document("$toDecimal", new Document("$ifNull", List.of(field, "0")));
    }

    /** Primer filtro de toda consulta: la org y el condominio que board-api ya autorizó. */
    private static Criteria scope(String orgId, String boardId) {
        return Criteria.where("orgId").is(orgId).and("boardId").is(boardId);
    }

    private static BigDecimal nz(BigDecimal v) {
        return v == null ? BigDecimal.ZERO : v;
    }

    private static BigDecimal money(BigDecimal v) {
        return v.setScale(2, RoundingMode.HALF_UP);
    }
}
