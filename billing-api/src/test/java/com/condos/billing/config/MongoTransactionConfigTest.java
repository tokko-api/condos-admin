package com.condos.billing.config;

import org.bson.Document;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** S2-03 (A1): billing no arranca sin replica set. */
class MongoTransactionConfigTest {

    @Test
    void standaloneFailsFast() {
        assertThatThrownBy(() -> MongoTransactionConfig.requireReplicaSet(new Document("isWritablePrimary", true)))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("replica set");
    }

    @Test
    void replicaSetPasses() {
        assertThatCode(() -> MongoTransactionConfig.requireReplicaSet(new Document("setName", "rs0"))).doesNotThrowAnyException();
    }
}
