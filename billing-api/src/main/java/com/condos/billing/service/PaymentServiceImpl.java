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
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

@Slf4j
@Service
@RequiredArgsConstructor
public class PaymentServiceImpl implements PaymentService {

    private final PaymentRepository payments;
    private final ChargeRepository charges;
    private final ReconciliationTx tx;
    private final com.condos.billing.time.BusinessCalendar calendar; // S2-05
    private final ConcurrencyRetry retry = new ConcurrencyRetry();

    @Override
    public Payment create(String orgId, String boardId, String unitId, List<String> chargeIds,
                           BigDecimal amount, PaymentMethod method, String receiptFileId) {
        // S2-04: el comprobante debe ser una key emitida por board-api para esta org y unidad
        ReceiptKeys.requirePaymentReceipt(orgId, unitId, receiptFileId);
        // valida que los cargos existan y pertenezcan a la misma unidad
        for (String chargeId : chargeIds) {
            Charge c = charges.findById(chargeId)
                    .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "charge not found: " + chargeId));
            if (!unitId.equals(c.getUnitId())) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                        "El cargo " + chargeId + " no pertenece a la unidad " + unitId);
            }
        }
        Payment p = Payment.newPayment(orgId, boardId, unitId, chargeIds, amount, method, receiptFileId,
                calendar.now());
        return payments.save(p);
    }

    @Override
    public Optional<Payment> get(String id) {
        return payments.findById(id);
    }

    @Override
    public Payment reconcile(String id, boolean approve, String rejectionReason, String reconciledBy) {
        // S5-01: rechazar exige motivo válido (400) ANTES de leer o escribir nada.
        String reason = approve ? null : RejectionReason.validate(rejectionReason);
        Payment p = payments.findById(id)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "payment not found: " + id));

        // S1-05 / QA-B1: idempotencia. Solo se procesan pagos PENDING; la verificación ocurre ANTES de
        // cualquier escritura. La reversión de un pago conciliado es una historia aparte (backlog).
        ensurePending(p);

        // S2-03 (ARQ-01): claim + abonos + crédito en UNA transacción (ReconciliationTx, vía proxy).
        // Los reintentos ante conflictos (@Version, llave duplicada, errores transitorios) van aquí,
        // FUERA de la transacción. Si se agotan: 409 genérico, la transacción revirtió y el pago sigue
        // PENDING (reprocesable). La autorización ya se evaluó en el controller y no se re-evalúa.
        try {
            Payment done = retry.run(() -> tx.reconcile(id, approve, reason, reconciledBy));
            if (!approve) {
                // S5-01: sin datos personales ni el texto del motivo en el log.
                log.info("Pago rechazado con motivo; paymentId={} rejectedBy={}", id, reconciledBy);
            }
            return done;
        } catch (ConcurrencyRetry.ExhaustedException ex) {
            log.warn("Conciliación con conflicto de concurrencia tras {} intentos; paymentId={}",
                    ConcurrencyRetry.MAX_ATTEMPTS, id);
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "No se pudo conciliar por una operación simultánea; intenta de nuevo");
        }
    }

    @Override
    public List<BulkResultRow> bulkReconcile(String orgId, List<String> paymentIds, boolean approve,
                                             String rejectionReason, String reconciledBy) {
        String reason = approve ? null : RejectionReason.validate(rejectionReason); // S5-01: 400 para todo el lote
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
                reconcile(id, approve, reason, reconciledBy);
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
