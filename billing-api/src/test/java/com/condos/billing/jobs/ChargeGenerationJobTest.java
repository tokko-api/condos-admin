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
        final Map<String, Status> m = new HashMap<>();
        public Optional<Status> statusOf(String b, String p) { return Optional.ofNullable(m.get(b + ":" + p)); }
        public void markRunning(String o, String b, String p) { m.put(b + ":" + p, Status.RUNNING); }
        public void markCompleted(String b, String p, int c) { m.put(b + ":" + p, Status.COMPLETED); }
        public void markFailed(String b, String p, String e) { m.put(b + ":" + p, Status.FAILED); }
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
        var chargeService = new ChargeServiceImpl(chargeRepo, schedules, mock(BoardApiClient.class), cal);
        return new ChargeGenerationJob(schedules, boards, chargeService, runs, cal);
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
        assertThat(runs.m.get("B1:2027-02")).isEqualTo(GenerationRunStore.Status.FAILED);
        assertThat(out.getAll()).contains("no coincide");
    }

    /** QA-S2-06h: recuperación genera el periodo actual faltante, nunca el siguiente. */
    @Test
    void recoveryNeverGeneratesFuturePeriod() {
        when(schedules.findByActiveTrue()).thenReturn(List.of(schedule("f1", "A", "B1", FeeFrequency.MONTHLY, 5)));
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
        var svc = new ChargeServiceImpl(repo, schedules, mock(BoardApiClient.class), cal);
        var out = svc.generateCharges("A", "B1", "2027-02",
                List.of(schedule("f1", "A", "B1", FeeFrequency.MONTHLY, 5)), List.of("u1", "u2"));
        assertThat(out.created()).isEmpty();
        assertThat(out.alreadyExisting()).isEqualTo(2);
    }
}
