package com.condos.billing.it;

import com.condos.billing.model.*;
import com.condos.billing.repository.ChargeRepository;
import com.condos.billing.repository.ExpenseRepository;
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
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.List;

import static org.hamcrest.Matchers.hasSize;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * S7-01 (ARQ-39b) con Mongo real y la cadena HTTP completa de billing-api: un SUPERVISOR asignado a 1 de 2 boards
 * de su org recibe 403 en el board ajeno en cada familia (cargos, pagos, egresos, conciliación) y los agregados
 * (collection-by-board, expenses-by-board, expenses-by-category) solo traen el suyo; el ADMINISTRADOR ve ambos.
 * Los boards se resuelven en board-api (aquí simulado), nunca del request. board-api caído → 503.
 */
class SupervisorScopeIT extends AbstractMongoIT {

    static final String BASE = "/condos/api/billing";
    static final Instant FUTURE = Instant.now().plus(30, ChronoUnit.DAYS);

    @MockitoBean BoardApiClient boardApi;
    @MockitoBean AccountVersionChecker versions;

    @Autowired WebApplicationContext wac;
    @Autowired JwtService jwt;
    @Autowired MongoTemplate mongo;
    @Autowired ChargeRepository charges;
    @Autowired PaymentRepository payments;
    @Autowired ExpenseRepository expenses;
    @Autowired BusinessCalendar calendar;

    MockMvc mvc;
    String chargeA2, paymentA2, expenseA2, chargeA1;

    @BeforeEach
    void seed() {
        for (String c : List.of("charges", "payments", "expenses")) mongo.getDb().getCollection(c).deleteMany(new Document());
        when(versions.isCurrent(any(), anyLong())).thenReturn(true);
        mvc = MockMvcBuilders.webAppContextSetup(wac).apply(springSecurity()).build();
        String cur = calendar.currentPeriod().toString();
        LocalDate day = LocalDate.parse(cur + "-01");

        chargeA1 = charge("A1", cur);
        chargeA2 = charge("A2", cur);
        payment("A1");
        paymentA2 = payment("A2");
        expense("A1", day, "100.00");
        expenseA2 = expense("A2", day, "900.00");

        when(boardApi.getBoard(eq("A1"), anyString())).thenReturn(new BoardApiClient.BoardRef("A1", "A", "sup-1"));
        when(boardApi.getBoard(eq("A2"), anyString())).thenReturn(new BoardApiClient.BoardRef("A2", "A", "sup-2"));
        when(boardApi.listBoards(eq("A"), anyString())).thenReturn(List.of(
                new BoardApiClient.BoardListRef("A1", "A", "sup-1"),
                new BoardApiClient.BoardListRef("A2", "A", "sup-2")));
    }

    private String charge(String board, String period) {
        Charge c = Charge.newCharge("A", board, "U-" + board, null, ChargeType.REGULAR, "Cuota", new BigDecimal("1000.00"),
                period, FUTURE, null, Instant.now());
        c.setFeeScheduleId("fs-" + board + "-" + period);
        return charges.save(c).getId();
    }

    private String payment(String board) {
        return payments.save(Payment.builder().orgId("A").boardId(board).unitId("U-" + board).amount(new BigDecimal("500.00"))
                .method(PaymentMethod.TRANSFER).reconciliationStatus(ReconciliationStatus.PENDING)
                .reportedAt(Instant.now()).createdAt(Instant.now()).build()).getId();
    }

    private String expense(String board, LocalDate day, String amount) {
        return expenses.save(Expense.newExpense("A", board, "Jardinería", ExpenseCategory.SUPPLIERS, null,
                new BigDecimal(amount), PaymentMethod.TRANSFER, day, null, null, null, "adm", Instant.now())).getId();
    }

    private String bearer(String sub, String role) {
        return "Bearer " + jwt.generate(sub, sub + "@x.mx", List.of(new JwtService.OrgRole("A", role)), 1L, com.condos.shared.security.PrivacyNotice.CURRENT_VERSION);
    }

    @Test
    void supervisorGets403OnForeignBoardInEveryFamily() throws Exception {
        String sup = bearer("sup-1", "SUPERVISOR");
        // cargos
        mvc.perform(get(BASE + "/charges").param("orgId", "A").param("boardId", "A1").header("Authorization", sup))
                .andExpect(status().isOk());
        mvc.perform(get(BASE + "/charges").param("orgId", "A").param("boardId", "A2").header("Authorization", sup))
                .andExpect(status().isForbidden());
        mvc.perform(get(BASE + "/charges/" + chargeA1).header("Authorization", sup)).andExpect(status().isOk());
        mvc.perform(get(BASE + "/charges/" + chargeA2).header("Authorization", sup)).andExpect(status().isForbidden());
        // pagos y conciliación
        mvc.perform(get(BASE + "/payments").param("orgId", "A").param("boardId", "A2").header("Authorization", sup))
                .andExpect(status().isForbidden());
        mvc.perform(get(BASE + "/payments/" + paymentA2).header("Authorization", sup)).andExpect(status().isForbidden());
        mvc.perform(post(BASE + "/payments/" + paymentA2 + "/reconcile").header("Authorization", sup)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"approve\":true}"))
                .andExpect(status().isForbidden());
        mvc.perform(post(BASE + "/payments/reconcile-bulk").param("orgId", "A").header("Authorization", sup)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"paymentIds\":[\"" + paymentA2 + "\"],\"approve\":true}"))
                .andExpect(status().isForbidden());
        // egresos
        mvc.perform(get(BASE + "/boards/A2/expenses").param("orgId", "A").header("Authorization", sup))
                .andExpect(status().isForbidden());
        mvc.perform(get(BASE + "/expenses/" + expenseA2).header("Authorization", sup)).andExpect(status().isForbidden());
    }

    @Test
    void supervisorAggregatesOnlyOwnBoard() throws Exception {
        String sup = bearer("sup-1", "SUPERVISOR");
        mvc.perform(get(BASE + "/stats/collection-by-board").param("orgId", "A").header("Authorization", sup))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(1)))
                .andExpect(jsonPath("$[0].boardId").value("A1"));
        mvc.perform(get(BASE + "/stats/expenses-by-board").param("orgId", "A").header("Authorization", sup))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(1)))
                .andExpect(jsonPath("$[0].boardId").value("A1"));
        mvc.perform(get(BASE + "/stats/expenses-by-category").param("orgId", "A").header("Authorization", sup))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].total").value(100.00));
    }

    @Test
    void adminSeesBothBoards() throws Exception {
        String adm = bearer("adm", "ADMINISTRADOR");
        mvc.perform(get(BASE + "/charges/" + chargeA2).header("Authorization", adm)).andExpect(status().isOk());
        mvc.perform(get(BASE + "/payments").param("orgId", "A").param("boardId", "A2").header("Authorization", adm))
                .andExpect(status().isOk());
        mvc.perform(get(BASE + "/stats/collection-by-board").param("orgId", "A").header("Authorization", adm))
                .andExpect(jsonPath("$", hasSize(2)));
        mvc.perform(get(BASE + "/stats/expenses-by-category").param("orgId", "A").header("Authorization", adm))
                .andExpect(jsonPath("$[0].total").value(1000.00));
    }

    @Test
    void boardApiDownFailsClosedWith503() throws Exception {
        when(boardApi.getBoard(eq("A2"), anyString()))
                .thenThrow(new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "down"));
        mvc.perform(get(BASE + "/charges/" + chargeA2).header("Authorization", bearer("sup-1", "SUPERVISOR")))
                .andExpect(status().isServiceUnavailable());
    }
}
