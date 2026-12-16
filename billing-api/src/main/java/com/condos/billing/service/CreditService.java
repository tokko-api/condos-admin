package com.condos.billing.service;

import com.condos.billing.model.UnitCredit;
import com.condos.billing.repository.UnitCreditRepository;
import com.condos.billing.time.BusinessCalendar;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.math.RoundingMode;

/**
 * Saldo a favor por unidad (ver UnitCredit).
 * S2-03 (ARQ-01): {@code UnitCredit} tiene {@code @Version}; un abono concurrente produce
 * OptimisticLockingFailureException (o DuplicateKeyException si dos hilos crean el documento) que
 * reintenta {@code PaymentServiceImpl}. Debe llamarse dentro de la transacción de la conciliación.
 */
@Service
@RequiredArgsConstructor
public class CreditService {

    private final UnitCreditRepository repo;
    private final BusinessCalendar calendar;

    public BigDecimal getBalance(String unitId) {
        return repo.findById(unitId).map(UnitCredit::getBalance).orElse(BigDecimal.ZERO);
    }

    /** S3-05: saldo a favor solo si el registro es de esa org (aislamiento; datos corruptos no suman). */
    public BigDecimal getBalance(String orgId, String unitId) {
        return repo.findById(unitId)
                .filter(c -> orgId != null && orgId.equals(c.getOrgId()))
                .map(UnitCredit::getBalance).orElse(BigDecimal.ZERO);
    }

    /**
     * Suma {@code amount} (negativo para consumir crédito) al saldo a favor de la unidad.
     * El saldo nunca queda negativo: si el consumo excede el saldo → 409.
     */
    public void addCredit(String orgId, String boardId, String unitId, BigDecimal amount) {
        if (amount == null || amount.signum() == 0) return;
        BigDecimal delta = amount.setScale(2, RoundingMode.HALF_UP);
        UnitCredit c = repo.findById(unitId).orElseGet(() -> UnitCredit.builder()
                .unitId(unitId)
                .orgId(orgId)
                .boardId(boardId)
                .balance(BigDecimal.ZERO.setScale(2))
                .build());
        BigDecimal current = c.getBalance() != null ? c.getBalance() : BigDecimal.ZERO;
        BigDecimal next = current.add(delta).setScale(2, RoundingMode.HALF_UP);
        if (next.signum() < 0) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Saldo a favor insuficiente");
        }
        c.setBalance(next);
        c.setUpdatedAt(calendar.now());
        repo.save(c);
    }
}
