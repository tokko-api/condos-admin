package com.condos.billing.service;

import com.condos.billing.model.UnitCredit;
import com.condos.billing.repository.UnitCreditRepository;
import com.condos.billing.time.BusinessCalendar;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/** S2-03: saldo a favor nunca negativo, escala 2, reloj de negocio. */
class CreditServiceTest {

    Map<String, UnitCredit> db;
    UnitCreditRepository repo;
    CreditService service;
    static final Instant NOW = Instant.parse("2027-02-05T18:00:00Z");

    @BeforeEach
    void setUp() {
        db = new HashMap<>();
        repo = mock(UnitCreditRepository.class);
        when(repo.findById(any())).thenAnswer(i -> Optional.ofNullable(db.get(i.<String>getArgument(0))));
        when(repo.save(any())).thenAnswer(i -> { UnitCredit c = i.getArgument(0); db.put(c.getUnitId(), c); return c; });
        service = new CreditService(repo, new BusinessCalendar(Clock.fixed(NOW, ZoneId.of("America/Mexico_City"))));
    }

    @Test
    void addsAndConsumesWithScale2() {
        service.addCredit("o", "b", "u", new BigDecimal("100"));
        service.addCredit("o", "b", "u", new BigDecimal("-40.005"));
        assertThat(service.getBalance("u")).isEqualByComparingTo("59.99");
        assertThat(service.getBalance("u").scale()).isEqualTo(2);
        assertThat(db.get("u").getUpdatedAt()).isEqualTo(NOW);
    }

    @Test
    void consumingMoreThanBalanceIs409AndNothingChanges() {
        service.addCredit("o", "b", "u", new BigDecimal("10.00"));
        assertThatThrownBy(() -> service.addCredit("o", "b", "u", new BigDecimal("-10.01")))
                .isInstanceOf(ResponseStatusException.class)
                .satisfies(e -> assertThat(((ResponseStatusException) e).getStatusCode().value()).isEqualTo(409));
        assertThat(service.getBalance("u")).isEqualByComparingTo("10.00");
        verify(repo, times(1)).save(any());
    }

    @Test
    void zeroOrNullIsNoop() {
        service.addCredit("o", "b", "u", BigDecimal.ZERO);
        service.addCredit("o", "b", "u", null);
        verify(repo, never()).save(any());
    }
}
