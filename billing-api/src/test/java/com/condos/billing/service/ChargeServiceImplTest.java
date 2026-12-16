package com.condos.billing.service;

import com.condos.billing.api.dto.CreateExtraordinaryChargeRequest;
import com.condos.billing.repository.ChargeRepository;
import com.condos.billing.repository.FeeScheduleRepository;
import com.condos.billing.service.BoardApiClient.UnitRef;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/** S1-04: ChargeServiceImpl filtra por orgId y no acepta unidades ajenas. */
class ChargeServiceImplTest {

    private ChargeRepository chargeRepo;
    private FeeScheduleRepository scheduleRepo;
    private BoardApiClient boardApi;
    private ChargeServiceImpl service;

    @BeforeEach
    void setUp() {
        chargeRepo = mock(ChargeRepository.class);
        scheduleRepo = mock(FeeScheduleRepository.class);
        boardApi = mock(BoardApiClient.class);
        service = new ChargeServiceImpl(chargeRepo, scheduleRepo, boardApi,
                new com.condos.billing.time.BusinessCalendar(java.time.Clock.fixed(
                        java.time.Instant.parse("2027-02-05T18:00:00Z"), java.time.ZoneId.of("America/Mexico_City"))),
                mock(com.condos.billing.jobs.GenerationRunStore.class));
    }

    @Test
    void generateForPeriodQueriesSchedulesByOrgAndBoard_QAB10() {
        when(scheduleRepo.findByOrgIdAndBoardIdAndActiveTrue("A", "A1")).thenReturn(List.of());

        assertThatThrownBy(() -> service.generateForPeriod("A", "A1", "2026-12", "t", "u"))
                .isInstanceOf(ResponseStatusException.class); // 409: sin cuotas activas en ESA org
        verify(scheduleRepo).findByOrgIdAndBoardIdAndActiveTrue("A", "A1");
        verify(chargeRepo, never()).save(any());
    }

    @Test
    void extraordinaryWithForeignUnitIs400AndSavesNothing() {
        when(boardApi.listActiveUnitIds("A1", "t"))
                .thenReturn(List.of(new UnitRef("A1-1", "101", null, "A1", "A")));
        var req = new CreateExtraordinaryChargeRequest("A1", List.of("A1-1", "B1-1"), "Pintura",
                new BigDecimal("100.00"), null, null, null, null);

        assertThatThrownBy(() -> service.createExtraordinary("A", req, "t"))
                .isInstanceOf(ResponseStatusException.class);
        verify(chargeRepo, never()).save(any());
    }
}
