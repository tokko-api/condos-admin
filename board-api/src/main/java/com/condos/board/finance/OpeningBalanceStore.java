package com.condos.board.finance;

import com.condos.board.evidence.CodedException;
import lombok.extern.slf4j.Slf4j;
import org.bson.Document;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * S11-06 (BE-11.6-5, decisión de Jorge 2026-12-23): saldo inicial por condominio.
 * <ul>
 *   <li>{@value #COLLECTION}: un documento por board ({@code _id = boardId}); el rol de Mongo de board-api tiene find,
 *       insert y update, SIN remove (03-service-users.js).</li>
 *   <li>{@value #AUDIT}: bitácora de SOLO inserción (quién, cuándo, valor anterior y nuevo); sin update ni remove.</li>
 *   <li>Escritura con compare-and-set sobre {@code version}: dos correcciones simultáneas → la segunda recibe 409.</li>
 * </ul>
 * El monto se guarda como texto decimal (como los montos de billing) y la fecha como "AAAA-MM-DD" (día 1, CDMX).
 */
@Slf4j
@Component
public class OpeningBalanceStore {

    static final String COLLECTION = "board_opening_balances";
    static final String AUDIT = "board_opening_balance_audit";

    public record OpeningBalance(String boardId, String orgId, BigDecimal amount, LocalDate asOf, String setBy, Instant setAt,
                                 long version) {}

    public record AuditEntry(String boardId, String orgId, String by, Instant at, BigDecimal oldAmount, LocalDate oldAsOf,
                             BigDecimal newAmount, LocalDate newAsOf) {}

    private final MongoTemplate mongo;

    public OpeningBalanceStore(MongoTemplate mongo) {
        this.mongo = mongo;
    }

    /** Saldo inicial del board, solo si es de {@code orgId} (defensa en profundidad). */
    public Optional<OpeningBalance> find(String boardId, String orgId) {
        Document d = coll().find(new Document("_id", boardId).append("orgId", orgId)).first();
        return d == null ? Optional.empty() : Optional.ofNullable(toBalance(d));
    }

    /**
     * Registra o corrige el saldo inicial y deja la entrada de auditoría. Mismo monto y fecha → sin cambios ni auditoría.
     * @return el saldo vigente
     */
    public OpeningBalance save(String boardId, String orgId, BigDecimal amount, LocalDate asOf, String by, Instant now) {
        Document stored = raw(boardId, orgId);
        OpeningBalance current = stored == null ? null : toBalance(stored);
        if (current != null && current.amount().compareTo(amount) == 0 && current.asOf().equals(asOf)) return current;
        long storedVersion = stored == null ? 0 : ((Number) stored.getOrDefault("version", 0L)).longValue();
        long version = storedVersion + 1;
        Document doc = new Document("_id", boardId).append("orgId", orgId).append("amount", amount.toPlainString())
                .append("asOf", asOf.toString()).append("setBy", by).append("setAt", Date.from(now)).append("version", version);
        if (stored == null) {
            try {
                coll().insertOne(doc);
            } catch (com.mongodb.MongoWriteException ex) {
                if (ex.getError().getCategory() == com.mongodb.ErrorCategory.DUPLICATE_KEY) throw conflict();
                throw ex;
            }
        } else {
            var res = coll().updateOne(new Document("_id", boardId).append("orgId", orgId).append("version", storedVersion),
                    new Document("$set", new Document("amount", doc.get("amount")).append("asOf", doc.get("asOf")).append("setBy", by)
                            .append("setAt", doc.get("setAt")).append("version", version)));
            if (res.getModifiedCount() == 0) throw conflict();
        }
        try {
            mongo.insert(new Document("boardId", boardId).append("orgId", orgId).append("by", by).append("at", Date.from(now))
                    .append("oldAmount", current == null ? null : current.amount().toPlainString())
                    .append("oldAsOf", current == null ? null : current.asOf().toString())
                    .append("newAmount", amount.toPlainString()).append("newAsOf", asOf.toString())
                    // S12-06 (S12-REV-03): la versión escrita ordena el historial; `at` (ms) y el ObjectId no siguen el
                    // orden en que el compare-and-set aplicó dos correcciones simultáneas.
                    .append("version", version), AUDIT);
        } catch (RuntimeException ex) {
            // Sin auditoría no hay cambio: se regresa al valor anterior (CAS sobre la versión recién escrita).
            log.error("Unhandled exception", ex);
            revert(boardId, orgId, current, version);
            throw new CodedException(HttpStatus.SERVICE_UNAVAILABLE, "AUDIT_UNAVAILABLE",
                    "No pudimos guardar el saldo inicial. Inténtalo de nuevo.");
        }
        return toBalance(doc);
    }

    private void revert(String boardId, String orgId, OpeningBalance previous, long writtenVersion) {
        try {
            var q = new Document("_id", boardId).append("orgId", orgId).append("version", writtenVersion);
            if (previous == null) {
                // El rol no tiene remove: se marca como versión anulada sin datos (find la ignora).
                coll().updateOne(q, new Document("$unset", new Document("amount", "").append("asOf", ""))
                        .append("$set", new Document("version", writtenVersion + 1)));
            } else {
                coll().updateOne(q, new Document("$set", new Document("amount", previous.amount().toPlainString())
                        .append("asOf", previous.asOf().toString()).append("setBy", previous.setBy())
                        .append("setAt", previous.setAt() == null ? null : Date.from(previous.setAt())).append("version", writtenVersion + 1)));
            }
        } catch (RuntimeException ex) {
            log.error("Unhandled exception", ex);
        }
    }

    /**
     * Últimos cambios del board (más reciente primero). S12-06 (S12-REV-03): primero por la versión aplicada (la del
     * compare-and-set, única por board); `at` y `_id` solo desempatan entradas anteriores a este campo.
     */
    public List<AuditEntry> history(String boardId, String orgId, int limit) {
        var q = Query.query(Criteria.where("boardId").is(boardId).and("orgId").is(orgId))
                .with(Sort.by(Sort.Direction.DESC, "version").and(Sort.by(Sort.Direction.DESC, "at"))
                        .and(Sort.by(Sort.Direction.DESC, "_id"))).limit(limit);
        List<AuditEntry> out = new ArrayList<>();
        for (Document d : mongo.find(q, Document.class, AUDIT)) {
            out.add(new AuditEntry(d.getString("boardId"), d.getString("orgId"), d.getString("by"), d.getDate("at").toInstant(),
                    dec(d.getString("oldAmount")), date(d.getString("oldAsOf")), dec(d.getString("newAmount")), date(d.getString("newAsOf"))));
        }
        return out;
    }

    /** Documento guardado del board si es de {@code orgId}; un board de otra org con el mismo id → 409 al escribir. */
    private Document raw(String boardId, String orgId) {
        Document d = coll().find(new Document("_id", boardId)).first();
        if (d != null && !Objects.equals(d.getString("orgId"), orgId)) {
            log.error("Unhandled exception", new IllegalStateException("saldo inicial de " + boardId + " con otra org"));
            throw conflict();
        }
        return d;
    }

    /** Driver directo: el {@code _id} es el boardId tal cual (sin la conversión a ObjectId del QueryMapper). */
    private com.mongodb.client.MongoCollection<Document> coll() {
        return mongo.getCollection(COLLECTION);
    }

    private static CodedException conflict() {
        return new CodedException(HttpStatus.CONFLICT, "OPENING_BALANCE_CHANGED",
                "Alguien más cambió el saldo inicial al mismo tiempo. Recarga y vuelve a intentarlo.");
    }

    private static OpeningBalance toBalance(Document d) {
        Date at = d.getDate("setAt");
        Number v = (Number) d.get("version");
        BigDecimal amount = dec(d.getString("amount"));
        LocalDate asOf = date(d.getString("asOf"));
        if (amount == null || asOf == null) return null;
        return new OpeningBalance(d.getString("_id"), d.getString("orgId"), amount, asOf, d.getString("setBy"),
                at == null ? null : at.toInstant(), v == null ? 0 : v.longValue());
    }

    private static BigDecimal dec(String s) {
        return s == null ? null : new BigDecimal(s);
    }

    private static LocalDate date(String s) {
        return s == null ? null : LocalDate.parse(s);
    }
}
