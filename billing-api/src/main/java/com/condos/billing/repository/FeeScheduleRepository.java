package com.condos.billing.repository;

import com.condos.billing.model.FeeSchedule;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.mongodb.repository.MongoRepository;

import java.util.List;

public interface FeeScheduleRepository extends MongoRepository<FeeSchedule, String> {
    // S1-04: consultas con orgId como criterio
    Page<FeeSchedule> findByOrgIdAndBoardId(String orgId, String boardId, Pageable pageable);
    List<FeeSchedule> findByOrgIdAndBoardIdAndActiveTrue(String orgId, String boardId);

    /** S2-06: todas las cuotas activas (el job agrupa por (orgId, boardId)). */
    List<FeeSchedule> findByActiveTrue();
}
