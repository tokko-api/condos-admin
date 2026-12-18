package com.condos.billing.jobs;

import com.condos.billing.model.Charge;
import com.condos.billing.model.FeeFrequency;
import com.condos.billing.model.FeeSchedule;
import com.condos.billing.repository.ChargeRepository;
import com.condos.billing.repository.FeeScheduleRepository;
import com.condos.billing.service.BoardApiClient;
import com.condos.billing.service.BoardInternalClient;
import com.condos.billing.service.ChargeServiceImpl;
import com.condos.billing.time.BusinessCalendar;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.scheduling.support.CronExpression;

import java.math.BigDecimal;
import java.time.*;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/** S2-06: job de generación con fakes (QA-S2-06d/e/g/h/k/l/m/o, QA-14). */
@ExtendWith(OutputCaptureExtension.class)
class ChargeGenerationJobTest {

    static final ZoneId MX = ZoneId.of("America/Mexico_City");

    /** Fake en memoria de charge_generation_runs. */
    static class FakeRuns implements GenerationRunStore {
        record Attempt(String key, Source source, String triggeredBy, int created, Status status) {}
        final Map<String, Status> m = new HashMap<>();
        final List<Attempt> attempts = new ArrayList<>();
        public Optional<Status> statusOf(String f, String p) { return Optional.ofNullable(m.get(f + ":" + p)); }
        public void markRunning(String o, String b, String f, String p, Source s) {
            if (m.get(f + ":" + p) != Status.COMPLETED) m.put(f + ":" + p, Status.RUNNING);
        }
        public void markCompleted(String o, String b, String f, String p, Source s, String by, int c) {
            m.put(f + ":" + p, Status.COMPLETED);
            attempts.add(new Attempt(f + ":" + p, s, by, c, Status.COMPLETED));
        }
        public void markFailed(String o, String b, String f, String p, Source s, String by, int c, String e) {
            m.put(f + ":" + p, Status.FAILED);
            attempts.add(new Attempt(f + ":" + p, s, by, c, Status.FAILED));
        }
    }

    FeeScheduleRepository schedules = mock(FeeScheduleRepository.class);
    BoardInternalClient boards = mock(BoardInternalClient.class);
    ChargeRepository chargeRepo = mock(ChargeRepository.class);
    FakeRuns runs = new FakeRuns();
    List<Charge> saved = new ArrayList<>();

    static FeeSchedule schedule(String id, String org, String board, FeeFrequency f, int dueDay) {
        FeeSchedule s = FeeSchedule.newSchedule(org, board, "Mantenimiento", new BigDecimal("500.00"), "MXN", f, dueDay, "adm", Instant.EPOCH);
        s.setId(id);
        return s;
    }

    static BoardInternalClient.BoardUnits board(String id, String org, String... units) {
        return new BoardInternalClient.BoardUnits(id, org, true,
                Arrays.stream(units).map(u -> new BoardInternalClient.UnitRef(u, true)).toList());
    }

    @org.junit.jupiter.api.BeforeEach
    void stubRepo() {
        when(chargeRepo.findByUnitIdAndFeeScheduleIdAndPeriod(anyString(), anyString(), anyString()))
                .thenAnswer(i -> saved.stream().filter(c -> c.getUnitId().equals(i.getArgument(0))
                        && c.getFeeScheduleId().equals(i.getArgument(1)) && c.getPeriod().equals(i.getArgument(2))).findFirst());
        when(chargeRepo.save(any())).thenAnswer(i -> { saved.add(i.getArgument(0)); return i.getArgument(0); });
    }

    ChargeGenerationJob job(String instant) {
        var cal = new BusinessCalendar(Clock.fixed(Instant.parse(instant), MX));
        var chargeService = new ChargeServiceImpl(chargeRepo, schedules, mock(BoardApiClient.class), cal, runs);
        return new ChargeGenerationJob(schedules, boards, chargeService, runs, cal, new GenerationEligibility(cal));
    }

    /** QA-S2-06d: el periodo sale de CDMX (no de UTC). */
    @Test
    void periodIsBusinessPeriod() {
        when(schedules.findByActiveTrue()).thenReturn(List.of());
        assertThat(job("2027-03-01T05:59:00Z").run("t").period()).isEqualTo("2027-02");
        assertThat(job("2027-03-01T06:05:00Z").run("t").period()).isEqualTo("2027-03");
        assertThat(job("2027-01-01T05:59:00Z").run("t").period()).isEqualTo("2026-12");
    }

