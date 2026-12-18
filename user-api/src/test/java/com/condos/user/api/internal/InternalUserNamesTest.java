package com.condos.user.api.internal;

import com.condos.user.domain.UserProfile;
import com.condos.user.domain.UserProfileRepository;
import org.bson.types.ObjectId;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

import java.util.Collections;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyIterable;
import static org.mockito.Mockito.*;

/** S8 (BE-8.7): nombres para mostrar, solo de perfiles de la org pedida y sin correo. */
class InternalUserNamesTest {

    static final String ORG = "aaaaaaaaaaaaaaaaaaaaaaaa";
    static final String OTHER = "bbbbbbbbbbbbbbbbbbbbbbbb";

    UserProfileRepository repo = mock(UserProfileRepository.class);
    InternalUserController ctl = new InternalUserController(repo);

    static UserProfile profile(String id, String name, String org) {
        var p = new UserProfile();
        p.id = id;
        p.email = id + "@example.com";
        p.fullName = name;
        var a = new UserProfile.OrgAssignment();
        a.orgId = new ObjectId(org);
        p.orgAssignments = List.of(a);
        return p;
    }

    @Test
    void onlyProfilesOfTheOrgWithAName() {
        when(repo.findAllById(anyIterable())).thenReturn(List.of(
                profile("u1", " Luis Pérez ", ORG), profile("u2", "De otra org", OTHER), profile("u3", " ", ORG)));
        var out = ctl.names(ORG, List.of("u1", "u2", "u3", "u1"));
        assertThat(out).containsExactly(new InternalUserController.UserNameDto("u1", "Luis Pérez"));
    }

    @Test
    void invalidOrgOrTooManyIdsIs400() {
        assertThatThrownBy(() -> ctl.names("x", List.of("u1"))).isInstanceOf(ResponseStatusException.class);
        assertThatThrownBy(() -> ctl.names(ORG, Collections.nCopies(201, "u"))).isInstanceOf(ResponseStatusException.class);
    }
}
