package com.condos.board.repository;

import com.condos.board.model.Unit;
import com.condos.board.model.UnitStatus;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.mongodb.repository.MongoRepository;

import java.util.List;

public interface UnitRepository extends MongoRepository<Unit, String> {

    Page<Unit> findByBoardId(String boardId, Pageable pageable);

    List<Unit> findByResidentUserId(String residentUserId);

    /** S3-04: ¿el usuario es residente ACTIVO de alguna unidad de este board? */
    boolean existsByBoardIdAndResidentUserIdAndStatus(String boardId, String residentUserId, UnitStatus status);

    /** S3-04: unidades del solicitante en el board (para calcular su referencia de pago). */
    List<Unit> findByBoardIdAndResidentUserIdAndStatus(String boardId, String residentUserId, UnitStatus status);

    Page<Unit> findByBoardIdAndStatus(String boardId, UnitStatus status, Pageable pageable);

    Page<Unit> findByBoardIdAndIdentifierRegexIgnoreCase(String boardId, String q, Pageable pageable);

    Page<Unit> findByBoardIdAndStatusAndIdentifierRegexIgnoreCase(
            String boardId, UnitStatus status, String q, Pageable pageable);

    long countByBoardIdAndStatus(String boardId, UnitStatus status);
}
