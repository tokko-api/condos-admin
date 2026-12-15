package com.condos.board.api;

import com.condos.board.model.Board;
import com.condos.board.model.Reservation;
import com.condos.board.model.Unit;
import com.condos.board.repository.AmenityRepository;
import com.condos.board.repository.AnnouncementRepository;
import com.condos.board.repository.BoardRepository;
import com.condos.board.repository.ReservationRepository;
import com.condos.board.repository.TaskRepository;
import com.condos.board.repository.UnitRepository;
import com.condos.board.security.JwtAuth;
import com.condos.board.service.BoardService;
import com.condos.board.service.ReservationService;
import com.condos.board.service.TaskService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.fail;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/**
 * Evalúa los @PreAuthorize REALES de board-api (antes de S1-01 no se aplicaban)
 * con un contexto Spring mínimo: @EnableMethodSecurity + bean "jwtAuth" con
 * repositorios mock. "Permitido" = no lanza AccessDeniedException (los servicios
 * son mocks y pueden fallar después de la autorización; eso no importa aquí).
 */
@SpringJUnitConfig(BoardControllersSecurityTest.Cfg.class)
class BoardControllersSecurityTest {

    @Configuration
    @EnableMethodSecurity
    @Import({ReservationController.class, TaskController.class})
    static class Cfg {
        @Bean BoardRepository boardRepository() { return mock(BoardRepository.class); }
        @Bean TaskRepository taskRepository() { return mock(TaskRepository.class); }
        @Bean UnitRepository unitRepository() { return mock(UnitRepository.class); }
        @Bean AmenityRepository amenityRepository() { return mock(AmenityRepository.class); }
        @Bean ReservationRepository reservationRepository() { return mock(ReservationRepository.class); }
        @Bean AnnouncementRepository announcementRepository() { return mock(AnnouncementRepository.class); }
        @Bean ReservationService reservationService() { return mock(ReservationService.class); }
        @Bean TaskService taskService() { return mock(TaskService.class); }
        @Bean BoardService boardService() { return mock(BoardService.class); }

        @Bean
        JwtAuth jwtAuth(BoardRepository b, TaskRepository t, UnitRepository u, AmenityRepository a,
                        ReservationRepository r, AnnouncementRepository an) {
            return new JwtAuth(b, t, u, a, r, an);
        }
    }

    static final String ROOT = "000000000000000000000000";

    @Autowired ReservationController reservations;
    @Autowired TaskController tasks;
    @Autowired BoardRepository boardRepo;
    @Autowired UnitRepository unitRepo;
    @Autowired ReservationRepository reservationRepo;

    static Authentication auth(String userId, String... orgRolePairs) {
        List<Map<String, Object>> orgs = new ArrayList<>();
        List<String> roles = new ArrayList<>();
        for (int i = 0; i < orgRolePairs.length; i += 2) {
            orgs.add(Map.of("orgId", orgRolePairs[i], "role", orgRolePairs[i + 1]));
            roles.add(orgRolePairs[i + 1]);
        }
        var a = new UsernamePasswordAuthenticationToken(userId, null, List.of(new SimpleGrantedAuthority("ROLE_USER")));
        Map<String, Object> details = new HashMap<>();
        details.put("orgs", orgs);
        details.put("roles", roles);
        a.setDetails(details);
        return a;
    }

    static Authentication login(Authentication a) {
        SecurityContextHolder.getContext().setAuthentication(a);
        return a;
    }

    static void assertAllowed(Runnable call) {
        try {
            call.run();
        } catch (AccessDeniedException e) {
            fail("se esperaba acceso permitido, pero fue denegado", e);
        } catch (RuntimeException ignored) {
            // fallo posterior a la autorización (servicio mock): irrelevante para este test
        }
    }

    static void assertDenied(Runnable call) {
        assertThatThrownBy(call::run).isInstanceOf(AccessDeniedException.class);
    }

    @BeforeEach
    void data() {
        reset(boardRepo, unitRepo, reservationRepo);
        var a1 = new Board();
        a1.id = "A1";
        a1.orgId = "A";
        var b1 = new Board();
        b1.id = "B1";
        b1.orgId = "B";
        when(boardRepo.findById("A1")).thenReturn(Optional.of(a1));
        when(boardRepo.findById("B1")).thenReturn(Optional.of(b1));
        when(unitRepo.findByResidentUserId(anyString())).thenReturn(List.of());
        when(unitRepo.findByResidentUserId("res")).thenReturn(List.of(
                Unit.builder().id("A1-1").boardId("A1").orgId("A").residentUserId("res").build()));
        when(reservationRepo.findById("rA")).thenReturn(Optional.of(
                Reservation.builder().id("rA").orgId("A").boardId("A1").requestedBy("res").build()));
    }

    @AfterEach
    void clear() {
        SecurityContextHolder.clearContext();
    }

    // ---------- S1-12 (b): OPERATIVO cancela reservaciones de su org ----------

    @Test
    void operativoOfOrgCanCancelReservation() {
        login(auth("op", "A", "OPERATIVO"));
        assertAllowed(() -> reservations.cancel("rA"));
    }

    @Test
    void operativoOfOtherOrgCannotCancel() {
        login(auth("op", "B", "OPERATIVO"));
        assertDenied(() -> reservations.cancel("rA"));
    }

    @Test
    void requesterCanCancelOtherCondominoCannot() {
        login(auth("res", "A", "CONDOMINO"));
        assertAllowed(() -> reservations.cancel("rA"));
        login(auth("otro", "A", "CONDOMINO"));
        assertDenied(() -> reservations.cancel("rA"));
    }

    // ---------- S1-12 / R5: SUPERADMIN en GET /tasks?orgId ----------

    @Test
    void superadminCanListTasksOfAnyOrg() {
        var root = login(auth("root", ROOT, "SUPERADMIN"));
        assertAllowed(() -> tasks.listByAssignee("A", null, null, null, false, null, 0, 100, "dueDate", null, root));
    }

    @Test
    void staffOfOtherOrgCannotListTasks() {
        var admin = login(auth("adm", "B", "ADMINISTRADOR"));
        assertDenied(() -> tasks.listByAssignee("A", null, null, null, false, null, 0, 100, "dueDate", null, admin));
    }
}
