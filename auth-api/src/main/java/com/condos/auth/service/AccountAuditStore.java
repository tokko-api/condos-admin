package com.condos.auth.service;

import org.bson.Document;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.Date;

/**
 * S3-12 (SEC-06): auditoría de cambios de contraseña y email en {@code account_audit}. <b>Solo inserción</b>:
 * no hay update ni delete. Nunca guarda la contraseña ni el email completo.
 */
@Component
public class AccountAuditStore {

    /** S12-02/03: PASSWORD_RESET (con enlace del correo) e INVITE_ACCEPTED (definió su contraseña). */
    public enum Action { PASSWORD, EMAIL, PASSWORD_RESET, INVITE_ACCEPTED }

    static final String COLLECTION = "account_audit";

    private final MongoTemplate mongo;

    public AccountAuditStore(MongoTemplate mongo) {
        this.mongo = mongo;
    }

    public void record(String actor, String target, Action action, String requestId) {
        mongo.insert(new Document("actor", actor)
                .append("target", target)
                .append("action", action.name())
                .append("at", Date.from(Instant.now()))
                .append("requestId", requestId), COLLECTION);
    }
}
