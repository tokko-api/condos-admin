package com.condos.board.api.dto;

import jakarta.validation.constraints.NotBlank;

public record CreateTaskRequest(
        @NotBlank String title,
        String description,
        String assigneeId,
        String dueDate,
        String unitId // S11-03 (ARQ-70): unidad elegida en el shell del condómino; el servidor valida que sea suya
) {}