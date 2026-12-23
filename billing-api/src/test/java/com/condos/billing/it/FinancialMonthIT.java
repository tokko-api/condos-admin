package com.condos.billing.it;

import com.condos.billing.model.*;
import com.condos.billing.stats.FinancialMonthService;
import com.condos.billing.time.BusinessCalendar;
import com.condos.shared.dto.FinancialMonth;
import org.bson.Document;
import org.bson.types.ObjectId;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.time.*;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * S11-06 (BE-11.6-1) con Mongo real y el reloj fijo del diseño (18 dic 2026 10:42 CDMX): fixture "Torres del Sol" del
 * §9 (20 unidades, cuota 1,500 con vencimiento el día 10). Invariante Σ conceptos = ingresos; un pago conciliado el 1 dic
 * 00:30 CDMX cae en diciembre y uno del 30 nov 23:30 en noviembre; noviembre (cerrado) no cambia con los pagos de
 * diciembre; cancelados fuera; morosidad por antigüedad; acumulado y movimientos desde el saldo inicial; otra org con el
 * mismo boardId no se cuela.
 */
class FinancialMonthIT extends AbstractMongoIT {

    static final ZoneId CDMX = ZoneId.of("America/Mexico_City");
    static final Instant NOW = Instant.parse("2026-12-18T16:42:00Z");

    @Autowired MongoTemplate mongo;
    FinancialMonthService service;
    final String org = new ObjectId().toHexString();
    final String otherOrg = new ObjectId().toHexString();
    final String board = new ObjectId().toHexString();
    final List<String> units = new ArrayList<>();

    static Instant cdmx(String localDateTime) {
        return LocalDateTime.parse(localDateTime).atZone(CDMX).toInstant();
    }

    @BeforeEach
    void seed() {
        for (String c : List.of("charges", "payments", "expenses", "unit_credits")) mongo.getDb().getCollection(c).deleteMany(new Document());
        service = new FinancialMonthService(mongo, new BusinessCalendar(Clock.fixed(NOW, CDMX)));
        units.clear();
        for (int i = 0; i < 20; i++) units.add(new ObjectId().toHexString());

        // Noviembre: 20 cargos; 16 pagados en noviembre (uno conciliado el 30 nov 23:30 CDMX = 1 dic 05:30 UTC).
        for (int i = 0; i < 20; i++) {
            Charge c = charge(org, units.get(i), ChargeType.REGULAR, "2026-11", "Cuota de mantenimiento", cdmx("2026-11-10T00:00"));
            if (i < 16) pay(c, i == 0 ? cdmx("2026-11-30T23:30") : cdmx("2026-11-12T10:00"));
            if (i >= 16 && i < 19) pay(c, cdmx("2026-12-05T11:00")); // adeudos de noviembre pagados en diciembre
        }
        // Diciembre: 20 cargos; 16 pagados.
        for (int i = 0; i < 20; i++) {
            Charge c = charge(org, units.get(i), ChargeType.REGULAR, "2026-12", "Cuota de mantenimiento", cdmx("2026-12-10T00:00"));
            if (i < 16) pay(c, cdmx("2026-12-03T09:00"));
        }
        // Un cargo cancelado (no cuenta en nada).
        Charge x = charge(org, units.get(0), ChargeType.EXTRAORDINARY, "2026-12", "Pintura", cdmx("2026-12-05T00:00"));
        x.setAmount(new BigDecimal("999.00"));
        x.setStatus(ChargeStatus.CANCELLED);
        mongo.save(x);
        // Pago sin cargo pendiente (saldo a favor), conciliado el 1 dic 00:30 CDMX → diciembre.
        payment(org, units.get(0), "1500.00", ReconciliationStatus.RECONCILED, cdmx("2026-12-01T00:30"), cdmx("2026-11-30T20:00"));
        // Pago por conciliar (informativo).
        payment(org, units.get(19), "1500.00", ReconciliationStatus.PENDING, null, cdmx("2026-12-15T12:00"));
        // Egresos de diciembre y uno de septiembre (primer movimiento).
        expense(org, "Nómina de vigilancia", ExpenseCategory.PAYROLL, "12000.00", "2026-12-15", true);
        expense(org, "Recibo de luz", ExpenseCategory.SERVICES, "5000.00", "2026-12-05", true);
        expense(org, "Recibo de agua", ExpenseCategory.SERVICES, "4800.00", "2026-12-06", true);
        expense(org, "Impermeabilización", ExpenseCategory.MAINTENANCE, "3200.00", "2026-12-02", false);
        expense(org, "Poda", ExpenseCategory.MAINTENANCE, "1000.00", "2026-09-20", false);
        // Otra org con el MISMO boardId y montos enormes: si se cuela, los totales lo delatan.
        Charge b = charge(otherOrg, units.get(0), ChargeType.REGULAR, "2026-12", "Cuota", cdmx("2026-12-01T00:00"));
        b.setAmount(new BigDecimal("99999.00"));
        mongo.save(b);
        payment(otherOrg, units.get(0), "77777.00", ReconciliationStatus.RECONCILED, cdmx("2026-12-02T10:00"), cdmx("2026-12-02T09:00"));
        expense(otherOrg, "Ajeno", ExpenseCategory.OTHER, "88888.00", "2026-12-03", true);
    }

