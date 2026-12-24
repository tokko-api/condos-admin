package com.condos.auth.service;

import com.condos.auth.accounts.AuthAccount;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.util.Date;

/** S12-04: guarda la versión del aviso de privacidad aceptada por la cuenta y la fecha (update dirigido). */
@Service
public class PrivacyAcceptanceService {

    private final MongoTemplate mongo;

    public PrivacyAcceptanceService(MongoTemplate mongo) {
        this.mongo = mongo;
    }

    public void accept(String accountId, String version) {
        var r = mongo.updateFirst(Query.query(Criteria.where("_id").is(accountId)),
                new Update().set("privacyAcceptedVersion", version).set("privacyAcceptedAt", new Date()),
                AuthAccount.class);
        if (r.getMatchedCount() == 0) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
    }
}
