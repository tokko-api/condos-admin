package com.condos.board.model;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** S1-06 / QA-R1 / QA-24: generateSlots termina y respeta los límites. */
// SEPARATE_THREAD: con SAME_THREAD un bucle infinito no se interrumpe y el test colgaría.
@Timeout(value = 1, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class AmenityTest {

    private static List<String> slots(String open, String close, Integer minutes) {
        Amenity a = new Amenity();
        a.setOpenTime(open);
        a.setCloseTime(close);
        a.setSlotDurationMinutes(minutes);
        return a.generateSlots();
    }

    @Test
    void regularDay() {
        var s = slots("08:00", "23:00", 60);
        assertThat(s).hasSize(15).startsWith("08:00").endsWith("22:00");
    }

    @Test
    void closeNearMidnightDoesNotLoop() {
        assertThat(slots("22:00", "23:59", 60)).containsExactly("22:00");
        assertThat(slots("23:30", "23:59", 60)).isEmpty();
    }

    @Test
    void wholeDayHalfHourSlots() {
        var s = slots("00:00", "23:59", 30);
        assertThat(s).hasSize(47).startsWith("00:00").endsWith("23:00");
    }

    @Test
    void twoHourSlots() {
        assertThat(slots("20:00", "22:00", 120)).containsExactly("20:00");
    }

    @Test
    void slotLongerThanWindow() {
        assertThat(slots("23:00", "23:30", 60)).isEmpty();
    }

    @Test
    void closeBeforeOpenGivesNoSlots() {
        assertThat(slots("22:00", "08:00", 60)).isEmpty();
    }

    @Test
    void invalid2400FallsIntoCatch() {
        assertThat(slots("08:00", "24:00", 60)).isEmpty();
    }

    @Test
    void zeroOrNegativeSlotIsEmpty() {
        assertThat(slots("08:00", "20:00", 0)).isEmpty();
        assertThat(slots("08:00", "20:00", -15)).isEmpty();
    }

    @Test
    void oneMinuteSlotsAreCapped() {
        assertThat(slots("00:00", "23:59", 1)).hasSize(1439);
    }

    @Test
    void hugeSlotDoesNotOverflow() {
        assertThat(slots("00:00", "23:59", Integer.MAX_VALUE)).isEmpty();
    }
}