    Charge charge(String o, String unit, ChargeType t, String period, String concept, Instant due) {
        Charge c = Charge.newCharge(o, board, unit, t == ChargeType.REGULAR ? "fs-" + o + "-" + unit : null, t, concept,
                new BigDecimal("1500.00"), period, due, null, cdmx("2026-11-01T00:05"));
        return mongo.save(c);
    }

    void pay(Charge c, Instant at) {
        Payment p = payment(c.getOrgId(), c.getUnitId(), c.getAmount().toPlainString(), ReconciliationStatus.RECONCILED, at, at.minusSeconds(3600));
        c.getAllocations().add(ChargeAllocation.builder().paymentId(p.getId()).amount(c.getAmount()).appliedAt(at).build());
        c.setPaidAmount(c.getAmount());
        c.setStatus(ChargeStatus.PAID);
        c.setUpdatedAt(at);
        mongo.save(c);
    }

    Payment payment(String o, String unit, String amount, ReconciliationStatus st, Instant reconciledAt, Instant created) {
        Payment p = Payment.newPayment(o, board, unit, List.of(), new BigDecimal(amount), PaymentMethod.TRANSFER, null, created);
        p.setReconciliationStatus(st);
        p.setReconciledAt(reconciledAt);
        return mongo.save(p);
    }

    void expense(String o, String concept, ExpenseCategory cat, String amount, String date, boolean receipt) {
        mongo.save(Expense.newExpense(o, board, concept, cat, "Proveedor " + concept, new BigDecimal(amount), PaymentMethod.TRANSFER,
                LocalDate.parse(date), receipt ? "orgs/x/receipt.pdf" : null, receipt ? "factura.pdf" : null, null, "admin",
                cdmx(date + "T12:00")));
    }

    static BigDecimal m(String v) { return new BigDecimal(v); }

