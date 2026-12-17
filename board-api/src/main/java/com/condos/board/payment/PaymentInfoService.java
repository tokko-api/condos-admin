package com.condos.board.payment;

import com.condos.board.model.Board;
import com.condos.board.model.PaymentInfo;
import com.condos.board.model.UnitStatus;
import com.condos.board.repository.BoardRepository;
import com.condos.board.repository.UnitRepository;
import com.condos.board.security.JwtAuth;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;

/**
 * S3-04 (D8): datos de pago por condominio. La autorización de la ruta la hace @PreAuthorize; aquí se decide
 * la vista (staff o residente) y se audita cada cambio sin guardar ni loguear la CLABE completa.
 */
@Service
public class PaymentInfoService {

    private static final Logger log = LoggerFactory.getLogger(PaymentInfoService.class);
    static final List<String> STAFF = List.of("ADMINISTRADOR", "SUPERVISOR", "OPERATIVO");
    static final Duration ADMIN_NOTICE = Duration.ofDays(7);

    private final BoardRepository boards;
    private final UnitRepository units;
    private final JwtAuth jwtAuth;
    private final PaymentInfoAuditStore audit;
    private final MongoTemplate mongo;
    private final Clock clock;

    @Autowired
    public PaymentInfoService(BoardRepository boards, UnitRepository units, JwtAuth jwtAuth, PaymentInfoAuditStore audit,
                              MongoTemplate mongo) {
        this(boards, units, jwtAuth, audit, mongo, Clock.systemUTC());
    }

    PaymentInfoService(BoardRepository boards, UnitRepository units, JwtAuth jwtAuth, PaymentInfoAuditStore audit,
                       MongoTemplate mongo, Clock clock) {
        this.boards = boards;
        this.units = units;
        this.jwtAuth = jwtAuth;
        this.audit = audit;
        this.mongo = mongo;
        this.clock = clock;
    }

    private Board board(String boardId) {
        // Board inexistente → el mismo 403 que uno ajeno (no revela existencia).
        return boards.findById(boardId).orElseThrow(() -> new ResponseStatusException(HttpStatus.FORBIDDEN));
    }

    public PaymentInfoResponse get(Authentication auth, String boardId) {
        Board b = board(boardId);
        boolean staff = jwtAuth.isSuperadmin(auth) || jwtAuth.hasRoleInOrg(auth, b.orgId, STAFF);
        PaymentInfo p = b.paymentInfo;
        if (staff) {
            if (p == null || p.clabe == null) return PaymentInfoResponse.notConfigured();
            var last = audit.lastSensitiveChange(boardId, clock.instant().minus(ADMIN_NOTICE));
            var lastChange = last == null ? null : new PaymentInfoResponse.LastChange(last.at(), null, last.newLast4());
            return new PaymentInfoResponse(true, p.bankName, p.accountHolder, p.clabe, p.instructions, p.updatedAt, lastChange, null);
        }
        // Residente: referencia SOLO de sus unidades activas en este board (nunca de un parámetro). Defensa en
        // profundidad: sin unidad activa aquí → 403 aunque el board no tenga datos.
        var refs = units.findByBoardIdAndResidentUserIdAndStatus(boardId, auth.getName(), UnitStatus.ACTIVE).stream()
                .filter(u -> Objects.equals(u.getOrgId(), b.orgId))
                .sorted(Comparator.comparing(u -> u.getIdentifier() == null ? "" : u.getIdentifier()))
                .map(u -> new PaymentInfoResponse.UnitReference(u.getId(), u.getIdentifier(), PaymentReference.of(u.getIdentifier(), u.getId())))
                .toList();
        if (refs.isEmpty()) throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        if (p == null || p.clabe == null) return PaymentInfoResponse.notConfigured();
        return new PaymentInfoResponse(true, p.bankName, p.accountHolder, p.clabe, p.instructions, p.updatedAt, null, refs);
    }

    /** S3-SEC-02: cambios recientes (7 días) de CLABE o titular en los boards de la org, para el panel. */
    public java.util.List<RecentChange> recentChanges(String orgId) {
        var out = new java.util.ArrayList<RecentChange>();
        for (var e : audit.recentSensitiveChangesByOrg(orgId, clock.instant().minus(ADMIN_NOTICE))) {
            var b = boards.findById(e.boardId()).orElse(null);
            if (b == null || !Objects.equals(b.orgId, orgId)) continue; // solo boards de la org validada
            out.add(new RecentChange(e.boardId(), b.name, e.at(), e.newLast4()));
        }
        return out;
    }

    public record RecentChange(String boardId, String boardName, java.time.Instant at, String last4) {}

    public PaymentInfoResponse put(Authentication auth, String boardId, PaymentInfoRequest req, String requestId, String ip) {
        Board b = board(boardId);
        PaymentInfoValidator.validate(req);
        PaymentInfo old = b.paymentInfo;
        PaymentInfo p = new PaymentInfo();
        p.clabe = req.clabe;
        p.bankName = req.bankName.trim();
        p.accountHolder = req.accountHolder.trim();
        p.instructions = req.instructions == null || req.instructions.isBlank() ? null : req.instructions.trim();
        p.updatedAt = clock.instant();
        p.updatedBy = auth.getName(); // del JWT; nunca del body
        // $set atómico solo de paymentInfo: no pisa otros campos del board escritos en paralelo.
        mongo.updateFirst(new Query(Criteria.where("_id").is(b.id)),
                new Update().set("paymentInfo", p).set("updatedAt", p.updatedAt), Board.class);

        boolean clabeChanged = old == null || !Objects.equals(old.clabe, p.clabe);
        boolean bankChanged = old == null || !Objects.equals(old.bankName, p.bankName);
        boolean holderChanged = old == null || !Objects.equals(old.accountHolder, p.accountHolder);
        var entry = new PaymentInfoAuditStore.Entry(boardId, b.orgId, p.updatedBy, p.updatedAt, requestId, ip,
                old == null ? null : Clabe.last4(old.clabe), Clabe.last4(p.clabe), clabeChanged, bankChanged, holderChanged);
        audit.insert(entry);
        log.info("Datos de pago actualizados: boardId={} orgId={} by={} requestId={} clabe ****{} -> ****{} bancoCambió={} titularCambió={}",
                boardId, b.orgId, p.updatedBy, requestId, entry.oldLast4(), entry.newLast4(), bankChanged, holderChanged);
        return get(auth, boardId);
    }
}
