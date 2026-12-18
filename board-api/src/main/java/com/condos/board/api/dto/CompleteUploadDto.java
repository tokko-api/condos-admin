package com.condos.board.api.dto;

import com.condos.board.model.AttachmentPhase;

/** S7 BE-2: {@code phase} opcional (BEFORE | AFTER); un valor fuera del enum → 400. */
public record CompleteUploadDto(String commentId, String key, String contentType, long size, AttachmentPhase phase) {
    public CompleteUploadDto(String commentId, String key, String contentType, long size) {
        this(commentId, key, contentType, size, null);
    }
}
