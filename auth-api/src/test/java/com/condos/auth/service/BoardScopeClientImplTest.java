package com.condos.auth.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** S10-01/S10-03: personas con acceso de una unidad de board-api (lista nueva o campo viejo). */
class BoardScopeClientImplTest {

    final ObjectMapper m = new ObjectMapper();

    @Test
    void readsTheListAndFallsBackToTheOldField() throws Exception {
        assertThat(BoardScopeClientImpl.residents(m.readTree("{\"residentUserId\":\"a\",\"residentUserIds\":[\"a\",\"b\"]}")))
                .containsExactly("a", "b");
        assertThat(BoardScopeClientImpl.residents(m.readTree("{\"residentUserId\":\"a\"}"))).containsExactly("a");
        assertThat(BoardScopeClientImpl.residents(m.readTree("{\"residentUserIds\":[]}"))).isEmpty();
        assertThat(BoardScopeClientImpl.residents(m.readTree("{}"))).isEmpty();
    }
}
