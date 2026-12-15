package com.condos.board.api.internal;

import com.condos.board.files.FileKey;
import com.condos.board.model.BoardStatus;
import com.condos.board.model.UnitStatus;
import com.condos.board.repository.BoardRepository;
import com.condos.board.repository.UnitRepository;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;

/**
 * S2-06 (A5): endpoint INTERNO para que el job de billing obtenga las unidades de un board sin usuario.
 * Solo red de Docker (Traefik no enruta {@code /internal}); {@code X-Internal-Secret = INTERNAL_BOARD_SECRET}
 * lo valida {@code InternalSecretFilter} antes de llegar aquí. Respuesta SIN datos personales:
 * {@code {boardId, orgId, active, units:[{id, active}]}}.
 */
@RestController
@RequestMapping("/internal/boards")
public class InternalUnitsController {

    static final int MAX_UNITS = 5_000;

    public record UnitRef(String id, boolean active) {}
    public record BoardUnits(String boardId, String orgId, boolean active, List<UnitRef> units) {}

    private final BoardRepository boards;
    private final UnitRepository units;

    public InternalUnitsController(BoardRepository boards, UnitRepository units) {
        this.boards = boards;
        this.units = units;
    }

    @GetMapping("/{boardId}/units")
    public BoardUnits units(@PathVariable String boardId) {
        if (!FileKey.isObjectId(boardId)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "boardId inválido");
        }
        var board = boards.findById(boardId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "board not found"));
        var list = units.findByBoardId(boardId, PageRequest.of(0, MAX_UNITS)).getContent().stream()
                .map(u -> new UnitRef(u.getId(), u.getStatus() == UnitStatus.ACTIVE))
                .toList();
        return new BoardUnits(board.id, board.orgId, board.status == BoardStatus.ACTIVE, list);
    }
}
