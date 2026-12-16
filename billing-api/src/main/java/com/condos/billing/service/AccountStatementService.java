package com.condos.billing.service;

import com.condos.billing.api.dto.AccountStatementResponse;
import com.condos.billing.api.dto.AccountStatementResponse.PageInfo;
import com.condos.billing.api.dto.AccountStatementResponse.Summary;
import com.condos.billing.api.dto.ChargeResponse;
import com.condos.billing.api.dto.PaymentResponse;
import com.condos.billing.model.Charge;
import com.condos.billing.model.ChargeStatus;
import com.condos.billing.model.Payment;
import com.condos.billing.model.PaymentMethod;
import com.condos.billing.model.ReconciliationStatus;
import com.condos.billing.repository.ChargeRepository;
import com.condos.billing.repository.PaymentRepository;
import com.condos.billing.time.BusinessCalendar;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.math.RoundingMode;

@Service
@RequiredArgsConstructor
public class AccountStatementService {

    /** S3-05: tamaño máximo de página de cargos o pagos (si se pide más, se recorta). */
    public static final int MAX_PAGE_SIZE = 100;

    private final ChargeRepository chargeRepo;
    private final PaymentRepository paymentRepo;
    private final CreditService credits;
    private final AccountStatementQueries queries;
    private final BusinessCalendar calendar;
    private final MongoTemplate mongo;

    /** Compatibilidad: primera página (100) de cargos y pagos en orden ascendente. */
    public AccountStatementResponse forUnit(String orgId, String unitId) {
        return forUnit(orgId, unitId, 0, MAX_PAGE_SIZE, 0, MAX_PAGE_SIZE, Sort.Direction.ASC);
    }

    /**
     * Estado de cuenta de una unidad (RN-PAG-05). S1-04 / QA-B10: todo filtrado por orgId y unitId.
     * S3-05: {@code summary} se calcula con agregación (sin el límite de 500) y las listas se paginan.
     */
    public AccountStatementResponse forUnit(String orgId, String unitId, int chargesPage, int chargesSize,
                                            int paymentsPage, int paymentsSize, Sort.Direction order) {
        Sort.Direction dir = order == null ? Sort.Direction.ASC : order;
        Page<Charge> charges = chargeRepo.findByOrgIdAndUnitId(orgId, unitId,
                pageRequest(chargesPage, chargesSize, Sort.by(dir, "dueDate").and(Sort.by(dir, "_id"))));
        Page<Payment> payments = paymentRepo.findByOrgIdAndUnitId(orgId, unitId,
                pageRequest(paymentsPage, paymentsSize, Sort.by(dir, "createdAt").and(Sort.by(dir, "_id"))));
        Summary summary = summary(orgId, unitId);

        String boardId = !charges.isEmpty() ? charges.getContent().get(0).getBoardId()
                : (!payments.isEmpty() ? payments.getContent().get(0).getBoardId() : null);

        return new AccountStatementResponse(
                unitId,
                boardId,
                summary.totalCharged(),
                summary.totalPaid(),
                summary.balance(),
                summary.creditBalance(),
                charges.getContent().stream().map(ChargeResponse::from).toList(),
                payments.getContent().stream().map(PaymentResponse::from).toList(),
                summary,
                pageInfo(charges),
                pageInfo(payments)
        );
    }

    /** S3-05: resumen sin truncar ({@code GET /account-statement/summary}). Invariante: balance = overdue + upcoming. */
    public Summary summary(String orgId, String unitId) {
        var totals = queries.chargeTotals(orgId, unitId, calendar.startOfToday());
        BigDecimal paid = queries.totalReconciled(orgId, unitId);
        return new Summary(
                totals.balance(),
                totals.overdue(),
                totals.balance().subtract(totals.overdue()).setScale(2, RoundingMode.HALF_UP),
                creditOf(orgId, unitId),
                totals.overdueCount(),
                totals.totalCharged(),
                paid,
                totals.nextDue());
    }

    private BigDecimal creditOf(String orgId, String unitId) {
        // UnitCredit se identifica por unitId; solo cuenta si es de la misma org (aislamiento).
        BigDecimal c = credits.getBalance(orgId, unitId);
        return (c == null ? BigDecimal.ZERO : c).setScale(2, RoundingMode.HALF_UP);
    }