    @Test
    void decemberInProgressMatchesTheDesignFixture() {
        FinancialMonth r = service.build(org, board, YearMonth.of(2026, 12), null);
        assertThat(r.inProgress()).isTrue();
        assertThat(r.cutoffDate()).isEqualTo(LocalDate.of(2026, 12, 18));

        // §4.1 / §4.2: ingresos y conceptos (Σ conceptos = ingresos).
        assertThat(r.income().total()).isEqualByComparingTo("30000.00");
        assertThat(r.income().payments()).isEqualTo(20);
        assertThat(r.income().byConcept()).extracting(FinancialMonth.Concept::key).containsExactly("CURRENT_FEES", "ARREARS", "CREDIT");
        assertThat(r.income().byConcept()).extracting(FinancialMonth.Concept::amount)
                .containsExactly(m("24000.00"), m("4500.00"), m("1500.00"));
        assertThat(r.income().byConcept().stream().map(FinancialMonth.Concept::amount).reduce(BigDecimal.ZERO, BigDecimal::add))
                .isEqualByComparingTo(r.income().total());
        assertThat(r.income().pendingReconciliation().count()).isEqualTo(1);
        assertThat(r.income().pendingReconciliation().amount()).isEqualByComparingTo("1500.00");

        // §4.3: egresos por categoría de mayor a menor; comprobantes; lista por fecha.
        assertThat(r.expenses().total()).isEqualByComparingTo("25000.00");
        assertThat(r.expenses().count()).isEqualTo(4);
        assertThat(r.expenses().withReceipt()).isEqualTo(3);
        assertThat(r.expenses().byCategory()).extracting(FinancialMonth.Category::category).containsExactly("PAYROLL", "SERVICES", "MAINTENANCE");
        assertThat(r.expenses().byCategory().get(1).count()).isEqualTo(2);
        assertThat(r.expenses().items()).extracting(FinancialMonth.Item::concept)
                .containsExactly("Impermeabilización", "Recibo de luz", "Recibo de agua", "Nómina de vigilancia");
        assertThat(r.expenses().items().get(0).receiptFileId()).isNull();

        // §4.5: cuotas del mes (el cancelado no cuenta).
        assertThat(r.monthCharges().regular().count()).isEqualTo(20);
        assertThat(r.monthCharges().regular().billed()).isEqualByComparingTo("30000.00");
        assertThat(r.monthCharges().regular().collected()).isEqualByComparingTo("24000.00");
        assertThat(r.monthCharges().extraordinary().count()).isZero();

        // §4.7: morosidad al 18 dic (4 unidades; una debe también noviembre), 4 rangos fijos.
        assertThat(r.delinquency().units()).isEqualTo(4);
        assertThat(r.delinquency().amount()).isEqualByComparingTo("7500.00");
        assertThat(r.delinquency().aging()).extracting(FinancialMonth.Aging::key).containsExactly("D1_30", "D31_60", "D61_90", "D90_PLUS");
        assertThat(r.delinquency().aging().get(0).charges()).isEqualTo(4);
        assertThat(r.delinquency().aging().get(0).amount()).isEqualByComparingTo("6000.00");
        assertThat(r.delinquency().aging().get(1).charges()).isEqualTo(1);
        assertThat(r.delinquency().aging().get(1).amount()).isEqualByComparingTo("1500.00");
        assertThat(r.delinquency().byUnit().get(0).unitId()).isEqualTo(units.get(19));
        assertThat(r.delinquency().byUnit().get(0).amount()).isEqualByComparingTo("3000.00");
        assertThat(r.delinquency().byUnit().get(0).oldestDueDate()).isEqualTo(LocalDate.of(2026, 11, 10));

        // §4.6: acumulado desde septiembre.
        assertThat(r.cumulative().since()).isEqualTo("2026-09");
        assertThat(r.cumulative().income()).isEqualByComparingTo("54000.00");
        assertThat(r.cumulative().expenses()).isEqualByComparingTo("26000.00");
        assertThat(r.cumulative().net()).isEqualByComparingTo("28000.00");
        assertThat(r.fund()).isNull();
    }

    @Test
    void closedNovemberDoesNotChangeWithDecemberPayments() {
        FinancialMonth r = service.build(org, board, YearMonth.of(2026, 11), null);
        assertThat(r.inProgress()).isFalse();
        assertThat(r.cutoffDate()).isEqualTo(LocalDate.of(2026, 11, 30));
        // 16 pagos de noviembre, incluido el del 30 nov 23:30 CDMX; el del 1 dic 00:30 NO.
        assertThat(r.income().payments()).isEqualTo(16);
        assertThat(r.income().total()).isEqualByComparingTo("24000.00");
        // Los 3 adeudos pagados el 5 dic no cambian lo cobrado de noviembre ni la morosidad al 30 nov.
        assertThat(r.monthCharges().regular().collected()).isEqualByComparingTo("24000.00");
        assertThat(r.delinquency().units()).isEqualTo(4);
        assertThat(r.delinquency().amount()).isEqualByComparingTo("6000.00");
        assertThat(r.delinquency().aging().get(0).charges()).isEqualTo(4); // 20 días
        assertThat(r.expenses().count()).isZero();
        assertThat(r.cumulative().income()).isEqualByComparingTo("24000.00");
        assertThat(r.cumulative().expenses()).isEqualByComparingTo("1000.00");
    }

