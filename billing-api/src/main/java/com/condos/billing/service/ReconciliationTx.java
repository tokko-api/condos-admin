package com.condos.billing.service;

import com.condos.billing.model.*;
import com.condos.billing.repository.ChargeRepository;
import com.condos.billing.time.BusinessCalendar;
import lombok.RequiredArgsConstructor;
import org.springframework.data.mongodb.core.FindAndModifyOptions;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;

/**
 * S2-03 (ARQ-01): UNA transacción de Mongo (replica set, A1) con el claim del pago, los abonos a los
 * cargos y el saldo a favor. Si algo falla a la mitad, todo revierte y el pago sigue PENDING.
 * <p>
 * Se llama SIEMPRE a través del proxy (bean separado de {@code PaymentServiceImpl}); los reintentos
 * ante conflictos van FUERA de la transacción, en {@code PaymentServiceImpl}.
 */
@Component
@RequiredArgsConstructor
public class ReconciliationTx {

    static final Comparator<Charge> DETERMINISTIC_ORDER = Comparator
            .comparing(Charge::getDueDate, Comparator.nullsLast(Comparator.naturalOrder()))
            .thenComparing(Charge::getId, Comparator.nullsLast(Comparator.naturalOrder()));

    private final ChargeRepository charges;
    private final CreditService credits;
    private final MongoTemplate mongo;
    private final ChargeStatusPolicy statusPolicy;
    private final BusinessCalendar calendar;

    @Transactional
    public Payment reconcile(String id, boolean approve, String rejectionReason, String reconciledBy) {
        Payment p = claim(id, approve, rejectionReason, reconciledBy);

        // El pago se reparte entre sus cargos en orden determinista (vencimiento, luego id) para reducir
        // conflictos en cruces P1[C1,C2] / P2[C2,C3], sin exceder lo que cada cargo debe. Cada abono queda
        // registrado con el paymentId (idempotencia: si ya está, ese cargo se salta). El excedente va a
        // saldo a favor de la unidad (RN-PAG-05 ampliada).
        if (approve && p.getChargeIds() != null && !p.getChargeIds().isEmpty()) {
            Instant now = calendar.now();
            BigDecimal remaining = scale(p.getAmount() != null ? p.getAmount() : BigDecimal.ZERO);

            List<Charge> linked = p.getChargeIds().stream()
                    .distinct()
                    .map(charges::findById)
                    .filter(Optional::isPresent)
                    .map(Optional::get)
                    .sorted(DETERMINISTIC_ORDER)
                    .toList();

            for (Charge c : linked) {
                if (remaining.signum() <= 0) break;
                if (c.hasAllocationFor(p.getId())) continue;        // ya abonado por este pago
                if (c.getStatus() == ChargeStatus.CANCELLED) continue;

                BigDecimal amount = scale(c.getAmount() != null ? c.getAmount() : BigDecimal.ZERO);
                BigDecimal already = scale(c.getPaidAmount() != null ? c.getPaidAmount() : BigDecimal.ZERO);
                BigDecimal due = amount.subtract(already);
                if (due.signum() <= 0) continue;                    // ya cubierto por pagos anteriores

                BigDecimal applied = remaining.min(due);
                if (c.getAllocations() == null) c.setAllocations(new ArrayList<>());
                c.getAllocations().add(ChargeAllocation.builder()
                        .paymentId(p.getId()).amount(applied).appliedAt(now).build());
                c.setPaidAmount(already.add(applied));
                c.setStatus(statusPolicy.statusOf(c));
                c.setUpdatedAt(now);
                charges.save(c);                                    // @Version → conflicto si otro escribió

                remaining = remaining.subtract(applied);
            }

            if (remaining.signum() > 0) {
                credits.addCredit(p.getOrgId(), p.getBoardId(), p.getUnitId(), remaining);
            }
        }
        return p;
    }

    /**
     * S1-10: transición atómica PENDING → RECONCILED/REJECTED; 409 si otro proceso ganó.
     * S5-01: al rechazar se guardan {@code rejectionReason} (ya validado) y {@code rejectedBy} (sub) en el mismo update.
     */
    Payment claim(String id, boolean approve, String rejectionReason, String reconciledBy) {
        Instant now = calendar.now();
        Query q = new Query(Criteria.where("id").is(id).orOperator(
                Criteria.where("reconciliationStatus").is(ReconciliationStatus.PENDING.name()),
                Criteria.where("reconciliationStatus").is(null)));
        Update u = new Update()
                .set("reconciliationStatus",
                        (approve ? ReconciliationStatus.RECONCILED : ReconciliationStatus.REJECTED).name())
                .set("reconciledBy", reconciledBy)
                .set("reconciledAt", now)
                .set("updatedAt", now);
        if (!approve) {
            u.set("rejectionReason", rejectionReason).set("rejectedBy", reconciledBy);
        }
        Payment claimed = mongo.findAndModify(q, u, FindAndModifyOptions.options().returnNew(true), Payment.class);
        if (claimed == null) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "El pago ya fue procesado por otra operación");
        }
        return claimed;
    }

    private static BigDecimal scale(BigDecimal v) {
        return v.setScale(2, RoundingMode.HALF_UP);
    }
}
