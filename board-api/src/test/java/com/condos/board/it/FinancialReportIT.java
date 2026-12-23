package com.condos.board.it;

import com.condos.board.evidence.CodedException;
import com.condos.board.finance.BillingFinanceClient;
import com.condos.board.finance.FinancialReport;
import com.condos.board.finance.FinancialReportService;
import com.condos.board.finance.OpeningBalanceStore;
import com.condos.board.model.Board;
import com.condos.board.model.Unit;
import com.condos.board.model.UnitStatus;
import com.condos.board.repository.BoardRepository;
import com.condos.board.users.UserNamesClient;
import com.condos.shared.dto.FinancialMonth;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import org.bson.types.ObjectId;
import org.junit.jupiter.api.*;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.repository.support.MongoRepositoryFactory;
import org.springframework.http.HttpStatus;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.MongoDBContainer;

import java.math.BigDecimal;
import java.time.*;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * S11-06 (BE-11.6-2 / BE-11.6-4 / BE-11.6-5) con Mongo real (billing simulado): la versión para residentes NO trae
 * detalle por unidad, proveedor ni archivos (ni en el JSON serializado); la de administración une identificador y
 * propietario de las unidades del board (no de otro board); unidades activas; saldo inicial: modos, cuentas del mes,
 * auditoría de cada cambio (valor anterior y nuevo), sin cambios = sin auditoría, validaciones y otra org.
 */
@Tag("it")
class FinancialReportIT {

    static MongoDBContainer mongoC;
    static MongoClient mongoClient;
    static final Instant NOW = Instant.parse("2026-12-18T16:42:00Z");

    MongoTemplate mongo;
    FinancialReportService service;
    BillingFinanceClient billing;
    OpeningBalanceStore store;
    String org, board, otherBoard;
    String u1, u2;

    @BeforeAll
    static void start() {
        assumeTrue(DockerClientFactory.instance().isDockerAvailable(), "Docker no disponible");
        mongoC = new MongoDBContainer("mongo:7");
        mongoC.start();
        mongoClient = MongoClients.create(mongoC.getConnectionString());
    }

    @AfterAll
    static void stop() {
        if (mongoClient != null) mongoClient.close();
        if (mongoC != null) mongoC.stop();
    }

    static BigDecimal m(String v) { return new BigDecimal(v); }

    static FinancialMonth month(String period, FinancialMonth.Fund fund, List<String> debtors) {
        return new FinancialMonth(period, LocalDate.of(2026, 12, 18), true,
                new FinancialMonth.Income(m("30000.00"), 20, List.of(new FinancialMonth.Concept("CURRENT_FEES", null, m("30000.00"))),
                        new FinancialMonth.Pending(1, m("1500.00"))),
                new FinancialMonth.Expenses(m("25000.00"), 2, 1, List.of(new FinancialMonth.Category("PAYROLL", m("25000.00"), 2)), List.of(
                        new FinancialMonth.Item("e1", LocalDate.of(2026, 12, 2), "Nómina", "PAYROLL", "Juan Pérez", m("12000.00"), "orgs/x/r.pdf", "recibo.pdf"),
                        new FinancialMonth.Item("e2", LocalDate.of(2026, 12, 3), "Nómina 2", "PAYROLL", " ", m("13000.00"), null, null))),
                new FinancialMonth.MonthCharges(new FinancialMonth.ChargeTotals(20, m("30000.00"), m("24000.00")),
                        new FinancialMonth.ChargeTotals(0, m("0.00"), m("0.00"))),
                new FinancialMonth.Delinquency(m("4500.00"), debtors.size(), List.of(new FinancialMonth.Aging("D1_30", 3, m("4500.00")),
                        new FinancialMonth.Aging("D31_60", 0, m("0.00")), new FinancialMonth.Aging("D61_90", 0, m("0.00")),
                        new FinancialMonth.Aging("D90_PLUS", 0, m("0.00"))),
                        debtors.stream().map(u -> new FinancialMonth.UnitDebt(u, 1, m("1500.00"), LocalDate.of(2026, 12, 10))).toList()),
                new FinancialMonth.Cumulative("2026-09", m("54000.00"), m("26000.00"), m("28000.00")), fund);
    }

    @BeforeEach
    void seed() {
        mongo = new MongoTemplate(mongoClient, "condos_finance_it");
        mongo.getDb().drop();
        var boards = new MongoRepositoryFactory(mongo).getRepository(BoardRepository.class);
        org = new ObjectId().toHexString();
        Board b = new Board(); b.orgId = org; b.name = "Torres del Sol";
        board = mongo.save(b).id;
        Board b2 = new Board(); b2.orgId = org; b2.name = "Bosques";
        otherBoard = mongo.save(b2).id;
        u1 = mongo.save(Unit.newUnit(org, board, "Casa 1", "Ana López", null, null)).getId();
        u2 = mongo.save(Unit.newUnit(org, board, "Casa 2", null, null, null)).getId();
        Unit off = Unit.newUnit(org, board, "Casa 3", "Baja", null, null);
        off.setStatus(UnitStatus.INACTIVE);
        mongo.save(off);
        mongo.save(Unit.newUnit(org, otherBoard, "Ajena", "Vecino de otro condominio", null, null));
        billing = mock(BillingFinanceClient.class);
        var names = mock(UserNamesClient.class);
        when(names.names(anyString(), any())).thenReturn(Map.of("adm", "Ana Ruiz", "res", "Luis Pérez"));
        store = new OpeningBalanceStore(mongo);
        service = new FinancialReportService(mongo, boards, billing, store, names, Clock.fixed(NOW, ZoneOffset.UTC));
    }

