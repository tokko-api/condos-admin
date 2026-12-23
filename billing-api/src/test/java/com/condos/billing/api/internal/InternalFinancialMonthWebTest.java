package com.condos.billing.api.internal;

import com.condos.billing.config.JwtAuthFilter;
import com.condos.billing.config.SecurityConfig;
import com.condos.billing.stats.FinancialMonthService;
import com.condos.shared.dto.FinancialMonth;
import com.condos.shared.security.AccountVersionChecker;
import com.condos.shared.security.InternalSecretFilter;
import com.condos.shared.security.JwtService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.junit.jupiter.web.SpringJUnitWebConfig;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.List;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * S11-06 (BE-11.6-1 / BE-11.6-4): el endpoint interno del reporte financiero solo responde con el secreto del par
 * board-api → billing-api ({@code INTERNAL_BILLING_BOARD_SECRET}); sin header, con otro valor o con un JWT de
 * administrador → 401/403; otra ruta /internal → bloqueada. SecurityConfig y filtros REALES.
 */
@SpringJUnitWebConfig(InternalFinancialMonthWebTest.Cfg.class)
@TestPropertySource(properties = {
        "app.security.jwt.secret=test-secret-test-secret-test-secret-123456",
        "app.security.jwt.issuer=condos-test",
        "app.security.jwt.expires-minutes=5",
        "internal.billing-board.secret=bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"})
class InternalFinancialMonthWebTest {

    static final String SECRET = "b".repeat(32);
    static final String ORG = "aaaaaaaaaaaaaaaaaaaaaaaa";
    static final String BOARD = "cccccccccccccccccccccccc";
    static final String URL = "/internal/billing/boards/" + BOARD + "/financial-month";

    @Configuration
    @EnableWebMvc
    @EnableWebSecurity
    @Import({SecurityConfig.class, JwtAuthFilter.class, InternalFinancialMonthController.class})
    static class Cfg {
        @Bean JwtService jwtService() { return new JwtService(); }
        @Bean AccountVersionChecker accountVersionChecker() { return (sub, ver) -> true; }
        @Bean FinancialMonthService service() { return mock(FinancialMonthService.class); }
    }

    @Autowired WebApplicationContext wac;
    @Autowired JwtService jwt;
    @Autowired FinancialMonthService service;
    MockMvc mvc;

    @BeforeEach
    void setUp() {
        mvc = MockMvcBuilders.webAppContextSetup(wac).apply(springSecurity()).build();
        reset(service);
        when(service.period("2026-12")).thenReturn(YearMonth.of(2026, 12));
        when(service.period("2027-01")).thenThrow(new ResponseStatusException(HttpStatus.BAD_REQUEST, "PERIOD_INVALID"));
        var z = new BigDecimal("0.00");
        when(service.build(eq(ORG), eq(BOARD), any(), any())).thenReturn(new FinancialMonth("2026-12", LocalDate.of(2026, 12, 18), true,
                new FinancialMonth.Income(z, 0, List.of(), new FinancialMonth.Pending(0, z)),
                new FinancialMonth.Expenses(z, 0, 0, List.of(), List.of()),
                new FinancialMonth.MonthCharges(new FinancialMonth.ChargeTotals(0, z, z), new FinancialMonth.ChargeTotals(0, z, z)),
                new FinancialMonth.Delinquency(z, 0, List.of(), List.of()), new FinancialMonth.Cumulative(null, z, z, z), null));
    }

    @Test
    void withPeerSecretReturns200() throws Exception {
        mvc.perform(get(URL).param("orgId", ORG).param("period", "2026-12").header(InternalSecretFilter.HEADER, SECRET))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", org.hamcrest.Matchers.containsString("no-store")))
                .andExpect(jsonPath("$.period").value("2026-12"))
                .andExpect(jsonPath("$.cutoffDate").value("2026-12-18"));
        verify(service).build(ORG, BOARD, YearMonth.of(2026, 12), null);
    }

    @Test
    void fundFromIsParsed() throws Exception {
        mvc.perform(get(URL).param("orgId", ORG).param("period", "2026-12").param("fundFrom", "2026-09-01")
                .header(InternalSecretFilter.HEADER, SECRET)).andExpect(status().isOk());
        verify(service).build(ORG, BOARD, YearMonth.of(2026, 12), LocalDate.of(2026, 9, 1));
    }

    @Test
    void withoutOrWrongSecretIs401() throws Exception {
        mvc.perform(get(URL).param("orgId", ORG).param("period", "2026-12")).andExpect(status().isUnauthorized());
        mvc.perform(get(URL).param("orgId", ORG).param("period", "2026-12").header(InternalSecretFilter.HEADER, "x".repeat(32)))
                .andExpect(status().isUnauthorized());
        verifyNoInteractions(service);
    }

    @Test
    void administratorJwtCannotUseInternal() throws Exception {
        String t = jwt.generate("u1", "u@x.mx", List.of(new JwtService.OrgRole(ORG, "ADMINISTRADOR")), 1L);
        mvc.perform(get(URL).param("orgId", ORG).param("period", "2026-12").header("Authorization", "Bearer " + t))
                .andExpect(status().isUnauthorized()); // /internal/** pasa siempre por InternalSecretFilter
        verify(service, never()).build(any(), any(), any(), any());
    }

    @Test
    void otherInternalRoutesAreClosedEvenWithTheSecret() throws Exception {
        mvc.perform(get("/internal/billing/anything").header(InternalSecretFilter.HEADER, SECRET))
                .andExpect(status().isForbidden());
    }

    @Test
    void badIdsAndPeriodAre400() throws Exception {
        mvc.perform(get("/internal/billing/boards/xyz/financial-month").param("orgId", ORG).param("period", "2026-12")
                .header(InternalSecretFilter.HEADER, SECRET)).andExpect(status().isBadRequest());
        mvc.perform(get(URL).param("orgId", ORG).param("period", "2027-01")
                .header(InternalSecretFilter.HEADER, SECRET)).andExpect(status().isBadRequest());
    }
}
