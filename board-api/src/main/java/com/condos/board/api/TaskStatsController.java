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

    public TaskStatsController(TaskStatsService svc) {
        this.svc = svc;
    }

    @PreAuthorize(STAFF_REPORTS)
    @GetMapping("/open-count")
    public CountRes open(@RequestParam String orgId) {
        return svc.openCount(orgId);
    }

    @PreAuthorize(STAFF_REPORTS)
    @GetMapping("/overdue-count")
    public CountRes overdue(@RequestParam String orgId) {
        return svc.overdueCount(orgId);
    }

    @PreAuthorize(STAFF_REPORTS)
    @GetMapping("/done-last-30d")
    public CountRes done30d(@RequestParam String orgId) {
        return svc.doneLast30d(orgId);
    }

    @PreAuthorize(STAFF_REPORTS)
    @GetMapping("/by-day")
    public List<DayRes> byDay(
            @RequestParam String orgId,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to
    ) {
        return svc.byDay(orgId, from, to);
    }

    @PreAuthorize(STAFF_REPORTS)
    @GetMapping("/by-board")
    public List<BoardRes> byBoard(
            @RequestParam String orgId,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to
    ) {
        return svc.byBoard(orgId, from, to);
    }
}