    /** QA-S2-06e. */
    @Test
    void monthlyCronFiresAt0605ZOnDay1() {
        var next = CronExpression.parse("0 5 0 1 * *").next(ZonedDateTime.ofInstant(Instant.parse("2027-02-15T00:00:00Z"), MX));
        assertThat(next.toInstant()).isEqualTo(Instant.parse("2027-03-01T06:05:00Z"));
    }

    /** Generación + QA-S2-06o (dueDate de S2-05) + QA-14 (segunda corrida = 0). */
    @Test
    void generatesOnePerUnitAndScheduleAndSecondRunCreatesNothing() {
        when(schedules.findByActiveTrue()).thenReturn(List.of(schedule("fs1", "A", "B1", FeeFrequency.MONTHLY, 10)));
        when(boards.boardUnits("B1")).thenReturn(board("B1", "A", "u1", "u2"));
        var job = job("2027-02-01T06:05:00Z");

        var first = job.run("monthly");
        assertThat(first.chargesCreated()).isEqualTo(2);
        assertThat(saved).allSatisfy(c -> {
            assertThat(c.getPeriod()).isEqualTo("2027-02");
            assertThat(c.getDueDate()).isEqualTo(Instant.parse("2027-02-10T06:00:00Z"));
            assertThat(c.getOrgId()).isEqualTo("A");
        });
        assertThat(job.run("recovery").chargesCreated()).isZero();
        runs.m.clear(); // aunque se pierda el control de corrida, no duplica
        assertThat(job.run("again").chargesCreated()).isZero();
        assertThat(saved).hasSize(2);
    }

    /** QA-S2-06g / QA-S2-06l: fallo en un board no detiene a los demás; al reanudar solo se generan los pendientes. */
    @Test
    void failureInOneBoardDoesNotStopOthersAndRecoveryCompletesIt(CapturedOutput out) {
        when(schedules.findByActiveTrue()).thenReturn(List.of(
                schedule("f1", "A", "B1", FeeFrequency.MONTHLY, 5),
                schedule("f2", "A", "B2", FeeFrequency.MONTHLY, 5),
                schedule("f3", "A", "B3", FeeFrequency.MONTHLY, 5)));
        when(boards.boardUnits("B1")).thenReturn(board("B1", "A", "u1"));
        when(boards.boardUnits("B2")).thenThrow(new IllegalStateException("timeout")).thenReturn(board("B2", "A", "u2"));
        when(boards.boardUnits("B3")).thenReturn(board("B3", "A", "u3"));
        var job = job("2027-02-01T06:05:00Z");

        var s1 = job.run("monthly");
        assertThat(s1.boardsOk()).isEqualTo(2);
        assertThat(s1.boardsFailed()).isEqualTo(1);
        assertThat(out.getAll()).contains("boardId=B2").contains("con error=1");

        var s2 = job.run("recovery");
        assertThat(s2.boardsOk()).isEqualTo(1);
        assertThat(s2.boardsSkipped()).isEqualTo(2);
        assertThat(s2.chargesCreated()).isEqualTo(1);
        verify(boards, times(1)).boardUnits("B1"); // el 1 no se vuelve a tocar
    }

    /** QA-S2-06k: frecuencias no mensuales → 0 cargos y warn. */
    @Test
    void nonMonthlyIsSkippedWithWarn(CapturedOutput out) {
        when(schedules.findByActiveTrue()).thenReturn(List.of(
                schedule("fa", "A", "B1", FeeFrequency.ANNUAL, 5),
                schedule("fb", "A", "B1", FeeFrequency.BIMONTHLY, 5)));
        var s = job("2027-02-01T06:05:00Z").run("monthly");
        assertThat(s.chargesCreated()).isZero();
        assertThat(saved).isEmpty();
        verifyNoInteractions(boards);
        assertThat(out.getAll()).contains("frecuencia ANNUAL omitida").contains("frecuencia BIMONTHLY omitida");
    }

