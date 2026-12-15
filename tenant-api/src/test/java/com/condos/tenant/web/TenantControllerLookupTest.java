package com.condos.tenant.web;

import com.condos.tenant.model.Tenant;
import com.condos.tenant.security.JwtAuth;
import com.condos.tenant.service.TenantService;
import org.bson.types.ObjectId;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.*;

/** QA-S1-01b: GET /tenant/lookup?ids=A,B con ADMIN de A → solo regresa A. */
class TenantControllerLookupTest {

    private static final String A = "aaaaaaaaaaaaaaaaaaaaaaaa";
    private static final String B = "bbbbbbbbbbbbbbbbbbbbbbbb";

    private final TenantService service = mock(TenantService.class);
    private final TenantController controller = new TenantController(service, new JwtAuth());

    private static Authentication adminOf(String orgId) {
        var a = new UsernamePasswordAuthenticationToken("u1", null, List.of());
        a.setDetails(Map.of("orgs", List.of(Map.of("orgId", orgId, "role", "ADMINISTRADOR"))));
        return a;
    }

    private static Tenant tenant(String id) {
        var t = new Tenant();
        t.id = new ObjectId(id);
        t.name = "T-" + id;
        return t;
    }

    @Test
    void lookupFiltersIdsToTokenOrgs() {
        when(service.getByIds(List.of(A))).thenReturn(List.of(tenant(A)));

        var res = controller.getByIds(List.of(A + "," + B), adminOf(A));

        assertThat(res).extracting(r -> r.id()).containsExactly(A);
        verify(service).getByIds(List.of(A));
    }

    @Test
    void lookupOfForeignOrgsOnlyReturnsEmptyWithoutQuerying() {
        var res = controller.getByIds(List.of(B), adminOf(A));

        assertThat(res).isEmpty();
        verify(service, never()).getByIds(anyList());
    }
}
