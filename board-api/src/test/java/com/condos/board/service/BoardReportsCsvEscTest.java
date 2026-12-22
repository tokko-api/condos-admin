package com.condos.board.service;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** S9-REV-01: inyección CSV en las celdas de texto del CSV de Trabajo. */
class BoardReportsCsvEscTest {

    @Test
    void formulaStartsAreNeutralized() {
        assertThat(BoardReportsServiceImpl.esc("=Torres")).isEqualTo("'=Torres");
        assertThat(BoardReportsServiceImpl.esc("+52")).isEqualTo("'+52");
        assertThat(BoardReportsServiceImpl.esc("-1")).isEqualTo("'-1");
        assertThat(BoardReportsServiceImpl.esc("@SUM(A1)")).isEqualTo("'@SUM(A1)");
        assertThat(BoardReportsServiceImpl.esc("\tTab")).isEqualTo("'\tTab");
        assertThat(BoardReportsServiceImpl.esc("\rCR")).isEqualTo("\"'\rCR\"");
    }

    @Test
    void apostropheGoesBeforeRfc4180Quoting() {
        assertThat(BoardReportsServiceImpl.esc("=HYPERLINK(\"http://x\",\"clic\")"))
                .isEqualTo("\"'=HYPERLINK(\"\"http://x\"\",\"\"clic\"\")\"");
    }

    @Test
    void plainTextIsUnchanged() {
        assertThat(BoardReportsServiceImpl.esc("Torres del Sol")).isEqualTo("Torres del Sol");
        assertThat(BoardReportsServiceImpl.esc("Uno, dos")).isEqualTo("\"Uno, dos\"");
        assertThat(BoardReportsServiceImpl.esc("")).isEmpty();
        assertThat(BoardReportsServiceImpl.esc(null)).isEmpty();
    }
}
