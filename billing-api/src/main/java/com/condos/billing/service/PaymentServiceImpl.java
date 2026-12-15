package com.condos.billing.service;

import com.condos.billing.api.dto.BulkResultRow;
import com.condos.billing.model.*;
import com.condos.billing.repository.ChargeRepository;
import com.condos.billing.repository.PaymentRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.FindAndModifyOptions;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

@Slf4j
@Service
@RequiredArgsConstructor
public class PaymentServiceImpl implements PaymentService {

    private final PaymentRepository payments;
    private final ChargeRepository charges;
    private final CreditService credits;
    private final MongoTemplate mongo;

    @Override
    public Payment create(String orgId, String boardId, String unitId, List<String> chargeIds,
                           BigDecimal amount, PaymentMethod method, String receiptFileId) {
        // valida que los cargos existan y pertenezcan a la misma unidad
        for (String chargeId : chargeIds) {
            Charge c = charges.findById(chargeId)
                    .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "charge not found: " + chargeId));
            if (!unitId.equals(c.getUnitId())) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                        "El cargo " + chargeId + " no pertenece a la unidad " + unitId);
            }
        }
        Payment p = Payment.newPayment(orgId, boardId, unitId, chargeIds, amount, method, receiptFileId);
        return payments.save(p);
    }

    @Override
    public Optional<Payment> get(String id) {
        return payments.findById(id);
    }

    @Override
    public Payment reconcile(String id, boolean approve, String reconciledBy) {
        Payment p = payments.findById(id)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "payment not found: " + id));

        // S1-05 / QA-B1: idempotencia. Solo se procesan pagos PENDING; la
        // verificación ocurre ANTES de cualquier escritura (Payment, Charge, UnitCredit).
        // La reversión de un pago conciliado es una historia aparte (backlog).
        ensurePending(p);

        // S1-10 / S1-SEC-04: "reclamo" atómico del pago. Un único findAndModify
        // con criterio reconciliationStatus ∈ {PENDING, null}: si dos
        // conciliaciones corren a la vez, solo una encuentra el documento en
        // PENDING; la otra recibe null → 409 y no toca cargos ni saldo a favor.
        // (Se evita @Version: los documentos existentes no tienen ese campo y
        // Spring Data los trataría como nuevos al guardarlos.)
        p = claim(id, approve, reconciledBy);

        // Un pago conciliado se reparte entre los cargos que cubre (los más
        // próximos a vencer primero), sin exceder nunca lo que cada cargo
        // debe. Cada cargo queda PARTIALLY_PAID o PAID según cuánto se le
        // haya aplicado en total (puede recibir aportes de varios pagos). Lo
        // que sobra después de cubrir todos los cargos ligados al pago se
        // guarda como saldo a favor de la unidad (RN-PAG-05 ampliada) en vez
        // de perderse en un balance negativo sin explicar.
        if (approve && p.getChargeIds() != null && !p.getChargeIds().isEmpty()) {
            BigDecimal remaining = p.getAmount() != null ? p.getAmount() : BigDecimal.ZERO;

            List<Charge> linkedCharges = p.getChargeIds().stream()
                    .map(charges::findById)
                    .filter(Optional::isPresent)
                    .map(Optional::get)
                    .sorted(Comparator.comparing(Charge::getDueDate, Comparator.nullsLast(Comparator.naturalOrder())))
                    .toList();

            for (Charge c : linkedCharges) {
                if (remaining.signum() <= 0) break;

                BigDecimal chargeAmount = c.getAmount() != null ? c.getAmount() : BigDecimal.ZERO;
                BigDecimal already = c.getPaidAmount() != null ? c.getPaidAmount() : BigDecimal.ZERO;
                BigDecimal due = chargeAmount.subtract(already);
                if (due.signum() <= 0) continue; // ya estaba cubierto por pagos anteriores

                BigDecimal applied = remaining.min(due);
                BigDecimal newPaid = already.add(applied);

                c.setPaidAmount(newPaid);
                c.setStatus(newPaid.compareTo(chargeAmount) >= 0 ? ChargeStatus.PAID : ChargeStatus.PARTIALLY_PAID);
                c.setUpdatedAt(Instant.now());
                charges.save(c);

                remaining = remaining.subtract(applied);
            }

            if (remaining.signum() > 0) {
                credits.addCredit(p.getOrgId(), p.getBoardId(), p.getUnitId(), remaining);
            }
        }

        return p;
    }

    @Override
    public List<BulkResultRow> bulkReconcile(String orgId, List<String> paymentIds, boolean approve, String reconciledBy) {
        List<BulkResultRow> results = new ArrayList<>();
        for (String id : paymentIds) {
            try {
                Payment p = payments.findById(id).orElse(null);
                if (p == null) {
                    results.add(BulkResultRow.error(id, "Pago no encontrado"));
                    continue;
                }
                if (!Objects.equals(orgId, p.getOrgId())) {
                    results.add(BulkResultRow.error(id, "El pago no pertenece a esta organización"));
                    continue;
                }
                if (!isPending(p)) {
                    results.add(BulkResultRow.error(id, alreadyProcessedMessage(p)));
                    continue;
                }
                reconcile(id, approve, reconciledBy);
                results.add(BulkResultRow.ok(id, approve ? "Conciliado" : "Rechazado", id, null));
            } catch (ResponseStatusException e) {
                // error de negocio controlado (409, 404…): su mensaje es seguro de mostrar
                results.add(BulkResultRow.error(id, e.getReason()));
            } catch (Exception e) {
                // QA-B17: todo catch-all loguea con stacktrace y responde un mensaje genérico
                log.error("Unhandled exception", e);
                results.add(BulkResultRow.error(id, "Error inesperado al procesar el pago"));
            }
        }
        return results;
    }

    @Override
    public Page<Payment> listByUnit(String orgId, String unitId, ReconciliationStatus status, int page, int size, String sortBy, Sort.Direction dir) {
        var pageable = PageRequest.of(page, size, Sort.by(dir, defaultSort(sortBy)));
        return status != null
                ? payments.findByOrgIdAndUnitIdAndReconciliationStatus(orgId, unitId, status, pageable)
                : payments.findByOrgIdAndUnitId(orgId, unitId, pageable);
    }

    @Override
    public Page<Payment> listByBoard(String orgId, String boardId, ReconciliationStatus status, int page, int size, String sortBy, Sort.Direction dir) {
        var pageable = PageRequest.of(page, size, Sort.by(dir, defaultSort(sortBy)));
        return status != null
                ? payments.findByOrgIdAndBoardIdAndReconciliationStatus(orgId, boardId, status, pageable)
                : payments.findByOrgIdAndBoardId(orgId, boardId, pageable);
    }

    /** S1-10: transición atómica PENDING → RECONCILED/REJECTED; 409 si otro proceso ganó. */
    private Payment claim(String id, boolean approve, String reconciledBy) {
        Instant now = Instant.now();
        Query q = new Query(Criteria.where("id").is(id).orOperator(
                Criteria.where("reconciliationStatus").is(ReconciliationStatus.PENDING.name()),
                Criteria.where("reconciliationStatus").is(null)));
        Update u = new Update()
                .set("reconciliationStatus",
                        (approve ? ReconciliationStatus.RECONCILED : ReconciliationStatus.REJECTED).name())
                .set("reconciledBy", reconciledBy)
                .set("reconciledAt", now)
                .set("updatedAt", now);
        Payment claimed = mongo.findAndModify(q, u, FindAndModifyOptions.options().returnNew(true), Payment.class);
        if (claimed == null) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "El pago ya fue procesado por otra operación");
        }
        return claimed;
    }

    /** S1-05: lanza 409 si el pago ya fue conciliado o rechazado. */
    private static void ensurePending(Payment p) {
        if (!isPending(p)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, alreadyProcessedMessage(p));
        }
    }

    /** null se trata como PENDING (documentos legados sin estado). */
    private static boolean isPending(Payment p) {
        return p.getReconciliationStatus() == null || p.getReconciliationStatus() == ReconciliationStatus.PENDING;
    }

    private static String alreadyProcessedMessage(Payment p) {
        return p.getReconciliationStatus() == ReconciliationStatus.REJECTED
                ? "El pago ya fue rechazado"
                : "El pago ya fue conciliado";
    }

    private String defaultSort(String sortBy) {
        return (sortBy == null || sortBy.isBlank()) ? "createdAt" : sortBy;
    }
}
