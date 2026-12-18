package com.condos.board.api;

import com.condos.board.payment.PaymentInfoRequest;
import com.condos.board.payment.PaymentInfoService;
import com.condos.board.model.Board;
import com.condos.board.model.Unit;
import com.condos.board.model.UnitStatus;
import com.condos.board.repository.*;
import com.condos.board.security.JwtAuth;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;

import java.util.List;
import java.util.Optional;

import static com.condos.board.api.BoardControllersSecurityTest.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * S3-04 (D8, QA-S3-04f/g): matriz de escritura y lectura con los @PreAuthorize reales.
 * Escritura: solo ADMINISTRADOR de la org del board o SUPERADMIN. Lectura: staff de la org, residente activo de
 * ESE board o SUPERADMIN.
 */
@SpringJUnitConfig(PaymentInfoSecurityTest.Cfg.class)
class PaymentInfoSecurityTest {

    @Configuration
    @EnableMethodSecurity
    @Import(BoardPaymentInfoController.class)
    static class Cfg {
        @Bean BoardRepository boardRepository() { return mock(BoardRepository.class); }
        @Bean UnitRepository unitRepository() { return mock(UnitRepository.class); }
        @Bean PaymentInfoService paymentInfoService() { return mock(PaymentInfoService.class); }

        @Bean
        JwtAuth jwtAuth(BoardRepository b, UnitRepository u) {
            return new JwtAuth(b, mock(TaskRepository.class), u, mock(AmenityRepository.class),
                    mock(ReservationRepository.class), mock(AnnouncementRepository.class));
        }
    }

    @Autowired BoardPaymentInfoController ctl;
    @Autowired BoardRepository boards;
    @Autowired UnitRepository units;
    @Autowired PaymentInfoService service;
    final HttpServletRequest http = mock(HttpServletRequest.class);
    final PaymentInfoRequest body = new PaymentInfoRequest("BBVA", "Titular", "012180000000000015", null);

    @BeforeEach
    void data() {
        reset(boards, units, service);
        var a1 = new Board(); a1.id = "A1"; a1.orgId = "A"; a1.supervisorUserId = "sup"; // S7-01
        var a2 = new Board(); a2.id = "A2"; a2.orgId = "A";
        when(boards.findById("A1")).thenReturn(Optional.of(a1));
        when(boards.findById("A2")).thenReturn(Optional.of(a2));
        when(boards.findById("NOPE")).thenReturn(Optional.empty());
        Unit u = Unit.newUnit("A", "A1", "Torre A-302", null, "res", null);
        when(units.findByBoardIdAndResidentUserIdAndStatus(anyString(), anyString(), any())).thenReturn(List.of());
        when(units.findByBoardIdAndResidentUserIdAndStatus("A1", "res", UnitStatus.ACTIVE)).thenReturn(List.of(u));
    }

    @AfterEach
    void clear() { SecurityContextHolder.clearContext(); }

    private void put(Authentication a, String board, boolean allowed) {
        login(a);
        if (allowed) assertAllowed(() -> ctl.put(board, body, a, http));
        else assertDenied(() -> ctl.put(board, body, a, http));
    }

    private void get(Authentication a, String board, boolean allowed) {
        login(a);
        if (allowed) assertAllowed(() -> ctl.get(board, a));
        else assertDenied(() -> ctl.get(board, a));
    }

    @Test
    void writeMatrixD8() {
        put(auth("adm", "A", "ADMINISTRADOR"), "A1", true);
        put(auth("root", ROOT, "SUPERADMIN"), "A1", true);
        put(auth("sup", "A", "SUPERVISOR"), "A1", false);
        put(auth("op", "A", "OPERATIVO"), "A1", false);
        put(auth("res", "A", "CONDOMINO"), "A1", false);
        put(auth("admB", "B", "ADMINISTRADOR"), "A1", false);
        put(auth("adm", "A", "ADMINISTRADOR"), "NOPE", false);
        // admin en B y condómino en A no escribe en A
        put(auth("mix", "B", "ADMINISTRADOR", "A", "CONDOMINO"), "A1", false);
        verify(service, times(2)).put(any(), eq("A1"), any(), any(), any());
    }

    @Test
    void readMatrix() {
        get(auth("adm", "A", "ADMINISTRADOR"), "A1", true);
        get(auth("sup", "A", "SUPERVISOR"), "A1", true);
        get(auth("sup", "A", "SUPERVISOR"), "A2", false);   // S7-01: board de la org no asignado
        get(auth("op", "A", "OPERATIVO"), "A1", true);
        get(auth("root", ROOT, "SUPERADMIN"), "A1", true);
        get(auth("res", "A", "CONDOMINO"), "A1", true);
        get(auth("res", "A", "CONDOMINO"), "A2", false);   // otro board de la misma org
        get(auth("other", "A", "CONDOMINO"), "A1", false); // condómino sin unidad en el board
        get(auth("admB", "B", "ADMINISTRADOR"), "A1", false);
        get(auth("res", "A", "CONDOMINO"), "NOPE", false);
    }

    @Test
    void recentChangesMatrix() {
        java.util.function.BiConsumer<org.springframework.security.core.Authentication, Boolean> check = (a, ok) -> {
            login(a);
            if (ok) assertAllowed(() -> ctl.recentChanges("A", org.springframework.security.core.context.SecurityContextHolder.getContext().getAuthentication())); else assertDenied(() -> ctl.recentChanges("A", org.springframework.security.core.context.SecurityContextHolder.getContext().getAuthentication()));
        };
        check.accept(auth("adm", "A", "ADMINISTRADOR"), true);
        check.accept(auth("sup", "A", "SUPERVISOR"), true);
        check.accept(auth("root", ROOT, "SUPERADMIN"), true);
        check.accept(auth("op", "A", "OPERATIVO"), false);
        check.accept(auth("res", "A", "CONDOMINO"), false);
        check.accept(auth("admB", "B", "ADMINISTRADOR"), false);
    }
}
