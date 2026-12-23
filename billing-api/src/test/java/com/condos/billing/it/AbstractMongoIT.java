package com.condos.billing.it;

import com.condos.billing.BillingApiApplication;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.MongoDBContainer;
import org.testcontainers.junit.jupiter.Testcontainers;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * S2-03 (A2): base de los IT de billing con Mongo REAL en replica set ({@code mongo:7} de Testcontainers
 * ya es replica set de un nodo, igual que A1) y el contexto completo de Spring Boot.
 * <p>
 * WebEnvironment.MOCK (S2-09 / QA-S2-B1): SecurityConfig necesita HttpSecurity, que solo existe en un
 * contexto web; con NONE el contexto no levantaba y los 14 IT quedaban en ERROR.
 * <p>
 * Sin Docker, o sin poder obtener la imagen (p. ej. sin acceso al registro), la clase queda SKIPPED.
 * En CI eso NO da verde: el paso "IT omitidos" de backend-ci falla si {@code skipped > 0} o si hay 0 IT.
 */
@Tag("it")
@Testcontainers(disabledWithoutDocker = true)
@SpringBootTest(classes = BillingApiApplication.class, webEnvironment = SpringBootTest.WebEnvironment.MOCK,
        properties = {
                "app.security.jwt.secret=it-secret-it-secret-it-secret-it-secret-1234",
                "spring.profiles.active=it",
                "internal.board.secret=it-board-internal-secret-0123456789",
                // S11-06: par board-api -> billing-api (reporte financiero)
                "internal.billing-board.secret=bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb",
                "board.api.internal-url=http://127.0.0.1:9",
                // S4-02: el verificador de ver necesita URL y secreto del par para arrancar (no se llama en estos IT)
                "auth.api.internal-url=http://127.0.0.1:9",
                "app.security.account-version.secret=it-auth-billing-secret-0123456789"
        })
public abstract class AbstractMongoIT {

    static final MongoDBContainer MONGO = new MongoDBContainer("mongo:7");

    @BeforeAll
    static void startMongoOrSkip() {
        assumeTrue(DockerClientFactory.instance().isDockerAvailable(), "Docker no disponible");
        if (!MONGO.isRunning()) {
            try {
                MONGO.start();
            } catch (RuntimeException ex) {
                assumeTrue(false, "No se pudo iniciar mongo:7 (¿sin acceso al registro?): " + ex.getMessage());
            }
        }
    }

    @DynamicPropertySource
    static void mongoProps(DynamicPropertyRegistry r) {
        r.add("spring.data.mongodb.uri", () -> MONGO.getReplicaSetUrl("condos"));
    }
}
