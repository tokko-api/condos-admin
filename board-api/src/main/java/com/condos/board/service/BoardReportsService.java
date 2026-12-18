package com.condos.board.service;

import com.condos.board.api.dto.BoardReportRes;

import java.time.LocalDate;

public interface BoardReportsService {
    BoardReportRes buildReport(String orgId, LocalDate from, LocalDate to);
    String        buildCsv(String orgId, LocalDate from, LocalDate to);
    byte[]        buildXlsx(String orgId, LocalDate from, LocalDate to);
    byte[]        buildPdf(String orgId, LocalDate from, LocalDate to);

    // S7-01 (ARQ-39b): scope != null = solo esos boards (SUPERVISOR); null = toda la org.
    BoardReportRes buildReport(String orgId, LocalDate from, LocalDate to, java.util.Set<String> scope);
    String        buildCsv(String orgId, LocalDate from, LocalDate to, java.util.Set<String> scope);
    byte[]        buildXlsx(String orgId, LocalDate from, LocalDate to, java.util.Set<String> scope);
    byte[]        buildPdf(String orgId, LocalDate from, LocalDate to, java.util.Set<String> scope);
}
