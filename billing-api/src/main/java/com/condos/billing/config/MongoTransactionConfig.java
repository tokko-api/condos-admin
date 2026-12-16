package com.condos.billing.config;

import org.bson.Document;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.mongodb.MongoDatabaseFactory;
import org.springframework.data.mongodb.MongoTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;

/**
 * S2-03 (A1): billing-api usa transacciones de Mongo (replica set de un nodo en todos los ambientes).
 * No hay camino "sin transacciones": si Mongo no es replica set, billing NO arranca.
 */
@Configuration
@EnableTransactionManagement
public class MongoTransactionConfig {

    private static final Logger log = LoggerFactory.getLogger(MongoTransactionConfig.class);

    @Bean
    MongoTransactionManager transactionManager(MongoDatabaseFactory factory) {
        return new MongoTransactionManager(factory);
    }

    @Bean
    SmartInitializingSingleton replicaSetGuard(MongoDatabaseFactory factory) {
        return () -> requireReplicaSet(factory.getMongoDatabase().runCommand(new Document("hello", 1)));
    }

    static void requireReplicaSet(Document hello) {
        Object setName = hello == null ? null : hello.get("setName");
        if (setName == null || String.valueOf(setName).isBlank()) {
            throw new IllegalStateException("billing-api requiere MongoDB en replica set (transacciones, S2-03/A1). "
                    + "Arranca mongod con --replSet rs0 e inicializa con rs.initiate() (ver DEPLOY.md / docker-compose.yml)");
        }
        log.info("MongoDB replica set '{}' detectado: transacciones habilitadas", setName);
    }
}