    /** QA-S2-06k: board inactivo o unidades inactivas → 0. */
    @Test
    void inactiveBoardOrUnitsGenerateNothing() {
        when(schedules.findByActiveTrue()).thenReturn(List.of(schedule("f1", "A", "B1", FeeFrequency.MONTHLY, 5)));
        when(boards.boardUnits("B1")).thenReturn(new BoardInternalClient.BoardUnits("B1", "A", true,
                List.of(new BoardInternalClient.UnitRef("u1", false))));
        assertThat(job("2027-02-01T06:05:00Z").run("t").chargesCreated()).isZero();

        runs.m.clear();
        when(boards.boardUnits("B1")).thenReturn(new BoardInternalClient.BoardUnits("B1", "A", false, List.of()));
        assertThat(job("2027-02-01T06:05:00Z").run("t").chargesCreated()).isZero();
    }

    /** QA-S2-06m: orgId de la cuota ≠ orgId del board → se omite con log y 0 cargos. */
    @Test
    void orgMismatchSkipsBoard(CapturedOutput out) {
        when(schedules.findByActiveTrue()).thenReturn(List.of(schedule("f1", "A", "B1", FeeFrequency.MONTHLY, 5)));
        when(boards.boardUnits("B1")).thenReturn(board("B1", "OTHER", "u1"));
        var s = job("2027-02-01T06:05:00Z").run("t");
        assertThat(s.boardsFailed()).isEqualTo(1);
        assertThat(saved).isEmpty();
        assertThat(runs.m.get("f1:2027-02")).isEqualTo(GenerationRunStore.Status.FAILED);
        assertThat(out.getAll()).contains("no coincide");
    }

    /** QA-S2-06h: recuperación genera el periodo actual faltante, nunca el siguiente. */
    @Test
    void recoveryNeverGeneratesFuturePeriod() {
        when(schedules.findByActiveTrue()).thenReturn(List.of(schedule("f1", "A", "B1", FeeFrequency.MONTHLY, 31)));
        when(boards.boardUnits("B1")).thenReturn(board("B1", "A", "u1"));
        job("2027-04-01T05:00:00Z").run("startup"); // 31-mar 23:00 CDMX
        assertThat(saved).singleElement().satisfies(c -> assertThat(c.getPeriod()).isEqualTo("2027-03"));
    }

    /** QA-14/15: DuplicateKeyException del índice cuenta como "ya existía", no como error. */
    @Test
    void duplicateKeyCountsAsExisting() {
        var cal = new BusinessCalendar(Clock.fixed(Instant.parse("2027-02-01T06:05:00Z"), MX));
        var repo = mock(ChargeRepository.class);
        when(repo.findByUnitIdAndFeeScheduleIdAndPeriod(anyString(), anyString(), anyString())).thenReturn(Optional.empty());
        when(repo.save(any())).thenThrow(new DuplicateKeyException("uq_regular_unit_schedule_period"));
        var svc = new ChargeServiceImpl(repo, schedules, mock(BoardApiClient.class), cal, runs);
        var out = svc.generateCharges("A", "B1", "2027-02",
                List.of(schedule("f1", "A", "B1", FeeFrequency.MONTHLY, 5)), List.of("u1", "u2"));
        assertThat(out.created()).isEmpty();
        assertThat(out.alreadyExisting()).isEqualTo(2);
    }

    // ---------------------------------------------------------------- S3-01 (ARQ-15, D7)

    private void oneBoard(FeeSchedule... fs) {
        when(schedules.findByActiveTrue()).thenReturn(List.of(fs));
        when(boards.boardUnits("B1")).thenReturn(board("B1", "A", "u1", "u2"));
    }

    /** QA-S3-01a: dueDay=10 → días 8 y 10 generan; 11 no (mutación: quitar la comparación del día). */
    @Test
    void d7_recoveryGeneratesOnlyUpToDueDay() {
        oneBoard(schedule("f1", "A", "B1", FeeFrequency.MONTHLY, 10));
        assertThat(job("2027-01-08T18:00:00Z").run("recovery").chargesCreated()).isEqualTo(2);
        saved.clear(); runs.m.clear();
        assertThat(job("2027-01-10T18:00:00Z").run("recovery").chargesCreated()).isEqualTo(2);
        saved.clear(); runs.m.clear();
        assertThat(job("2027-01-11T18:00:00Z").run("recovery").chargesCreated()).isZero();
        assertThat(saved).isEmpty();
    }