    static PageRequest pageRequest(int page, int size, Sort sort) {
        if (page < 0) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "page debe ser >= 0");
        if (size < 1) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "size debe ser >= 1");
        return PageRequest.of(page, Math.min(size, MAX_PAGE_SIZE), sort);
    }

    private static PageInfo pageInfo(Page<?> p) {
        return new PageInfo(p.getNumber(), p.getSize(), p.getTotalElements(), p.getTotalPages());
    }

    /**
     * Exporta el estado de cuenta COMPLETO a CSV (RN-PAG-05, QA-B4): recorre todos los cargos y pagos con
     * {@code MongoTemplate.stream} (sin el límite de 500), con estados en español, montos escala 2 y celdas
     * que empiezan con {@code = + - @ \t \r} escapadas con {@code '} (inyección de fórmulas).
     */
    public String toCsv(String orgId, String unitId) {
        Summary s = summary(orgId, unitId);
        StringBuilder sb = new StringBuilder();
        sb.append("Estado de cuenta,Unidad ").append(csv(unitId)).append('\n');
        sb.append("Total cargado,").append(s.totalCharged()).append('\n');
        sb.append("Total pagado,").append(s.totalPaid()).append('\n');
        sb.append("Saldo,").append(s.balance()).append('\n');
        sb.append("Vencido,").append(s.overdue()).append('\n');
        sb.append("Saldo a favor,").append(s.creditBalance()).append('\n');
        sb.append('\n');

        sb.append("Cargos\n");
        sb.append("Concepto,Periodo,Vence,Monto,Pagado,Estado\n");
        Query cq = new Query(Criteria.where("orgId").is(orgId).and("unitId").is(unitId))
                .with(Sort.by(Sort.Direction.ASC, "dueDate").and(Sort.by("_id")));
        try (var stream = mongo.stream(cq, Charge.class)) {
            stream.forEach(c -> sb.append(csv(c.getConcept())).append(',')
                    .append(csv(c.getPeriod())).append(',')
                    .append(c.getDueDate() == null ? "" : c.getDueDate().atZone(calendar.zone()).toLocalDate().toString()).append(',')
                    .append(money(c.getAmount())).append(',')
                    .append(money(c.getPaidAmount())).append(',')
                    .append(chargeStatusLabel(c.getStatus())).append('\n'));
        }
        sb.append('\n');

        sb.append("Pagos\n");
        sb.append("Fecha,Monto,Método,Estado de conciliación\n");
        Query pq = new Query(Criteria.where("orgId").is(orgId).and("unitId").is(unitId))
                .with(Sort.by(Sort.Direction.ASC, "createdAt").and(Sort.by("_id")));
        try (var stream = mongo.stream(pq, Payment.class)) {
            stream.forEach(p -> sb.append(p.getReportedAt() == null ? "" : p.getReportedAt().atZone(calendar.zone()).toLocalDate()).append(',')
                    .append(money(p.getAmount())).append(',')
                    .append(methodLabel(p.getMethod())).append(',')
                    .append(reconciliationLabel(p.getReconciliationStatus())).append('\n'));
        }
        return sb.toString();
    }

    private static String money(BigDecimal b) {
        return (b == null ? BigDecimal.ZERO : b).setScale(2, RoundingMode.HALF_UP).toPlainString();
    }

    /** A3: única excepción a "el backend manda enums": el CSV es para personas. Misma tabla que theme/format.ts. */
    static String chargeStatusLabel(ChargeStatus s) {
        if (s == null) return "";
        return switch (s) {
            case PENDING -> "Pendiente";
            case PARTIALLY_PAID -> "Pago parcial";
            case PAID -> "Pagado";
            case OVERDUE -> "Vencido";
            case CANCELLED -> "Cancelado";
        };
    }

    static String reconciliationLabel(ReconciliationStatus s) {
        if (s == null) return "";
        return switch (s) {
            case PENDING -> "En revisión";
            case RECONCILED -> "Confirmado";
            case REJECTED -> "Rechazado";
        };
    }

    static String methodLabel(PaymentMethod m) {
        if (m == null) return "";
        return switch (m) {
            case TRANSFER -> "Transferencia";
            case CARD -> "Tarjeta";
            case CASH -> "Efectivo";
            case OTHER -> "Otro";
        };
    }

    /** Escapa comas/comillas/saltos y neutraliza fórmulas (= + - @ \t \r al inicio). */
    static String csv(String s) {
        if (s == null) return "";
        String v = s;
        if (!v.isEmpty() && "=+-@\t\r".indexOf(v.charAt(0)) >= 0) v = "'" + v;
        if (v.contains(",") || v.contains("\"") || v.contains("\n") || v.contains("\r")) {
            return "\"" + v.replace("\"", "\"\"") + "\"";
        }
        return v;
    }
}
