package com.condos.board.api;

import com.condos.board.api.dto.CreateUnitRequest;
import com.condos.board.api.dto.UnitResponse;
import com.condos.board.api.dto.UnitStatusReq;
import com.condos.board.api.dto.UpdateUnitRequest;
import com.condos.board.security.JwtAuth;
import com.condos.board.service.BoardService;
import com.condos.board.service.UnitService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/condos/api/board")
@RequiredArgsConstructor
public class UnitController {

    private final UnitService units;
    private final BoardService boards; // para resolver orgId del board al crear
    private final JwtAuth jwtAuth;     // S10-03: dar acceso al crear solo ADMINISTRADOR/SUPERVISOR

    // ======== CREATE ========
    @PostMapping("/boards/{boardId}/units")
    @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize("""
        @jwtAuth.isSuperadmin(authentication) or
        @jwtAuth.hasAccessToBoard(authentication, #boardId, {'ADMINISTRADOR','SUPERVISOR','OPERATIVO'})
    """)
    public UnitResponse create(@PathVariable String boardId,
                                @Valid @RequestBody CreateUnitRequest req, Authentication authentication) {
        // S10-03 (ARQ-68): el OPERATIVO puede dar de alta la unidad, pero no darle acceso a nadie
        if (req.residentUserId() != null && !req.residentUserId().isBlank() && !jwtAuth.isSuperadmin(authentication)
                && !jwtAuth.hasAccessToBoard(authentication, boardId, java.util.List.of("ADMINISTRADOR", "SUPERVISOR"))) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }
        var board = boards.get(boardId).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        var u = units.create(board.orgId, boardId, req.identifier(), req.ownerName(),
                req.residentUserId(), req.coefficient(), Boolean.TRUE.equals(req.committeeMember()));
        return UnitResponse.from(u);
    }

    // ======== LIST by board (colonia) ========
    @GetMapping("/boards/{boardId}/units")
    @PreAuthorize("""
        @jwtAuth.isSuperadmin(authentication) or
        @jwtAuth.hasAccessToBoard(authentication, #boardId, {'ADMINISTRADOR','SUPERVISOR','OPERATIVO'})
    """)
    public Page<UnitResponse> list(@PathVariable String boardId,
                                    @RequestParam(required = false) String q,
                                    @RequestParam(defaultValue = "0") int page,
                                    @RequestParam(defaultValue = "50") int size,
                                    @RequestParam(defaultValue = "identifier") String sortBy,
                                    @RequestParam(defaultValue = "ASC") Sort.Direction dir,
                                    @RequestParam(defaultValue = "false") boolean includeInactive) {
        var result = units.list(boardId, q, includeInactive, page, size, sortBy, dir);
        return result.map(UnitResponse::from);
    }

    // ======== READ ONE ========
    @GetMapping("/units/{id}")
    @PreAuthorize("""
        @jwtAuth.isSuperadmin(authentication) or
        @jwtAuth.hasAccessToUnit(authentication, #id, {'ADMINISTRADOR','SUPERVISOR','OPERATIVO'}) or
        @jwtAuth.isResidentOfUnit(authentication, #id)
    """)
    public UnitResponse get(@PathVariable String id) {
        var u = units.get(id).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        return UnitResponse.from(u);
    }

    // ======== MY UNITS (condomino) ========
    @GetMapping("/units/mine")
    public java.util.List<UnitResponse> mine(Authentication authentication) {
        return units.listMine(authentication.getName()).stream().map(UnitResponse::from).toList();
    }

    // ======== UPDATE ========
    @PutMapping("/units/{id}")
    @PreAuthorize("""
        @jwtAuth.isSuperadmin(authentication) or
        @jwtAuth.hasAccessToUnit(authentication, #id, {'ADMINISTRADOR','SUPERVISOR'})
    """)
    public UnitResponse update(@PathVariable String id, @Valid @RequestBody UpdateUnitRequest req) {
        var u = units.update(id, req.identifier(), req.ownerName(), req.residentUserId(), req.coefficient(),
                req.committeeMember());
        return UnitResponse.from(u);
    }

    // ======== PERSONAS CON ACCESO (S10-03, ARQ-68) ========
    public record ResidentReq(String userId) {}

    /** Da acceso a la unidad a una cuenta CONDOMINO de la misma org. 409 si ya hay 4 o ya lo tiene; 400 si no es condómino. */
    @PostMapping("/units/{id}/residents")
    @PreAuthorize("""
        @jwtAuth.isSuperadmin(authentication) or
        @jwtAuth.hasAccessToUnit(authentication, #id, {'ADMINISTRADOR','SUPERVISOR'})
    """)
    public UnitResponse addResident(@PathVariable String id, @RequestBody ResidentReq req) {
        return UnitResponse.from(units.addResident(id, req == null ? null : req.userId()));
    }

    /** Retira el acceso a la unidad (la cuenta no se borra). 404 si esa persona no lo tenía. */
    @DeleteMapping("/units/{id}/residents/{userId}")
    @PreAuthorize("""
        @jwtAuth.isSuperadmin(authentication) or
        @jwtAuth.hasAccessToUnit(authentication, #id, {'ADMINISTRADOR','SUPERVISOR'})
    """)
    public UnitResponse removeResident(@PathVariable String id, @PathVariable String userId) {
        return UnitResponse.from(units.removeResident(id, userId));
    }

    // ======== CHANGE STATUS (alta/baja de casa) ========
    @PatchMapping("/units/{id}/status")
    @PreAuthorize("""
        @jwtAuth.isSuperadmin(authentication) or
        @jwtAuth.hasAccessToUnit(authentication, #id, {'ADMINISTRADOR','SUPERVISOR','OPERATIVO'})
    """)
    public UnitResponse changeStatus(@PathVariable String id, @RequestBody UnitStatusReq req) {
        var u = units.changeStatus(id, req.status());
        return UnitResponse.from(u);
    }

    // ======== Simple Handlers ========
    @ExceptionHandler(java.util.NoSuchElementException.class)
    @ResponseStatus(HttpStatus.NOT_FOUND)
    public java.util.Map<String, Object> onNotFound(RuntimeException ex) {
        return java.util.Map.of("error", "not_found", "message", ex.getMessage());
    }
}
