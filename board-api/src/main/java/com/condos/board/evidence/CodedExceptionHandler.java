package com.condos.board.evidence;

import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/** S8-01: cuerpo {@code {code, message, status, timestamp}} para {@link CodedException}. */
@RestControllerAdvice
@Order(Ordered.HIGHEST_PRECEDENCE)
public class CodedExceptionHandler {

    @ExceptionHandler(CodedException.class)
    public ResponseEntity<Map<String, Object>> handle(CodedException ex) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", ex.code());
        body.put("message", ex.getMessage());
        body.put("status", ex.status().value());
        body.put("timestamp", Instant.now().toString());
        return ResponseEntity.status(ex.status()).body(body);
    }
}