    /** QA-S3-01d/e: borde de medianoche CDMX (cambiar ≤ por &lt; o usar UTC hace fallar). */
    @Test
    void d7_midnightBorderIsCdmx() {
        oneBoard(schedule("f1", "A", "B1", FeeFrequency.MONTHLY, 10));
        assertThat(job("2027-01-11T05:59:59Z").run("recovery").chargesCreated()).isEqualTo(2); // 10-ene 23:59 CDMX
        saved.clear(); runs.m.clear();
        assertThat(job("2027-01-11T06:00:00Z").run("recovery").chargesCreated()).isZero();     // 11-ene 00:00 CDMX
    }

    /** QA-S3-01f: dueDay acotado al fin de mes (31 en feb-2027 → 28; 30 en feb-2028 → 29). */
    @Test
    void d7_dueDayIsClampedToEndOfMonth() {
        oneBoard(schedule("f1", "A", "B1", FeeFrequency.MONTHLY, 31));
        assertThat(job("2027-02-28T18:00:00Z").run("recovery").chargesCreated()).isEqualTo(2);
        saved.clear(); runs.m.clear();
        oneBoard(schedule("f1", "A", "B1", FeeFrequency.MONTHLY, 30));
        assertThat(job("2028-02-29T18:00:00Z").run("recovery").chargesCreated()).isEqualTo(2);
    }

    /** QA-S3-01c / criterio 1: cuota creada el 15 con dueDay=10 → no se cobra enero el 16; sí febrero el día 1. */
    @Test
    void d7_scheduleCreatedAfterDueDayStartsNextMonth() {
        oneBoard(schedule("f1", "A", "B1", FeeFrequency.MONTHLY, 10));
        assertThat(job("2027-01-16T06:20:00Z").run("recovery").chargesCreated()).isZero();
        assertThat(job("2027-01-16T06:20:00Z").run("startup").chargesCreated()).isZero();
        assertThat(job("2027-02-01T06:05:00Z").run("monthly").chargesCreated()).isEqualTo(2);
        assertThat(saved).allSatisfy(c -> assertThat(c.getPeriod()).isEqualTo("2027-02"));
    }

    /** QA-S3-01g: la regla es POR CUOTA (dueDay 5 y 20, recuperación el día 10 → solo la de 20). */
    @Test
    void d7_isEvaluatedPerSchedule() {
        oneBoard(schedule("f5", "A", "B1", FeeFrequency.MONTHLY, 5), schedule("f20", "A", "B1", FeeFrequency.MONTHLY, 20));
        assertThat(job("2027-01-10T18:00:00Z").run("recovery").chargesCreated()).isEqualTo(2);
        assertThat(saved).allSatisfy(c -> assertThat(c.getFeeScheduleId()).isEqualTo("f20"));
    }

    /** QA-S3-01m: fuera de ventana D7 lo dice el log (no es silencioso). */
    @Test
    void d7_outOfWindowIsLogged(CapturedOutput out) {
        oneBoard(schedule("f1", "A", "B1", FeeFrequency.MONTHLY, 10));
        job("2027-01-12T18:00:00Z").run("startup");
        assertThat(out.getAll()).contains("cuota f1 fuera de ventana D7 para 2027-01").contains("Generar cargos");
    }

    /** QA-S3-01n: la corrida del día 1 no aplica D7 (comportamiento del Sprint 2). */
    @Test
    void monthlyRunIsAlwaysEligible() {
        oneBoard(schedule("f1", "A", "B1", FeeFrequency.MONTHLY, 1));
        assertThat(job("2027-02-01T06:05:00Z").run("monthly").chargesCreated()).isEqualTo(2);
        assertThat(runs.attempts).singleElement().satisfies(a -> {
            assertThat(a.source()).isEqualTo(GenerationRunStore.Source.SCHEDULED);
            assertThat(a.triggeredBy()).isEqualTo(GenerationRunStore.SYSTEM);
        });
    }

