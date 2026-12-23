package com.condos.board.service;

import com.condos.board.model.Amenity;
import com.condos.board.model.AmenityStatus;
import com.condos.board.model.Reservation;
import com.condos.board.model.ReservationStatus;
import com.condos.board.repository.AmenityRepository;
import com.condos.board.repository.ReservationRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/** S10-02 (ARQ-65): "hoy" y los horarios pasados se evalúan en hora de CDMX con un Clock fijo. */
class ReservationServiceClockTest {

    // 21:00 en CDMX del 22-dic-2026 = 03:00 UTC del 23-dic (CDMX es UTC-6 todo el año desde 2022)
    static final Clock AT_21_CDMX = Clock.fixed(Instant.parse("2026-12-23T03:00:00Z"), ZoneOffset.UTC);
    static final LocalDate TODAY_CDMX = LocalDate.of(2026, 12, 22);

    ReservationRepository repo = mock(ReservationRepository.class);
    AmenityRepository amenities = mock(AmenityRepository.class);
    ReservationService svc = new ReservationService(repo, amenities, AT_21_CDMX);

    @BeforeEach
    void setUp() {
        Amenity a = Amenity.builder().id("am1").orgId("o").boardId("b").name("Asador")
                .status(AmenityStatus.ACTIVE).openTime("08:00").closeTime("23:00").slotDurationMinutes(60)
                .advanceBookingDays(30).build();
        when(amenities.findById("am1")).thenReturn(Optional.of(a));
        when(repo.save(any())).thenAnswer(inv -> inv.getArgument(0));
    }

    private static void assertStatus(Runnable r, HttpStatus st, String msgPart) {
        assertThatThrownBy(r::run).isInstanceOfSatisfying(ResponseStatusException.class, e -> {
            assertThat(e.getStatusCode()).isEqualTo(st);
            assertThat(e.getReason()).contains(msgPart);
        });
    }

    @Test
    void todayInCdmxAt21WithFutureSlotIsCreated() {
        Reservation r = svc.create("am1", "u1", "c1", TODAY_CDMX, "22:00", 2, null);
        assertThat(r.getDate()).isEqualTo(TODAY_CDMX);
        assertThat(r.getEndTime()).isEqualTo("23:00");
    }

    @Test
    void todayInCdmxWithPastSlotIs400InSpanish() {
        assertStatus(() -> svc.create("am1", "u1", "c1", TODAY_CDMX, "20:00", 2, null), HttpStatus.BAD_REQUEST, "ya pasó");
        assertStatus(() -> svc.create("am1", "u1", "c1", TODAY_CDMX, "21:00", 2, null), HttpStatus.BAD_REQUEST, "ya pasó");
        verify(repo, never()).save(any());
    }

    @Test
    void yesterdayInCdmxIsPastDate() {
        assertStatus(() -> svc.create("am1", "u1", "c1", TODAY_CDMX.minusDays(1), "22:00", 2, null),
                HttpStatus.BAD_REQUEST, "fecha pasada");
    }

    @Test
    void advanceWindowCountsFromCdmxToday() {
        // 30 días desde el 22 (CDMX) = 21-ene; el 22-ene queda fuera aunque en UTC ya sea 23-dic
        svc.create("am1", "u1", "c1", TODAY_CDMX.plusDays(30), "10:00", 1, null);
        assertStatus(() -> svc.create("am1", "u1", "c1", TODAY_CDMX.plusDays(31), "10:00", 1, null),
                HttpStatus.BAD_REQUEST, "anticipación");
    }

    @Test
    void updateToPastSlotTodayIs400ButNoteOnlyEditIsAllowed() {
        Reservation existing = Reservation.newReservation("o", "b", "am1", "u1", "c1", TODAY_CDMX, "20:00", "21:00", 2, null);
        existing.setId("r1");
        when(repo.findById("r1")).thenReturn(Optional.of(existing));
        when(repo.findByAmenityIdAndUnitIdAndDateAndStatus(any(), any(), any(), eq(ReservationStatus.CONFIRMED)))
                .thenReturn(List.of(existing));
        // solo la nota, mismo horario (ya empezado) → se permite
        assertThat(svc.update("r1", TODAY_CDMX, "20:00", 2, "llevo hielo").getNote()).isEqualTo("llevo hielo");
        // mover a otro horario que ya pasó → 400
        assertStatus(() -> svc.update("r1", TODAY_CDMX, "19:00", 2, null), HttpStatus.BAD_REQUEST, "ya pasó");
    }
}
