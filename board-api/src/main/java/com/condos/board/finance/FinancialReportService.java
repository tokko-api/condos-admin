package com.condos.board.finance;

import com.condos.board.evidence.CodedException;
import com.condos.board.model.Board;
import com.condos.board.model.Unit;
import com.condos.board.model.UnitStatus;
import com.condos.board.report.SpanishDates;
import com.condos.board.repository.BoardRepository;
import com.condos.board.users.UserNamesClient;
import com.condos.shared.dto.FinancialMonth;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.text.Normalizer;
import java.time.*;
import java.util.*;


/**
 * S11-06 (BE-11.6-2 / BE-11.6-5): arma el reporte financiero de un condominio y un mes. Las cifras las calcula
 * billing-api ({@link BillingFinanceClient}); aquí se agregan el nombre del condominio, las unidades activas, la
 * identificación de las unidades con adeudo (solo administración), quién lo genera y el saldo inicial. La
 * autorización y el {@code audience} los decide el controlador; la versión para residentes se recorta AQUÍ, en el
 * servidor (no viaja el detalle por unidad, el proveedor ni los archivos).
 */
@Service
public class FinancialReportService {

    public static final int MAX_MONTHS_BACK = 24;
    /** Saldo inicial: fecha de corte de hasta 10 años atrás; monto con 2 decimales y tope razonable. */
    public static final int OPENING_MAX_MONTHS_BACK = 120;
    public static final BigDecimal OPENING_MAX_ABS = new BigDecimal("999999999.99");
    static final String UNKNOWN_STAFF = "Personal de la administración";
    static final String UNKNOWN_RESIDENT = "Condómino";

    private final MongoTemplate mongo;
    private final BoardRepository boards;
    private final BillingFinanceClient billing;
    private final OpeningBalanceStore openings;
    private final UserNamesClient names;
    private final Clock clock;

    @Autowired
    public FinancialReportService(MongoTemplate mongo, BoardRepository boards, BillingFinanceClient billing,
                                  OpeningBalanceStore openings, UserNamesClient names) {
        this(mongo, boards, billing, openings, names, Clock.systemUTC());
    }

    public FinancialReportService(MongoTemplate mongo, BoardRepository boards, BillingFinanceClient billing,
                                  OpeningBalanceStore openings, UserNamesClient names, Clock clock) {
        this.mongo = mongo;
        this.boards = boards;
        this.billing = billing;
        this.openings = openings;
        this.names = names;
        this.clock = clock;
    }

    /** "AAAA-MM", no futuro (CDMX) y de hasta 24 meses atrás; si no → 400 PERIOD_INVALID. */
    public YearMonth period(String raw) {
        YearMonth p;
        try {
            p = YearMonth.parse(raw == null ? "" : raw);
        } catch (Exception ex) {
            throw new CodedException(HttpStatus.BAD_REQUEST, "PERIOD_INVALID", "El mes debe tener el formato AAAA-MM");
        }
        YearMonth now = YearMonth.now(clock.withZone(SpanishDates.CDMX));
        if (p.isAfter(now)) throw new CodedException(HttpStatus.BAD_REQUEST, "PERIOD_INVALID", "No se puede reportar un mes futuro");
        if (p.isBefore(now.minusMonths(MAX_MONTHS_BACK))) {
            throw new CodedException(HttpStatus.BAD_REQUEST, "PERIOD_INVALID", "Elige un mes de los últimos 24");
        }
        return p;
    }

    public Board board(String boardId) {
        return boards.findById(boardId).orElseThrow(() -> new CodedException(HttpStatus.NOT_FOUND, "NOT_FOUND", "El condominio no existe"));
    }

