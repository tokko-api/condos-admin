package com.condos.board.report;

import org.springframework.stereotype.Component;

import java.util.concurrent.ConcurrentHashMap;

/**
 * S9-02 (ARQ-54): como máximo {@link #MAX_PER_ORG} PDFs del reporte de trabajo generándose a la vez por organización
 * (cada uno lee hasta 120 fotos de MinIO y las decodifica). Contador en memoria de esta instancia de board-api (en prod
 * hay una); el tercero recibe 429 sin esperar. Operaciones atómicas con {@code compute}: sin contadores huérfanos.
 */
@Component
public class ReportConcurrency {

    public static final int MAX_PER_ORG = 2;

    private final ConcurrentHashMap<String, Integer> running = new ConcurrentHashMap<>();

    /** true si reservó un lugar para la org; quien recibe true DEBE llamar {@link #release} en un finally. */
    public boolean tryAcquire(String orgId) {
        boolean[] ok = {false};
        running.compute(orgId, (k, v) -> {
            int n = v == null ? 0 : v;
            if (n >= MAX_PER_ORG) return v;
            ok[0] = true;
            return n + 1;
        });
        return ok[0];
    }

    public void release(String orgId) {
        running.compute(orgId, (k, v) -> v == null || v <= 1 ? null : v - 1);
    }

    /** Para pruebas y diagnóstico. */
    int running(String orgId) {
        return running.getOrDefault(orgId, 0);
    }
}
