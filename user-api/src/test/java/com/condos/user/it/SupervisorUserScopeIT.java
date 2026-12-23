package com.condos.user.it;

import com.condos.user.api.UserController;
import com.condos.user.domain.UserProfile;
import com.condos.user.model.UserRole;
import com.condos.user.model.UserStatus;
import com.condos.user.security.JwtAuth;
import com.condos.user.service.AuthApiClient;
import com.condos.user.service.BoardScopeClientImpl;
import com.condos.user.service.SupervisorUserScope;
import com.condos.user.service.UserService;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.sun.net.httpserver.HttpServer;
import org.bson.types.ObjectId;
import org.junit.jupiter.api.*;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.repository.support.MongoRepositoryFactory;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.server.ResponseStatusException;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.MongoDBContainer;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.Mockito.mock;

/**
 * S7-05 (S7-REV-03 / ARQ-39c) con Mongo real y un board-api simulado por HTTP: un SUPERVISOR asignado a 1 de 2
 * condominios de su org lista al staff de la org y solo a los condóminos con unidad en SU condominio; GET de un
 * condómino ajeno → 403; el ADMINISTRADOR ve a todos; board-api caído → 503 (fail-closed).
 */
@Tag("it")
class SupervisorUserScopeIT {

    static final String ORG = new ObjectId().toHexString();
    static final String TOKEN = "t".repeat(32);

    static MongoDBContainer mongoC;
    static MongoClient client;
    static HttpServer boardApi;
    static final AtomicBoolean boardApiUp = new AtomicBoolean(true);

    UserController controller;

    @BeforeAll
    static void start() throws Exception {
        assumeTrue(DockerClientFactory.instance().isDockerAvailable(), "Docker no disponible");
        mongoC = new MongoDBContainer("mongo:7");
        mongoC.start();
        client = MongoClients.create(mongoC.getConnectionString());
        boardApi = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        boardApi.createContext("/condos/api/board/", ex -> {
            String path = ex.getRequestURI().getPath();
            String body;
            int code = 200;
            if (!boardApiUp.get()) { code = 500; body = "{}"; }
            else if (!("Bearer " + TOKEN).equals(ex.getRequestHeaders().getFirst("Authorization"))) { code = 401; body = "{}"; }
            else if (path.endsWith("/boards")) {
                // board-api ya filtra por supervisor; el board "foreign" simula una respuesta indebida (defensa en profundidad)
                body = "{\"content\":[{\"id\":\"mine\",\"orgId\":\"" + ORG + "\",\"supervisorUserId\":\"sup\"},"
                        + "{\"id\":\"foreign\",\"orgId\":\"" + ORG + "\",\"supervisorUserId\":\"sup-2\"}],\"last\":true}";
            } else if (path.endsWith("/boards/mine/units")) {
                // S10-03: u1 con dos personas con acceso (lista nueva); u4 solo con el campo viejo (board-api previo)
                body = "{\"content\":[{\"id\":\"u1\",\"boardId\":\"mine\",\"residentUserId\":\"c-mine\",\"residentUserIds\":[\"c-mine\",\"c-second\"]},"
                        + "{\"id\":\"u4\",\"boardId\":\"mine\",\"residentUserId\":\"c-legacy\"},"
                        + "{\"id\":\"u2\",\"boardId\":\"mine\"}],\"last\":true}";
            } else if (path.endsWith("/boards/foreign/units")) {
                body = "{\"content\":[{\"id\":\"u3\",\"boardId\":\"foreign\",\"residentUserId\":\"c-other\"}],\"last\":true}";
            } else { code = 404; body = "{}"; }
            byte[] b = body.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(code, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });
        boardApi.start();
    }

    @AfterAll
    static void stop() {
        if (boardApi != null) boardApi.stop(0);
        if (client != null) client.close();
        if (mongoC != null) mongoC.stop();
    }

    static Authentication auth(String sub, String role) {
        var a = new UsernamePasswordAuthenticationToken(sub, null, List.of(new SimpleGrantedAuthority("ROLE_USER")));
        a.setDetails(Map.of("orgs", List.of(Map.of("orgId", ORG, "role", role))));
        return a;
    }

    static UserProfile profile(String id, UserRole role) {
        var a = UserProfile.OrgAssignment.builder().orgId(new ObjectId(ORG)).role(role).status(UserStatus.ACTIVE).build();
        return UserProfile.builder().id(id).email(id + "@x.mx").fullName(id).orgAssignments(new java.util.ArrayList<>(List.of(a))).build();
    }

    @BeforeEach
    void seed() {
        boardApiUp.set(true);
        var mongo = new MongoTemplate(client, "condos_user_scope_it");
        mongo.getDb().drop();
        var repo = new MongoRepositoryFactory(mongo).getRepository(com.condos.user.domain.UserProfileRepository.class);
        for (var p : List.of(profile("adm", UserRole.ADMINISTRADOR), profile("sup", UserRole.SUPERVISOR),
                profile("op", UserRole.OPERATIVO), profile("c-mine", UserRole.CONDOMINO),
                profile("c-second", UserRole.CONDOMINO), profile("c-legacy", UserRole.CONDOMINO),
                profile("c-other", UserRole.CONDOMINO), profile("c-none", UserRole.CONDOMINO))) {
            repo.save(p);
        }
        var jwt = new JwtAuth(repo);
        var service = new UserService(repo, mock(AuthApiClient.class), jwt, mongo);
        var boards = new BoardScopeClientImpl("http://127.0.0.1:" + boardApi.getAddress().getPort() + "/condos/api/board");
        controller = new UserController(service, jwt, new SupervisorUserScope(jwt, boards, repo));
        var req = new MockHttpServletRequest();
        req.addHeader("Authorization", "Bearer " + TOKEN);
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(req));
    }

