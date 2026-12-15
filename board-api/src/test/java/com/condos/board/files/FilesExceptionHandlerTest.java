package com.condos.board.files;

import org.junit.jupiter.api.Test;
import org.springframework.web.multipart.MaxUploadSizeExceededException;

import static org.assertj.core.api.Assertions.assertThat;

/** S2-04 / QA-S2-04g: multipart mayor al límite → 413 con cuerpo JSON propio. */
class FilesExceptionHandlerTest {
    @Test
    void maxUploadIs413Json() {
        var r = new FilesExceptionHandler().tooLarge(new MaxUploadSizeExceededException(10L * 1024 * 1024));
        assertThat(r.getStatusCode().value()).isEqualTo(413);
        assertThat(r.getBody()).isNotNull();
        assertThat(r.getBody().toString()).contains("10 MB");
    }
}
