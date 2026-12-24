package com.condos.billing.it;

import com.condos.billing.model.*;
import com.condos.billing.repository.ChargeRepository;
import com.condos.billing.repository.PaymentRepository;
import com.condos.billing.service.BoardApiClient;
import com.condos.billing.time.BusinessCalendar;
import com.condos.shared.security.AccountVersionChecker;
import com.condos.shared.security.JwtService;
import org.bson.Document;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;

import static org.hamcrest.Matchers.hasSize;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * S6-01 (ARQ-39) con Mongo real y la cadena HTTP completa: un SUPERVISOR asignado a 1 de 2 boards de la org
 * solo ve los totales de ese board en GET /billing/stats/summary; el ADMINISTRADOR ve ambos. Los boards del
 * supervisor se resuelven en el servidor (board-api, aquí simulado), nunca del request.
 */
class SupervisorSummaryScopeIT extends AbstractMongoIT {

    static final String SUMMARY = "/condos/api/billing/stats/summary";
    static final Instant FUTURE = Instant.now().plus(30, ChronoUnit.DAYS);

    @MockitoBean BoardApiClient boardApi;
    @MockitoBean AccountVersionChecker versions;

    @Autowired WebApplicationContext wac;
    @Autowired JwtService jwt;
    @Autowired MongoTemplate mongo;
    @Autowired ChargeRepository charges;
    @Autowired PaymentRepository payments;
    @Autowired BusinessCalendar calendar;

    MockMvc mvc;

    @BeforeEach
    void seed() {
        for (String c : List.of("charges", "payments")) mongo.getDb().getCollection(c).deleteMany(new Document());
        when(versions.isCurrent(any(), anyLong())).thenReturn(true);
        mvc = MockMvcBuilders.webAppContextSetup(wac).apply(springSecurity()).build();
        String cur = calendar.currentPeriod().toString();

        charge("A1", "U1", cur, "1000.00", "1000.00", ChargeStatus.PAID);
        charge("A2", "U2", cur, "5000.00", "0", ChargeStatus.PENDING);
        payment("A1", "1000.00", ReconciliationStatus.RECONCILED, Instant.now());
        payment("A2", "7000.00", ReconciliationStatus.RECONCILED, Instant.now());
        payment("A2", "300.00", ReconciliationStatus.PENDING, null);

        when(boardApi.listBoards(eq("A"), anyString())).thenReturn(List.of(
                new BoardApiClient.BoardListRef("A1", "A", "sup-1"),
                new BoardApiClient.BoardListRef("A2", "A", "sup-2"),
                new BoardApiClient.BoardListRef("B1", "B", "sup-1")));   // otra org: se ignora
    }

    private void charge(String board, String unit, String period, String amount, String paid, ChargeStatus st) {
        Charge c = Charge.newCharge("A", board, unit, null, ChargeType.REGULAR, "Cuota", new BigDecimal(amount),
                period, FUTURE, null, Instant.now());
        c.setFeeScheduleId("fs-" + board + "-" + unit + "-" + period);
        c.setStatus(st);
        c.setPaidAmount(new BigDecimal(paid));
        charges.save(c);
    }

    private void payment(String board, String amount, ReconciliationStatus st, Instant at) {
        payments.save(Payment.builder().orgId("A").boardId(board).unitId("U").amount(new BigDecimal(amount))
                .method(PaymentMethod.TRANSFER).reconciliationStatus(st).reconciledAt(at)
                .reportedAt(Instant.now()).createdAt(Instant.now()).build());
    }

    private String bearer(String sub, String role) {
        return "Bearer " + jwt.generate(sub, sub + "@x.mx", List.of(new JwtService.OrgRole("A", role)), 1L, com.condos.shared.security.PrivacyNotice.CURRENT_VERSION);
    }

    @Test
    void supervisorSeesOnlyAssignedBoard() throws Exception {
        mvc.perform(get(SUMMARY).param("orgId", "A").header("Authorization", bearer("sup-1", "SUPERVISOR")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.collected").value(1000.00))
                .andExpect(jsonPath("$.outstanding").value(0))
                .andExpect(jsonPath("$.pendingReconciliation.count").value(0))
                .andExpect(jsonPath("$.byBoard", hasSize(1)))
                .andExpect(jsonPath("$.byBoard[0].boardId").value("A1"));
    }

    @Test
    void supervisorWithoutBoardsSeesNothing() throws Exception {
        mvc.perform(get(SUMMARY).param("orgId", "A").header("Authorization", bearer("sup-9", "SUPERVISOR")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.collected").value(0))
                .andExpect(jsonPath("$.byBoard", hasSize(0)));
    }

    @Test
    void adminSeesWholeOrg() throws Exception {
        mvc.perform(get(SUMMARY).param("orgId", "A").header("Authorization", bearer("adm-1", "ADMINISTRADOR")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.collected").value(8000.00))
                .andExpect(jsonPath("$.outstanding").value(5000.00))
                .andExpect(jsonPath("$.pendingReconciliation.count").value(1))
                .andExpect(jsonPath("$.byBoard", hasSize(2)));
        verify(boardApi, never()).listBoards(any(), any());
    }

    @Test
    void boardApiDownFailsClosed() throws Exception {
        when(boardApi.listBoards(eq("A"), anyString()))
                .thenThrow(new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "down"));
        mvc.perform(get(SUMMARY).param("orgId", "A").header("Authorization", bearer("sup-1", "SUPERVISOR")))
                .andExpect(status().isServiceUnavailable());
    }
}
