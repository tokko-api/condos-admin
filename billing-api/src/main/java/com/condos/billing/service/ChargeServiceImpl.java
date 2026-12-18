package com.condos.billing.service;

import com.condos.billing.api.dto.CreateExtraordinaryChargeRequest;
import com.condos.billing.jobs.GenerationRunStore;
import com.condos.billing.model.*;
import com.condos.billing.repository.ChargeRepository;
import com.condos.billing.repository.FeeScheduleRepository;
import com.condos.billing.time.BusinessCalendar;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

@Service
@RequiredArgsConstructor
public class ChargeServiceImpl implements ChargeService {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(ChargeServiceImpl.class);

    private final ChargeRepository charges;
    private final FeeScheduleRepository schedules;
    private final BoardApiClient boardApiClient;
    private final BusinessCalendar calendar; // S2-05: fechas de negocio en CDMX
    private final GenerationRunStore runs;   // S3-01: corridas MANUAL registradas

    @Override
    public List<Charge> generateForPeriod(String orgId, String boardId, String period, String bearerToken,
                                          String triggeredBy) {
        // S1-04 / QA-B10: solo cuotas del board DENTRO de la org autorizada.
        List<FeeSchedule> active = schedules.findByOrgIdAndBoardIdAndActiveTrue(orgId, boardId);
        if (active.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "No hay cuotas activas (FeeSchedule) configuradas para boardId=" + boardId);
        }

        var units = boardApiClient.listActiveUnitIds(boardId, bearerToken);
        if (units.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "No hay unidades activas en boardId=" + boardId + " (o board-api no las devolvió)");
        }

        List<String> unitIds = units.stream().map(BoardApiClient.UnitRef::id).toList();
        List<Charge> created = new ArrayList<>();
        var manual = GenerationRunStore.Source.MANUAL;
        for (int i = 0; i < active.size(); i++) {
            FeeSchedule schedule = active.get(i);
            try {
                runs.markRunning(orgId, boardId, schedule.getId(), period, manual);
                var outcome = generateCharges(orgId, boardId, period, List.of(schedule), unitIds);
                runs.markCompleted(orgId, boardId, schedule.getId(), period, manual, triggeredBy, outcome.created().size());
                created.addAll(outcome.created());
            } catch (RuntimeException ex) {
                int partial = ex instanceof PartialGenerationException p ? p.created() : 0;
                for (int j = i; j < active.size(); j++) {
                    try {
                        runs.markFailed(orgId, boardId, active.get(j).getId(), period, manual, triggeredBy,
                                j == i ? partial : 0, ex.getClass().getSimpleName());
                    } catch (RuntimeException inner) {
                        log.error("Unhandled exception", inner);
                    }
                }
                throw ex;
            }
        }
        return created;
    }

    /**
     * S2-06: núcleo de la generación, separado de la obtención de unidades (token del usuario en el botón
     * manual; cliente interno en el job). Uno por unidad×cuota×periodo; si ya existe (consulta previa o
     * {@link DuplicateKeyException} del índice parcial único) cuenta como "ya existía", no como error.
     */
    @Override
    public GenerationOutcome generateCharges(String orgId, String boardId, String period,
                                             List<FeeSchedule> schedulesToApply, List<String> unitIds) {
        List<Charge> created = new ArrayList<>();
        int existing = 0;
        Instant now = calendar.now();

        for (FeeSchedule schedule : schedulesToApply) {
            for (String unitId : unitIds) {
                boolean exists = charges
                        .findByUnitIdAndFeeScheduleIdAndPeriod(unitId, schedule.getId(), period)
                        .isPresent();
                if (exists) {
                    existing++;
                    continue;
                }

                Charge c = Charge.newCharge(
                        orgId, boardId, unitId, schedule.getId(),
                        ChargeType.REGULAR, schedule.getName(), schedule.getAmount(), period,
                        calendar.dueDateFor(period, schedule.getDueDayOfPeriod()), null, now
                );
                try {
                    created.add(charges.save(c));
                } catch (DuplicateKeyException dup) {
                    existing++; // se generó en una corrida concurrente (job + botón): no es un error real
                } catch (RuntimeException ex) {
                    throw new PartialGenerationException(created.size(), ex); // S3-01: conteo real (QA-S3-01l)
                }
            }
        }
        return new GenerationOutcome(created, existing);
    }

    @Override
    public List<Charge> createExtraordinary(String orgId, CreateExtraordinaryChargeRequest req, String bearerToken) {
        List<String> boardUnitIds = boardApiClient.listActiveUnitIds(req.boardId(), bearerToken)
                .stream().map(BoardApiClient.UnitRef::id).toList();
        List<String> unitIds = req.unitIds();
        if (unitIds == null || unitIds.isEmpty()) {
            unitIds = boardUnitIds;
        } else if (!boardUnitIds.containsAll(unitIds)) {
            // S1-04: no se permiten unidades de otro board/org en una cuota extraordinaria.
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Alguna unidad no pertenece a la colonia indicada");
        }
        if (unitIds.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "No hay unidades activas en boardId=" + req.boardId());
        }

        ReceiptKeys.requireChargeAct(orgId, req.boardId(), req.attachmentFileId()); // S8-02
        AssemblyRef assemblyRef = (req.actaNumber() != null || req.actaDate() != null || req.attachmentFileId() != null)
                ? AssemblyRef.builder()
                        .actaNumber(req.actaNumber())
                        .actaDate(req.actaDate())
                        .attachmentFileId(req.attachmentFileId())
                        .build()
                : null;

        // S2-05: por defecto vence a las 00:00 CDMX de hoy + 15 días
        Instant dueDate = req.dueDate() != null ? req.dueDate() : calendar.startOfDay(calendar.today().plusDays(15));
        Instant now = calendar.now();

        List<Charge> created = new ArrayList<>();
        for (String unitId : unitIds) {
            Charge c = Charge.newCharge(
                    orgId, req.boardId(), unitId, null,
                    ChargeType.EXTRAORDINARY, req.concept(), req.amount(), null, dueDate, assemblyRef, now
            );
            created.add(charges.save(c));
        }
        return created;
    }

    @Override
    public Optional<Charge> get(String id) {
        return charges.findById(id);
    }

    @Override
    public Page<Charge> listByUnit(String orgId, String unitId, ChargeStatus status, int page, int size, String sortBy, Sort.Direction dir) {
        var pageable = PageRequest.of(page, size, Sort.by(dir, defaultSort(sortBy)));
        return status != null
                ? charges.findByOrgIdAndUnitIdAndStatus(orgId, unitId, status, pageable)
                : charges.findByOrgIdAndUnitId(orgId, unitId, pageable);
    }

    @Override
    public Page<Charge> listByBoard(String orgId, String boardId, ChargeStatus status, int page, int size, String sortBy, Sort.Direction dir) {
        var pageable = PageRequest.of(page, size, Sort.by(dir, defaultSort(sortBy)));
        return status != null
                ? charges.findByOrgIdAndBoardIdAndStatus(orgId, boardId, status, pageable)
                : charges.findByOrgIdAndBoardId(orgId, boardId, pageable);
    }

    private String defaultSort(String sortBy) {
        return (sortBy == null || sortBy.isBlank()) ? "dueDate" : sortBy;
    }

}
