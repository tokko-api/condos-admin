package com.condos.board.repository;

import com.condos.board.model.Unit;
import com.condos.board.model.UnitStatus;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.mongodb.repository.MongoRepository;
import org.springframework.data.mongodb.repository.Query;

import java.util.List;

public interface UnitRepository extends MongoRepository<Unit, String> {

    Page<Unit> findByBoardId(String boardId, Pageable pageable);

    /**
     * S10-03 (ARQ-68): unidades a las que {@code userId} tiene acceso ({@code residentUserIds} contiene el id). Mientras
     * exista algún documento sin migrar, también se lee el campo viejo {@code residentUserId} (sin lista).
     */
    @Query("{ '$or': [ { 'residentUserIds': ?0 }, { 'residentUserId': ?0, 'residentUserIds': { '$exists': false } } ] }")
    List<Unit> findByResidentUserId(String userId);

    /** S3-04 / S10-03: unidades del board con ese estado a las que el usuario tiene acceso (referencia de pago). */
    @Query("{ 'boardId': ?0, 'status': ?2, '$or': [ { 'residentUserIds': ?1 }, { 'residentUserId': ?1, 'residentUserIds': { '$exists': false } } ] }")
    List<Unit> findByBoardIdAndResidentUserIdAndStatus(String boardId, String userId, UnitStatus status);

    Page<Unit> findByBoardIdAndStatus(String boardId, UnitStatus status, Pageable pageable);

    Page<Unit> findByBoardIdAndIdentifierRegexIgnoreCase(String boardId, String q, Pageable pageable);

    Page<Unit> findByBoardIdAndStatusAndIdentifierRegexIgnoreCase(
            String boardId, UnitStatus status, String q, Pageable pageable);

    long countByBoardIdAndStatus(String boardId, UnitStatus status);
}