    @Test
    void residentsVersionDoesNotCarryPersonalDataNorFiles() throws Exception {
        String foreign = mongo.findOne(Query.query(Criteria.where("boardId").is(otherBoard)), Unit.class).getId();
        when(billing.month(eq(org), eq(board), any(), any())).thenReturn(month("2026-12", null, List.of(u1, u2, foreign)));
        var r = service.build(board, YearMonth.of(2026, 12), "res", FinancialReport.RESIDENTS, false);
        assertThat(r.audience()).isEqualTo("residents");
        assertThat(r.delinquency().byUnit()).isNull();
        assertThat(r.delinquency().units()).isEqualTo(3);
        assertThat(r.expenses().items()).allSatisfy(i -> {
            assertThat(i.providerName()).isNull();
            assertThat(i.receiptFileId()).isNull();
            assertThat(i.receiptFileName()).isNull();
        });
        assertThat(r.expenses().items().get(0).hasReceipt()).isTrue();
        assertThat(r.canEditOpeningBalance()).isNull();
        assertThat(r.generatedByName()).isEqualTo("Luis Pérez");
        var json = new ObjectMapper().registerModule(new JavaTimeModule()).disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
                .writeValueAsString(r);
        assertThat(json).doesNotContain("byUnit", "providerName", "receiptFileId", "receiptFileName", "Juan Pérez", "recibo.pdf",
                "orgs/x", "Casa 1", "Ana López", u1, "canEditOpeningBalance");
        assertThat(json).contains("\"hasReceipt\":true", "\"cutoffDate\":\"2026-12-18\"");
    }

    @Test
    void adminVersionJoinsUnitsOfThisBoardOnly() {
        String foreign = mongo.findOne(Query.query(Criteria.where("boardId").is(otherBoard)), Unit.class).getId();
        when(billing.month(eq(org), eq(board), any(), any())).thenReturn(month("2026-12", null, List.of(u1, u2, foreign)));
        var r = service.build(board, YearMonth.of(2026, 12), "adm", FinancialReport.ADMIN, true);
        assertThat(r.unitsActive()).isEqualTo(2);
        assertThat(r.delinquency().byUnit()).extracting(FinancialReport.UnitRow::identifier)
                .containsExactly("Casa 1", "Casa 2", "Unidad sin identificar");
        assertThat(r.delinquency().byUnit().get(0).ownerName()).isEqualTo("Ana López");
        assertThat(r.delinquency().byUnit().get(1).ownerName()).isNull();
        assertThat(r.delinquency().byUnit().get(2).ownerName()).isNull(); // nunca el propietario de otro condominio
        assertThat(r.expenses().items().get(0).providerName()).isEqualTo("Juan Pérez");
        assertThat(r.expenses().items().get(0).receiptFileName()).isEqualTo("recibo.pdf");
        assertThat(r.expenses().items().get(1).providerName()).isNull();
        assertThat(r.balance().mode()).isEqualTo("NONE");
        assertThat(r.canEditOpeningBalance()).isTrue();
        assertThat(r.generatedByName()).isEqualTo("Ana Ruiz");
        verify(billing).month(org, board, YearMonth.of(2026, 12), null);
    }

    @Test
    void openingBalanceModesAndMonthMath() {
        service.saveOpening(board, m("10000.50"), "2026-10-01", "adm");
        when(billing.month(eq(org), eq(board), eq(YearMonth.of(2026, 12)), eq(LocalDate.of(2026, 10, 1))))
                .thenReturn(month("2026-12", new FinancialMonth.Fund(LocalDate.of(2026, 10, 1), m("24000.00"), m("1000.00")), List.of()));
        var r = service.build(board, YearMonth.of(2026, 12), "adm", FinancialReport.ADMIN, true);
        assertThat(r.balance().mode()).isEqualTo("OPENING");
        assertThat(r.balance().monthOpening()).isEqualByComparingTo("33000.50");  // 10,000.50 + 24,000 − 1,000
        assertThat(r.balance().monthClosing()).isEqualByComparingTo("38000.50");  // + 30,000 − 25,000
        assertThat(r.balance().opening().setByName()).isEqualTo("Ana Ruiz");
        // Mes anterior a la fecha del saldo inicial: sin movimientos pedidos a billing.
        when(billing.month(eq(org), eq(board), eq(YearMonth.of(2026, 9)), isNull())).thenReturn(month("2026-09", null, List.of()));
        var sep = service.build(board, YearMonth.of(2026, 9), "res", FinancialReport.RESIDENTS, false);
        assertThat(sep.balance().mode()).isEqualTo("BEFORE_OPENING");
        assertThat(sep.balance().opening().asOf()).isEqualTo(LocalDate.of(2026, 10, 1));
        assertThat(sep.balance().opening().setByName()).isNull(); // residentes: sin quién ni cuándo
        assertThat(sep.balance().opening().setAt()).isNull();
    }

