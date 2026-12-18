package com.condos.billing.service;

import com.condos.billing.api.dto.BulkResultRow;
import com.condos.billing.model.Payment;
import com.condos.billing.model.PaymentMethod;
import com.condos.billing.model.ReconciliationStatus;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Sort;

import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;

public interface PaymentService {

    Payment create(String orgId, String boardId, String unitId, List<String> chargeIds,
                    BigDecimal amount, PaymentMethod method, String receiptFileId);

    Optional<Payment> get(String id);

    /** S5-01: {@code rejectionReason} obligatorio con {@code approve=false} (400 si no cumple {@link RejectionReason}). */
    Payment reconcile(String id, boolean approve, String rejectionReason, String reconciledBy);

    /** Conciliar sin motivo (aprobación). Rechazar por aquí da 400: el motivo es obligatorio. */
    default Payment reconcile(String id, boolean approve, String reconciledBy) {
        return reconcile(id, approve, null, reconciledBy);
    }

    /** Concilia/rechaza varios pagos en lote, validando que cada uno pertenezca a orgId. Nunca lanza: reporta error por fila. */
    /** S5-01: con {@code approve=false} el motivo se valida una vez y se aplica a todos los pagos. */
    List<BulkResultRow> bulkReconcile(String orgId, List<String> paymentIds, boolean approve, String rejectionReason,
                                      String reconciledBy);

    default List<BulkResultRow> bulkReconcile(String orgId, List<String> paymentIds, boolean approve, String reconciledBy) {
        return bulkReconcile(orgId, paymentIds, approve, null, reconciledBy);
    }

    Page<Payment> listByUnit(String orgId, String unitId, ReconciliationStatus status, int page, int size, String sortBy, Sort.Direction dir);

    Page<Payment> listByBoard(String orgId, String boardId, ReconciliationStatus status, int page, int size, String sortBy, Sort.Direction dir);
}
