package com.condos.billing.repository;

import com.condos.billing.model.Payment;
import com.condos.billing.model.ReconciliationStatus;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.mongodb.repository.MongoRepository;

public interface PaymentRepository extends MongoRepository<Payment, String> {
    // S1-04: toda consulta de listado lleva orgId como criterio
    Page<Payment> findByOrgIdAndUnitId(String orgId, String unitId, Pageable pageable);
    Page<Payment> findByOrgIdAndUnitIdAndReconciliationStatus(String orgId, String unitId, ReconciliationStatus status, Pageable pageable);

    Page<Payment> findByOrgIdAndBoardId(String orgId, String boardId, Pageable pageable);
    Page<Payment> findByOrgIdAndBoardIdAndReconciliationStatus(String orgId, String boardId, ReconciliationStatus status, Pageable pageable);
}