    /** QA-S3-01h: corrida MANUAL el día 3; cuota nueva con dueDay=20 el día 4 → la recuperación del 5 SÍ la cobra. */
    @Test
    void newScheduleIsNotBlockedByCompletedRunOfAnotherSchedule() {
        var api = mock(BoardApiClient.class);
        var cal = new BusinessCalendar(Clock.fixed(Instant.parse("2027-01-03T18:00:00Z"), MX));
        var svc = new ChargeServiceImpl(chargeRepo, schedules, api, cal, runs);
        var old = schedule("f-old", "A", "B1", FeeFrequency.MONTHLY, 2);
        when(schedules.findByOrgIdAndBoardIdAndActiveTrue("A", "B1")).thenReturn(List.of(old));
        when(api.listActiveUnitIds("B1", "tok")).thenReturn(List.of(
                new BoardApiClient.UnitRef("u1", "101", null, "B1", "A"), new BoardApiClient.UnitRef("u2", "102", null, "B1", "A")));
        assertThat(svc.generateForPeriod("A", "B1", "2027-01", "tok", "admin-sub")).hasSize(2);

        oneBoard(old, schedule("f-new", "A", "B1", FeeFrequency.MONTHLY, 20));
        var s = job("2027-01-05T18:00:00Z").run("recovery");
        assertThat(s.chargesCreated()).isEqualTo(2);
        assertThat(saved.stream().filter(c -> c.getFeeScheduleId().equals("f-new"))).hasSize(2);
        assertThat(saved.stream().filter(c -> c.getFeeScheduleId().equals("f-old"))).hasSize(2); // no se duplicó
    }

    /** QA-S3-01b/k + criterio 4: manual registra MANUAL con el sub; la recuperación después no regenera; 2.ª manual = 0 y se registra. */
    @Test
    void manualRunIsRecordedAndRecoverySkipsIt() {
        var api = mock(BoardApiClient.class);
        var cal = new BusinessCalendar(Clock.fixed(Instant.parse("2027-01-05T18:00:00Z"), MX));
        var svc = new ChargeServiceImpl(chargeRepo, schedules, api, cal, runs);
        var fs = schedule("f1", "A", "B1", FeeFrequency.MONTHLY, 10);
        when(schedules.findByOrgIdAndBoardIdAndActiveTrue("A", "B1")).thenReturn(List.of(fs));
        when(api.listActiveUnitIds("B1", "tok")).thenReturn(List.of(new BoardApiClient.UnitRef("u1", "101", null, "B1", "A")));

        assertThat(svc.generateForPeriod("A", "B1", "2027-01", "tok", "admin-sub")).hasSize(1);
        assertThat(svc.generateForPeriod("A", "B1", "2027-01", "tok", "admin-sub")).isEmpty();
        assertThat(runs.attempts).hasSize(2).allSatisfy(a -> {
            assertThat(a.source()).isEqualTo(GenerationRunStore.Source.MANUAL);
            assertThat(a.triggeredBy()).isEqualTo("admin-sub");
            assertThat(a.status()).isEqualTo(GenerationRunStore.Status.COMPLETED);
        });
        assertThat(runs.attempts.get(1).created()).isZero();

        oneBoard(fs);
        var s = job("2027-01-06T18:00:00Z").run("recovery");
        assertThat(s.chargesCreated()).isZero();
        assertThat(s.boardsSkipped()).isEqualTo(1);
        verifyNoInteractions(boards);
    }

    /** QA-S3-01l: falla a mitad → FAILED con el conteo real; la recuperación completa lo que falta. */
    @Test
    void failureMidwayRecordsRealCountAndRecoveryCompletes() {
        oneBoard(schedule("f1", "A", "B1", FeeFrequency.MONTHLY, 10));
        when(boards.boardUnits("B1")).thenReturn(board("B1", "A", "u1", "u2", "u3"));
        when(chargeRepo.save(any()))
                .thenAnswer(i -> { saved.add(i.getArgument(0)); return i.getArgument(0); })
                .thenThrow(new IllegalStateException("mongo down"))
                .thenAnswer(i -> { saved.add(i.getArgument(0)); return i.getArgument(0); });
        saved.clear(); // el re-stub invoca la respuesta anterior con null
        var s1 = job("2027-01-05T18:00:00Z").run("recovery");
        assertThat(s1.boardsFailed()).isEqualTo(1);
        assertThat(runs.attempts).singleElement().satisfies(a -> {
            assertThat(a.status()).isEqualTo(GenerationRunStore.Status.FAILED);
            assertThat(a.created()).isEqualTo(1);
        });
        var s2 = job("2027-01-06T18:00:00Z").run("recovery");
        assertThat(s2.chargesCreated()).isEqualTo(2);
        assertThat(saved).hasSize(3);
    }
}