    @Test
    void closedMonthPendingReconciliationIsCountedAtTheCutoff() {
        // S11-07 (S11-REV-02): reportados en noviembre; uno se rechaza el 2 dic (seguía por conciliar al 30 nov), otro se
        // rechazó el 29 nov (ya no estaba por conciliar). La línea informativa de noviembre no cambia al resolverlos después.
        payment(org, units.get(0), "700.00", ReconciliationStatus.REJECTED, cdmx("2026-12-02T10:00"), cdmx("2026-11-28T12:00"));
        payment(org, units.get(1), "900.00", ReconciliationStatus.REJECTED, cdmx("2026-11-29T10:00"), cdmx("2026-11-28T12:00"));
        FinancialMonth nov = service.build(org, board, YearMonth.of(2026, 11), null);
        // + el de saldo a favor del fixture (creado el 30 nov 20:00, conciliado el 1 dic 00:30): también estaba por conciliar.
        assertThat(nov.income().pendingReconciliation().count()).isEqualTo(2);
        assertThat(nov.income().pendingReconciliation().amount()).isEqualByComparingTo("2200.00");
        assertThat(nov.income().total()).isEqualByComparingTo("24000.00");
        // Diciembre (corte 18 dic): ninguno de los dos sigue por conciliar; solo el PENDING del 15 dic.
        assertThat(service.build(org, board, YearMonth.of(2026, 12), null).income().pendingReconciliation().count()).isEqualTo(1);
    }

    @Test
    void fundMovementsSinceOpeningBalance() {
        FinancialMonth r = service.build(org, board, YearMonth.of(2026, 12), LocalDate.of(2026, 10, 1));
        assertThat(r.fund()).isNotNull();
        assertThat(r.fund().from()).isEqualTo(LocalDate.of(2026, 10, 1));
        assertThat(r.fund().income()).isEqualByComparingTo("24000.00");   // noviembre completo
        assertThat(r.fund().expenses()).isEqualByComparingTo("0.00");     // la poda fue en septiembre
        var sameMonth = service.build(org, board, YearMonth.of(2026, 12), LocalDate.of(2026, 12, 1));
        assertThat(sameMonth.fund().income()).isEqualByComparingTo("0.00");
        // Saldo inicial posterior al mes: no hay movimientos que sumar.
        assertThat(service.build(org, board, YearMonth.of(2026, 11), LocalDate.of(2026, 12, 1)).fund()).isNull();
    }

    @Test
    void emptyMonthAndPeriodValidation() {
        FinancialMonth r = service.build(org, board, YearMonth.of(2026, 10), null);
        assertThat(r.income().byConcept()).isEmpty();
        assertThat(r.income().total()).isEqualByComparingTo("0.00");
        assertThat(r.delinquency().aging()).hasSize(4);
        assertThat(r.cumulative().since()).isEqualTo("2026-09");
        assertThat(service.build(new ObjectId().toHexString(), board, YearMonth.of(2026, 12), null).cumulative().since()).isNull();
        assertThatThrownBy(() -> service.period("2027-01")).isInstanceOf(ResponseStatusException.class).hasMessageContaining("PERIOD_INVALID");
        assertThatThrownBy(() -> service.period("2024-11")).isInstanceOf(ResponseStatusException.class);
        assertThatThrownBy(() -> service.period("2026-13")).isInstanceOf(ResponseStatusException.class);
        assertThat(service.period("2024-12")).isEqualTo(YearMonth.of(2024, 12));
    }

    @Test
    void extraordinaryConceptsAndAdvanceFees() {
        Charge e1 = charge(org, units.get(1), ChargeType.EXTRAORDINARY, null, "Pintura de fachada", cdmx("2026-12-20T00:00"));
        Charge adv = charge(org, units.get(2), ChargeType.REGULAR, "2027-01", "Cuota", cdmx("2027-01-10T00:00"));
        pay(e1, cdmx("2026-12-16T10:00"));
        pay(adv, cdmx("2026-12-16T11:00"));
        FinancialMonth r = service.build(org, board, YearMonth.of(2026, 12), null);
        assertThat(r.income().byConcept()).extracting(FinancialMonth.Concept::key)
                .containsExactly("CURRENT_FEES", "ARREARS", "ADVANCE", "EXTRAORDINARY", "CREDIT");
        assertThat(r.income().byConcept().get(3).concept()).isEqualTo("Pintura de fachada");
        assertThat(r.income().byConcept().stream().map(FinancialMonth.Concept::amount).reduce(BigDecimal.ZERO, BigDecimal::add))
                .isEqualByComparingTo(r.income().total());
        // La extraordinaria sin periodo con vencimiento en diciembre cuenta en las cuotas del mes.
        assertThat(r.monthCharges().extraordinary().count()).isEqualTo(1);
        assertThat(r.monthCharges().extraordinary().collected()).isEqualByComparingTo("1500.00");
    }
}
