package com.condos.board.payment;

import org.bson.Document;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.Date;

/**
 * S3-04 (criterio de Seguridad 4): auditoría inmutable en {@code payment_info_audit}. <b>Solo inserción</b>:
 * este componente no tiene update ni delete. Guarda los últimos 4 dígitos, nunca la CLABE completa.
 */
@Component
public class PaymentInfoAuditStore {

    static final String COLLECTION = "payment_info_audit";

    public record Entry(String boardId, String orgId, String by, Instant at, String requestId, String ip,
                        String oldLast4, String newLast4, boolean clabeChanged, boolean bankChanged, boolean holderChanged) {}

    private final MongoTemplate mongo;

    public PaymentInfoAuditStore(MongoTemplate mongo) {
        this.mongo = mongo;
    }

    public void insert(Entry e) {
        mongo.insert(new Document("boardId", e.boardId())
                .append("orgId", e.orgId())
                .append("by", e.by())
                .append("at", Date.from(e.at()))
                .append("requestId", e.requestId())
                .append("ip", e.ip())
                .append("oldLast4", e.oldLast4())
                .append("newLast4", e.newLast4())
                .append("clabeChanged", e.clabeChanged())
                .append("bankChanged", e.bankChanged())
                .append("holderChanged", e.holderChanged()), COLLECTION);
    }

    /**
     * S3-SEC-02: último cambio de CLABE o titular por board de la org desde {@code since} (aviso en el panel del
     * administrador). Filtra por la org validada.
     */
    public java.util.List<Entry> recentSensitiveChangesByOrg(String orgId, Instant since) {
        Query q = new Query(Criteria.where("orgId").is(orgId).and("at").gte(Date.from(since))
                .orOperator(Criteria.where("clabeChanged").is(true), Criteria.where("holderChanged").is(true)))
                .with(Sort.by(Sort.Direction.DESC, "at").and(Sort.by(Sort.Direction.DESC, "_id")));
        java.util.Map<String, Entry> latest = new java.util.LinkedHashMap<>();
        for (Document d : mongo.find(q, Document.class, COLLECTION)) {
            latest.putIfAbsent(d.getString("boardId"), toEntry(d));
        }
        return new java.util.ArrayList<>(latest.values());
    }

    /** Último cambio de CLABE o titular desde {@code since} (para el aviso a la administración). */
    public Entry lastSensitiveChange(String boardId, Instant since) {
        Query q = new Query(Criteria.where("boardId").is(boardId).and("at").gte(Date.from(since))
                .orOperator(Criteria.where("clabeChanged").is(true), Criteria.where("holderChanged").is(true)))
                .with(Sort.by(Sort.Direction.DESC, "at").and(Sort.by(Sort.Direction.DESC, "_id"))).limit(1);
        Document d = mongo.findOne(q, Document.class, COLLECTION);
        return d == null ? null : toEntry(d);
    }

    private static Entry toEntry(Document d) {
        return new Entry(d.getString("boardId"), d.getString("orgId"), d.getString("by"), d.getDate("at").toInstant(),
                d.getString("requestId"), d.getString("ip"), d.getString("oldLast4"), d.getString("newLast4"),
                Boolean.TRUE.equals(d.getBoolean("clabeChanged")), Boolean.TRUE.equals(d.getBoolean("bankChanged")),
                Boolean.TRUE.equals(d.getBoolean("holderChanged")));
    }
}
