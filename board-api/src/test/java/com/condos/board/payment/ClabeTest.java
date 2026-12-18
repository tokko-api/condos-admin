package com.condos.board.payment;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.security.MessageDigest;
import java.util.HexFormat;

import static org.assertj.core.api.Assertions.assertThat;

/** S3-04 (A5, QA-S3-04e): vectores compartidos con el frontend y catálogo de bancos. */
class ClabeTest {

    /** SHA-256 de las copias compartidas; el test del frontend tiene las mismas constantes. */
    static final String VECTORS_SHA256 = "0a5bbba573c14b7a8d3932fc9c8f2e3b22f80bb38da8125002d83212006190ed";
    static final String BANKS_SHA256 = "46b78dad6ce8f75c314679443ab19fb721ef1de105434feda3586190a3a661fd";

    static byte[] read(String path) throws Exception {
        try (InputStream in = ClabeTest.class.getResourceAsStream(path)) {
            return in.readAllBytes();
        }
    }

    static String sha256(byte[] b) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(b));
    }

    @Test
    void sharedFilesHaveNotDiverged() throws Exception {
        assertThat(sha256(read("/payment/clabe-vectors.json"))).isEqualTo(VECTORS_SHA256);
        assertThat(sha256(read("/payment/clabe-banks.json"))).isEqualTo(BANKS_SHA256);
    }

    @Test
    void vectors() throws Exception {
        JsonNode v = new ObjectMapper().readTree(read("/payment/clabe-vectors.json"));
        int n = 0;
        for (JsonNode ok : v.get("valid")) {
            String c = ok.get("clabe").asText();
            assertThat(Clabe.check(c)).as(c).isEqualTo(Clabe.Result.VALID);
            assertThat(Clabe.bankName(c)).as(c).contains(ok.get("bank").asText());
            n++;
        }
        for (JsonNode bad : v.get("invalid")) {
            String c = bad.get("clabe").asText();
            assertThat(Clabe.check(c)).as(c).isEqualTo(Clabe.Result.valueOf(bad.get("reason").asText()));
            n++;
        }
        assertThat(n).isGreaterThanOrEqualTo(20);
    }

    @Test
    void nullAndLast4() {
        assertThat(Clabe.check(null)).isEqualTo(Clabe.Result.LENGTH);
        assertThat(Clabe.last4("012180000000000015")).isEqualTo("0015");
        assertThat(Clabe.bankName("999")).isEmpty();
        assertThat(Clabe.banks()).containsEntry("012", "BBVA México").doesNotContainKey("000");
    }
}