    @AfterEach
    void clear() {
        RequestContextHolder.resetRequestAttributes();
    }

    List<String> ids(Authentication a, String role) {
        return controller.list(ORG, role, null, null, a).stream().map(u -> u.id()).sorted().toList();
    }

    @Test
    void supervisorSeesStaffAndOnlyResidentsOfItsBoard() {
        var sup = auth("sup", "SUPERVISOR");
        assertThat(ids(sup, null)).containsExactly("adm", "c-legacy", "c-mine", "c-second", "op", "sup");
        assertThat(ids(sup, "CONDOMINO")).containsExactly("c-legacy", "c-mine", "c-second");
        assertThat(controller.get("c-second", sup).id()).isEqualTo("c-second");
        assertThat(controller.get("c-mine", sup).id()).isEqualTo("c-mine");
        assertThat(controller.get("op", sup).id()).isEqualTo("op");
        assertThatThrownBy(() -> controller.get("c-other", sup))
                .isInstanceOf(ResponseStatusException.class)
                .satisfies(e -> assertThat(((ResponseStatusException) e).getStatusCode().value()).isEqualTo(403));
    }

    @Test
    void adminSeesEveryone() {
        assertThat(ids(auth("adm", "ADMINISTRADOR"), null)).containsExactly("adm", "c-legacy", "c-mine", "c-none", "c-other", "c-second", "op", "sup");
        assertThat(controller.get("c-other", auth("adm", "ADMINISTRADOR")).id()).isEqualTo("c-other");
    }

    @Test
    void boardApiDownIs503ForSupervisorButStaffOnlyListsStillWork() {
        boardApiUp.set(false);
        var sup = auth("sup", "SUPERVISOR");
        assertThatThrownBy(() -> ids(sup, null))
                .isInstanceOf(ResponseStatusException.class)
                .satisfies(e -> assertThat(((ResponseStatusException) e).getStatusCode().value()).isEqualTo(503));
        assertThat(ids(sup, "ADMINISTRADOR,SUPERVISOR,OPERATIVO")).containsExactly("adm", "op", "sup");
    }
}
