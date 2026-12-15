package com.condos.user.service;

import com.condos.user.domain.UserProfile;
import com.condos.user.domain.UserProfileRepository;
import com.condos.user.model.UserRole;
import com.condos.user.model.UserStatus;
import com.condos.user.security.JwtAuth;
import org.bson.Document;
import org.bson.types.ObjectId;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.web.server.ResponseStatusException;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/** S1-03 / SEC-03: el filtro por org va en la consulta de Mongo y la respuesta no filtra otras orgs. */
class UserServiceListTest {

    static final String A = "aaaaaaaaaaaaaaaaaaaaaaaa";
    static final String B = "bbbbbbbbbbbbbbbbbbbbbbbb";

    private UserProfileRepository repo;
    private MongoTemplate mongo;
    private UserService service;

    @BeforeEach
    void setUp() {
        repo = mock(UserProfileRepository.class);
        mongo = mock(MongoTemplate.class);
        service = new UserService(repo, mock(AuthApiClient.class), new JwtAuth(repo), mongo);
    }

    private static UserProfile.OrgAssignment as(String org, UserRole r) {
        return UserProfile.OrgAssignment.builder().orgId(new ObjectId(org)).role(r).status(UserStatus.ACTIVE).build();
    }

    @Test
    void listByOrgQueriesMongoWithElemMatchOnOrgId() {
        when(mongo.find(any(Query.class), eq(UserProfile.class))).thenReturn(List.of());

        service.list(A, "SUPERVISOR,OPERATIVO", "ACTIVE", null, true);

        ArgumentCaptor<Query> captor = ArgumentCaptor.forClass(Query.class);
        verify(mongo).find(captor.capture(), eq(UserProfile.class));
        Document q = captor.getValue().getQueryObject();
        Document elem = (Document) ((Document) q.get("orgAssignments")).get("$elemMatch");
        assertThat(elem.get("orgId")).isEqualTo(new ObjectId(A));
        assertThat(elem.containsKey("role")).isTrue();
        assertThat(elem.get("status")).isEqualTo("ACTIVE");
        // nunca se trae toda la colección para filtrar en memoria
        verify(repo, never()).findAll();
        verify(repo, never()).findByEmailContainingIgnoreCase(any());
    }

    @Test
    void responseOnlyContainsTheQueriedOrgAssignment() {
        List<UserProfile.OrgAssignment> assigns = new ArrayList<>(List.of(as(A, UserRole.OPERATIVO), as(B, UserRole.ADMINISTRADOR)));
        var u = UserProfile.builder().id("u").email("u@x.mx").orgAssignments(assigns).build();
        when(mongo.find(any(Query.class), eq(UserProfile.class))).thenReturn(List.of(u));

        var res = service.list(A, null, null, null, true);

        assertThat(res).singleElement().satisfies(s ->
                assertThat(s.orgs()).extracting(o -> o.orgId()).containsExactly(A));
    }

    @Test
    void invalidOrgIdOrRoleIs400() {
        assertThatThrownBy(() -> service.list("nope", null, null, null, true))
                .isInstanceOf(ResponseStatusException.class);
        assertThatThrownBy(() -> service.list(A, "JEFE", null, null, true))
                .isInstanceOf(ResponseStatusException.class);
    }
}
