package com.condos.board.repository;

import com.condos.board.model.Board;
import com.condos.board.model.BoardStatus;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.mongodb.repository.MongoRepository;

public interface BoardRepository extends MongoRepository<Board, String> {
    Page<Board> findByOrgId(String orgId, Pageable pageable);
    Page<Board> findByOrgIdAndStatusNot(String orgId, BoardStatus status, Pageable pageable);

    // S7-01 (ARQ-39b): boards asignados a un SUPERVISOR dentro de su org.
    Page<Board> findByOrgIdAndSupervisorUserId(String orgId, String supervisorUserId, Pageable pageable);
    Page<Board> findByOrgIdAndSupervisorUserIdAndStatusNot(String orgId, String supervisorUserId, BoardStatus status, Pageable pageable);
    java.util.List<Board> findByOrgIdAndSupervisorUserId(String orgId, String supervisorUserId);
}