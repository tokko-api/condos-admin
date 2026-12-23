package com.condos.billing.security;

import com.condos.billing.repository.ChargeRepository;
import com.condos.billing.repository.ExpenseRepository;
import com.condos.billing.repository.FeeScheduleRepository;
import com.condos.billing.repository.PaymentRepository;
import com.condos.billing.service.BoardApiClient;
import com.condos.billing.service.BoardApiClient.BoardRef;
import com.condos.billing.service.BoardApiClient.UnitRef;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;

import static com.condos.billing.security.TestAuth.TOKEN;
import static com.condos.billing.security.TestAuth.auth;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/** S1-04: canAccessBoard / canAccessUnit / isResidentOfBoard con BoardApiClient mockeado. */
class JwtAuthBoardAccessTest {

    static final List<String> STAFF = List.of("ADMINISTRADOR", "SUPERVISOR", "OPERATIVO");

    private BoardApiClient boardApi;
    private JwtAuth jwtAuth;

    @BeforeEach
    void setUp() {
        boardApi = mock(BoardApiClient.class);
        jwtAuth = new JwtAuth(mock(FeeScheduleRepository.class), mock(ChargeRepository.class),
                mock(PaymentRepository.class), mock(ExpenseRepository.class), boardApi);
        when(boardApi.getBoard("A1", TOKEN)).thenReturn(new BoardRef("A1", "A"));
        when(boardApi.getBoard("B1", TOKEN)).thenReturn(new BoardRef("B1", "B"));
        when(boardApi.getUnit("A1-1", TOKEN)).thenReturn(new UnitRef("A1-1", "101", "res", "A1", "A"));
        when(boardApi.getUnit("B1-1", TOKEN)).thenReturn(new UnitRef("B1-1", "101", "res", "B1", "B"));
    }

    @Test
    void adminOfAOnBoardOfA() {
        assertThat(jwtAuth.canAccessBoard(auth("u", "A", "ADMINISTRADOR"), "A", "A1", STAFF)).isTrue();
    }

    @Test
    void adminOfAWithOrgIdAButBoardOfBIsDenied_QA08() {
        assertThat(jwtAuth.canAccessBoard(auth("u", "A", "ADMINISTRADOR"), "A", "B1", STAFF)).isFalse();
    }

    @Test
    void adminOfAClaimingOrgBIsDeniedWithoutCallingBoardApi() {
        assertThat(jwtAuth.canAccessBoard(auth("u", "A", "ADMINISTRADOR"), "B", "B1", STAFF)).isFalse();
        verify(boardApi, never()).getBoard(anyString(), anyString());
    }

    @Test
    void condominoHasNoStaffRole() {
        assertThat(jwtAuth.canAccessBoard(auth("u", "A", "CONDOMINO"), "A", "A1", STAFF)).isFalse();
    }

    @Test
    void boardApi403Or404IsDenied() {
        when(boardApi.getBoard("X", TOKEN)).thenReturn(null);
        assertThat(jwtAuth.canAccessBoard(auth("u", "A", "ADMINISTRADOR"), "A", "X", STAFF)).isFalse();
    }

    @Test
    void boardApiDownIsFailClosed() {
        when(boardApi.getBoard("A1", TOKEN)).thenThrow(new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE));
        when(boardApi.getUnit("A1-1", TOKEN)).thenThrow(new RuntimeException("timeout"));
        var admin = auth("u", "A", "ADMINISTRADOR");
        assertThat(jwtAuth.canAccessBoard(admin, "A", "A1", STAFF)).isFalse();
        assertThat(jwtAuth.canAccessUnit(admin, "A", "A1-1", STAFF)).isFalse();
    }

    @Test
    void superadminStillNeedsBoardToMatchOrg() {
        var root = auth("root", "000000000000000000000000", "SUPERADMIN");
        assertThat(jwtAuth.canAccessBoard(root, "A", "A1", STAFF)).isTrue();
        assertThat(jwtAuth.canAccessBoard(root, "A", "B1", STAFF)).isFalse();
    }

    @Test
    void canAccessUnitChecksUnitOrg_QA10() {
        var admin = auth("u", "A", "ADMINISTRADOR");
        assertThat(jwtAuth.canAccessUnit(admin, "A", "A1-1", STAFF)).isTrue();
        assertThat(jwtAuth.canAccessUnit(admin, "A", "B1-1", STAFF)).isFalse();
    }

    @Test
    void isOwnUnitWithOrgChecksResidentAndOrg() {
        var res = auth("res", "A", "CONDOMINO");
        assertThat(jwtAuth.isOwnUnit(res, "A", "A1-1")).isTrue();
        assertThat(jwtAuth.isOwnUnit(res, "B", "A1-1")).isFalse();
        assertThat(jwtAuth.isOwnUnit(auth("otro", "A", "CONDOMINO"), "A", "A1-1")).isFalse();
    }

    @Test
    void isResidentOfBoardUsesUnitsMine() {
        when(boardApi.listMyUnits(TOKEN)).thenReturn(List.of(new UnitRef("A1-1", "101", "res", "A1", "A")));
        var res = auth("res", "A", "CONDOMINO");
        assertThat(jwtAuth.isResidentOfBoard(res, "A", "A1")).isTrue();
        assertThat(jwtAuth.isResidentOfBoard(res, "A1")).isTrue();
        assertThat(jwtAuth.isResidentOfBoard(res, "A", "A2")).isFalse();
        assertThat(jwtAuth.isResidentOfBoard(res, "B", "A1")).isFalse();
        verify(boardApi, never()).listActiveUnitIds(anyString(), anyString());
    }

    /** S10-03 (ARQ-68): las personas con acceso a la unidad (lista) ven su estado de cuenta y pagos; otra persona no. */
    @Test
    void everyPersonWithAccessToTheUnitIsOwner() {
        when(boardApi.getUnit("A1-2", TOKEN)).thenReturn(
                new UnitRef("A1-2", "102", "owner", "A1", "A", List.of("owner", "tenant")));
        when(boardApi.listMyUnits(TOKEN)).thenReturn(List.of(
                new UnitRef("A1-2", "102", "owner", "A1", "A", List.of("owner", "tenant"))));
        for (String who : List.of("owner", "tenant")) {
            var a = auth(who, "A", "CONDOMINO");
            assertThat(jwtAuth.isOwnUnit(a, "A1-2")).isTrue();
            assertThat(jwtAuth.isOwnUnit(a, "A", "A1-2")).isTrue();
            assertThat(jwtAuth.isResidentOfBoard(a, "A", "A1")).isTrue();
        }
        assertThat(jwtAuth.isOwnUnit(auth("res", "A", "CONDOMINO"), "A1-2")).isFalse();
        assertThat(jwtAuth.isOwnUnit(auth("tenant", "A", "CONDOMINO"), "A1-1")).isFalse();
        // board-api previo (sin lista): se usa el campo viejo
        assertThat(new UnitRef("x", "1", "solo", "A1", "A").residentUserIds()).containsExactly("solo");
    }

    @Test
    void missingTokenIsDenied() {
        var a = new org.springframework.security.authentication.UsernamePasswordAuthenticationToken("u", null, List.of());
        a.setDetails(java.util.Map.of("orgs", List.of(java.util.Map.of("orgId", "A", "role", "ADMINISTRADOR"))));
        assertThat(jwtAuth.canAccessBoard(a, "A", "A1", STAFF)).isFalse();
    }
}
