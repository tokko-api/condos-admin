package com.condos.board.api.dto;

import com.condos.board.model.AttachmentPhase;

import java.time.Instant;

/** S7 BE-1/BE-2: agrega createdAt (ISO), createdBy y phase (BEFORE | AFTER | null = otros). */
public record AttachmentDto(String id, String key, String contentType, Long size, String url,
                            Instant createdAt, String createdBy, AttachmentPhase phase) {}
