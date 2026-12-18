package com.condos.board.api;

import com.condos.board.stats.TaskStatsService;
import com.condos.board.stats.dto.BoardRes;
import com.condos.board.stats.dto.CountRes;
import com.condos.board.stats.dto.DayRes;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDate;
import java.util.List;

@RestController
@RequestMapping("/condos/api/board/tasks/stats")
public class TaskStatsController {

    /**
     * S3-12 (SEC-10): el orgId del request es solo un selector; se exige ADMINISTRADOR o SUPERVISOR en esa org
     * del JWT (o SUPERADMIN). Ninguna pantalla de OPERATIVO/CONDOMINO usa estos endpoints.
     */
    static final String STAFF_REPORTS =
            "@jwtAuth.isSuperadmin(authentication) or @jwtAuth.hasRoleInOrg(authentication, #orgId, {'ADMINISTRADOR','SUPERVISOR'})";

    private final TaskStatsService svc;
    private final com.condos.board.security.JwtAuth jwtAuth;

    public TaskStatsController(TaskStatsService svc, com.condos.board.security.JwtAuth jwtAuth) {
        this.svc = svc;
        this.jwtAuth = jwtAuth;
    }

    /** S7-01 (ARQ-39b): null = toda la org; SUPERVISOR = solo sus boards asignados. */
    private java.util.Set<String> scope(org.springframework.security.core.Authentication auth, String orgId) {
        return jwtAuth.supervisorBoardScope(auth, orgId);
    }

    @PreAuthorize(STAFF_REPORTS)
    @GetMapping("/open-count")
    public CountRes open(@RequestParam String orgId, org.springframework.security.core.Authentication authentication) {
        return svc.openCount(orgId, scope(authentication, orgId));
    }

    @PreAuthorize(STAFF_REPORTS)
    @GetMapping("/overdue-count")
    public CountRes overdue(@RequestParam String orgId, org.springframework.security.core.Authentication authentication) {
        return svc.overdueCount(orgId, scope(authentication, orgId));
    }

    @PreAuthorize(STAFF_REPORTS)
    @GetMapping("/done-last-30d")
    public CountRes done30d(@RequestParam String orgId, org.springframework.security.core.Authentication authentication) {
        return svc.doneLast30d(orgId, scope(authentication, orgId));
    }

    @PreAuthorize(STAFF_REPORTS)
    @GetMapping("/by-day")
    public List<DayRes> byDay(
            @RequestParam String orgId,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
            org.springframework.security.core.Authentication authentication
    ) {
        return svc.byDay(orgId, from, to, scope(authentication, orgId));
    }

    @PreAuthorize(STAFF_REPORTS)
    @GetMapping("/by-board")
    public List<BoardRes> byBoard(
            @RequestParam String orgId,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
            org.springframework.security.core.Authentication authentication
    ) {
        return svc.byBoard(orgId, from, to, scope(authentication, orgId));
    }
}