    @Test
    void everyChangeIsAuditedAndValidated() {
        service.saveOpening(board, m("1000"), "2026-09-01", "adm");
        service.saveOpening(board, m("1000.00"), "2026-09-01", "adm2");   // sin cambios → sin auditoría
        service.saveOpening(board, m("-250.75"), "2026-10-01", "adm2");   // negativo permitido
        service.saveOpening(board, m("0"), "2026-10-01", "adm");          // cero permitido
        var h = store.history(board, org, 10);
        assertThat(h).hasSize(3);
        assertThat(h.get(0).oldAmount()).isEqualByComparingTo("-250.75");
        assertThat(h.get(0).newAmount()).isEqualByComparingTo("0");
        assertThat(h.get(1).by()).isEqualTo("adm2");
        assertThat(h.get(1).oldAsOf()).isEqualTo(LocalDate.of(2026, 9, 1));
        assertThat(h.get(1).newAsOf()).isEqualTo(LocalDate.of(2026, 10, 1));
        assertThat(h.get(2).oldAmount()).isNull();
        assertThat(store.find(board, org).orElseThrow().version()).isEqualTo(3);
        assertThat(store.find(board, "otra-org")).isEmpty();

        for (var bad : List.of(new Object[]{m("1.005"), "2026-09-01"}, new Object[]{m("1000"), "2026-09-15"},
                new Object[]{m("1000"), "2027-01-01"}, new Object[]{m("1000"), "x"}, new Object[]{null, "2026-09-01"},
                new Object[]{m("1000000000"), "2026-09-01"}, new Object[]{m("1"), "2016-11-01"})) {
            assertThatThrownBy(() -> service.saveOpening(board, (BigDecimal) bad[0], (String) bad[1], "adm"))
                    .isInstanceOf(CodedException.class)
                    .satisfies(e -> assertThat(((CodedException) e).status()).isEqualTo(HttpStatus.BAD_REQUEST));
        }
        assertThat(store.history(board, org, 10)).hasSize(3);
    }

    @Test
    void concurrentCorrectionsNeverLoseAnAuditEntry() throws Exception {
        service.saveOpening(board, m("1000"), "2026-09-01", "adm");
        int n = 8;
        var pool = java.util.concurrent.Executors.newFixedThreadPool(n);
        var start = new java.util.concurrent.CountDownLatch(1);
        var ok = new java.util.concurrent.atomic.AtomicInteger();
        var conflicts = new java.util.concurrent.atomic.AtomicInteger();
        var futures = new java.util.ArrayList<java.util.concurrent.Future<?>>();
        for (int i = 0; i < n; i++) {
            final int k = i;
            futures.add(pool.submit(() -> {
                start.await();
                try {
                    service.saveOpening(board, m(String.valueOf(2000 + k)), "2026-09-01", "adm" + k);
                    ok.incrementAndGet();
                } catch (CodedException e) {
                    if (e.status() == HttpStatus.CONFLICT) conflicts.incrementAndGet(); else throw e;
                }
                return null;
            }));
        }
        start.countDown();
        for (var f : futures) f.get();
        pool.shutdown();
        assertThat(ok.get() + conflicts.get()).isEqualTo(n);
        assertThat(ok.get()).isGreaterThanOrEqualTo(1);
        // Cada cambio aplicado tiene su entrada; ninguno sin auditar ni auditado sin aplicarse.
        assertThat(store.history(board, org, 50)).hasSize(1 + ok.get());
        assertThat(store.find(board, org).orElseThrow().version()).isEqualTo(1 + ok.get());
        var last = store.history(board, org, 1).get(0);
        assertThat(store.find(board, org).orElseThrow().amount()).isEqualByComparingTo(last.newAmount());
    }

    @Test
    void periodValidation() {
        assertThat(service.period("2026-12")).isEqualTo(YearMonth.of(2026, 12));
        assertThat(service.period("2024-12")).isEqualTo(YearMonth.of(2024, 12));
        for (String bad : List.of("2027-01", "2024-11", "2026-13", "", "dic")) {
            assertThatThrownBy(() -> service.period(bad)).isInstanceOf(CodedException.class)
                    .satisfies(e -> assertThat(((CodedException) e).code()).isEqualTo("PERIOD_INVALID"));
        }
        assertThat(FinancialReportService.fileName("Torres del Sol", "2026-12", false)).isEqualTo("reporte-financiero-torres-del-sol-2026-12.pdf");
        assertThat(FinancialReportService.fileName("Ñandú Árbol", "2026-11", true)).isEqualTo("reporte-financiero-residentes-nandu-arbol-2026-11.pdf");
    }
}