    /**
     * @param audience  {@link FinancialReport#ADMIN} o {@link FinancialReport#RESIDENTS} (lo decide el controlador)
     * @param canEdit   ¿quien pide puede registrar o corregir el saldo inicial? (solo ADMINISTRADOR/SUPERADMIN)
     */
    public FinancialReport build(String boardId, YearMonth p, String requesterId, String audience, boolean canEdit) {
        Board board = board(boardId);
        boolean residents = FinancialReport.RESIDENTS.equals(audience);
        LocalDate start = p.atDay(1);
        var opening = openings.find(boardId, board.orgId).orElse(null);
        boolean openingApplies = opening != null && !opening.asOf().isAfter(start);
        FinancialMonth m = billing.month(board.orgId, boardId, p, openingApplies ? opening.asOf() : null);

        int unitsActive = (int) mongo.count(Query.query(Criteria.where("boardId").is(boardId).and("orgId").is(board.orgId)
                .and("status").is(UnitStatus.ACTIVE)), Unit.class);

        Set<String> ids = new HashSet<>();
        if (requesterId != null) ids.add(requesterId);
        if (opening != null && opening.setBy() != null && !residents) ids.add(opening.setBy());
        Map<String, String> nameById = names.names(board.orgId, ids);
        String by = requesterId == null ? null : nameById.get(requesterId);
        if (by == null) by = residents ? UNKNOWN_RESIDENT : UNKNOWN_STAFF;

        // Gastos: residentes sin proveedor ni archivo (solo "tiene comprobante").
        var items = m.expenses().items().stream().map(i -> {
            boolean has = i.receiptFileId() != null && !i.receiptFileId().isBlank();
            return residents
                    ? new FinancialReport.ExpenseItem(i.id(), i.expenseDate(), i.concept(), i.category(), null, i.amount(), has, null, null)
                    : new FinancialReport.ExpenseItem(i.id(), i.expenseDate(), i.concept(), i.category(), blankToNull(i.providerName()),
                            i.amount(), has, has ? i.receiptFileId() : null, has ? i.receiptFileName() : null);
        }).toList();
        var expenses = new FinancialReport.Expenses(m.expenses().total(), m.expenses().count(), m.expenses().withReceipt(),
                m.expenses().byCategory(), items);

        List<FinancialReport.UnitRow> byUnit = null;
        if (!residents) {
            var debts = m.delinquency().byUnit() == null ? List.<FinancialMonth.UnitDebt>of() : m.delinquency().byUnit();
            Map<String, Unit> unitById = new HashMap<>();
            if (!debts.isEmpty()) {
                var uq = Query.query(Criteria.where("_id").in(debts.stream().map(FinancialMonth.UnitDebt::unitId).toList())
                        .and("boardId").is(boardId).and("orgId").is(board.orgId));
                uq.fields().include("identifier").include("ownerName");
                for (Unit u : mongo.find(uq, Unit.class)) unitById.put(u.getId(), u);
            }
            byUnit = debts.stream().map(d -> {
                Unit u = unitById.get(d.unitId());
                return new FinancialReport.UnitRow(d.unitId(), u == null || u.getIdentifier() == null ? "Unidad sin identificar" : u.getIdentifier(),
                        u == null ? null : blankToNull(u.getOwnerName()), d.charges(), d.amount(), d.oldestDueDate());
            }).toList();
        }
        var delinquency = new FinancialReport.Delinquency(m.delinquency().amount(), m.delinquency().units(), m.delinquency().aging(), byUnit);

        FinancialReport.Balance balance;
        if (opening == null) {
            balance = new FinancialReport.Balance("NONE", null, null, null, m.cumulative());
        } else {
            var op = new FinancialReport.Opening(scale(opening.amount()), opening.asOf(), residents ? null : opening.setAt(),
                    residents ? null : nameById.getOrDefault(opening.setBy(), UNKNOWN_STAFF));
            if (openingApplies && m.fund() != null) {
                BigDecimal monthOpening = scale(opening.amount().add(m.fund().income()).subtract(m.fund().expenses()));
                BigDecimal monthClosing = scale(monthOpening.add(m.income().total()).subtract(m.expenses().total()));
                balance = new FinancialReport.Balance("OPENING", op, monthOpening, monthClosing, m.cumulative());
            } else {
                balance = new FinancialReport.Balance("BEFORE_OPENING", op, null, null, m.cumulative());
            }
        }

        return new FinancialReport(new FinancialReport.BoardRef(board.id, board.name), m.period(), m.cutoffDate(), m.inProgress(),
                residents ? FinancialReport.RESIDENTS : FinancialReport.ADMIN, clock.instant(), by, unitsActive, m.income(), expenses,
                m.monthCharges(), delinquency, balance, residents ? null : canEdit);
    }

    /** Valida y guarda el saldo inicial (monto con hasta 2 decimales, puede ser 0 o negativo; fecha = día 1 de un mes). */
    public OpeningBalanceStore.OpeningBalance saveOpening(String boardId, BigDecimal amount, String asOfRaw, String by) {
        Board board = board(boardId);
        if (amount == null) throw invalid("Escribe el monto del saldo inicial.");
        if (amount.stripTrailingZeros().scale() > 2) throw invalid("El monto admite hasta 2 decimales.");
        if (amount.abs().compareTo(OPENING_MAX_ABS) > 0) throw invalid("El monto es demasiado grande.");
        LocalDate asOf;
        try {
            asOf = LocalDate.parse(asOfRaw == null ? "" : asOfRaw);
        } catch (Exception ex) {
            throw invalid("Elige la fecha del saldo inicial.");
        }
        if (asOf.getDayOfMonth() != 1) throw invalid("El saldo inicial debe ser al día 1 de un mes.");
        YearMonth now = YearMonth.now(clock.withZone(SpanishDates.CDMX));
        if (YearMonth.from(asOf).isAfter(now)) throw invalid("La fecha del saldo inicial no puede ser futura.");
        if (YearMonth.from(asOf).isBefore(now.minusMonths(OPENING_MAX_MONTHS_BACK))) throw invalid("La fecha del saldo inicial es demasiado antigua.");
        return openings.save(boardId, board.orgId, amount.setScale(2, RoundingMode.UNNECESSARY), asOf, by, clock.instant());
    }

    private static CodedException invalid(String msg) {
        return new CodedException(HttpStatus.BAD_REQUEST, "OPENING_BALANCE_INVALID", msg);
    }

    private static BigDecimal scale(BigDecimal v) {
        return v.setScale(2, RoundingMode.HALF_UP);
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s;
    }

    /** reporte-financiero[-residentes]-{condominio}-{AAAA-MM}.pdf (slug como el reporte de trabajo). */
    public static String fileName(String boardName, String period, boolean residents) {
        String slug = Normalizer.normalize(boardName == null ? "condominio" : boardName, Normalizer.Form.NFD)
                .replaceAll("\\p{M}", "").toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "-").replaceAll("(^-|-$)", "");
        if (slug.isEmpty()) slug = "condominio";
        if (slug.length() > 60) slug = slug.substring(0, 60).replaceAll("-$", "");
        return "reporte-financiero-" + (residents ? "residentes-" : "") + slug + "-" + period + ".pdf";
    }

}
