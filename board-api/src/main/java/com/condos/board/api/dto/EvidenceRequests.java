package com.condos.board.api.dto;

import com.condos.board.model.AttachmentPhase;

/** S8-01: cuerpos de BE-8.1 (retirar) y BE-8.2 (cambiar fase). */
public final class EvidenceRequests {
    private EvidenceRequests() {}

    public record Remove(String reason) {}

    public record ChangePhase(AttachmentPhase phase) {}
}
