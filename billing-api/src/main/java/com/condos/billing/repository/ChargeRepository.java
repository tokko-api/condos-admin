package com.condos.billing.repository;

import com.condos.billing.model.Charge;
import com.condos.billing.model.ChargeStatus;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.mongodb.repository.MongoRepository;

import java.util.Optional;

public interface ChargeRepository extends MongoRepository<Charge, String> {
    // S1-04: toda consulta de listado lleva orgId como criterio (defensa en profundidad)
    Page<Charge> findByOrgIdAndUnitId(String orgId, String unitId, Pageable pageable);
    Page<Charge> findByOrgIdAndUnitIdAndStatus(String orgId, String unitId, ChargeStatus status, Pageable pageable);

    Page<Charge> findByOrgIdAndBoardId(String orgId, String boardId, Pageable pageable);
    Page<Charge> findByOrgIdAndBoardIdAndStatus(String orgId, String boardId, ChargeStatus status, Pageable pageable);

    Optional<Charge> findByUnitIdAndFeeScheduleIdAndPeriod(String unitId, String feeScheduleId, String period);

    java.util.List<Charge> findByOrgIdAndPeriod(String orgId, String period);
}
