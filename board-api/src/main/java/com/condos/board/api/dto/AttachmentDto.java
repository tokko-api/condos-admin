package com.condos.board.api.dto;

import com.condos.board.model.AttachmentPhase;

import java.time.Instant;

/**
 * S7 BE-1/BE-2: agrega createdAt (ISO), createdBy y phase (BEFORE | AFTER | null = otros).
 * S8-01 (BE-8.3): {@code permissions} calculado en el servidor para el usuario del JWT (el FE no duplica reglas).
 */
public record AttachmentDto(String id, String key, String contentType, Long size, String url,
                            Instant createdAt, String createdBy, AttachmentPhase phase,
                            Permissions permissions) {

    /** Qué puede hacer el usuario actual con esta evidencia. */
    public record Permissions(boolean remove, boolean reasonRequired, boolean changePhase) {
        public static final Permissions NONE = new Permissions(false, false, false);
    }

    public AttachmentDto(String id, String key, String contentType, Long size, String url,
                         Instant createdAt, String createdBy, AttachmentPhase phase) {
        this(id, key, contentType, size, url, createdAt, createdBy, phase, Permissions.NONE);
    }
}
