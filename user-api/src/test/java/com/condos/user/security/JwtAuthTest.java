package com.condos.user.security;

import com.condos.user.domain.UserProfileRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static com.condos.user.security.TestAuth.auth;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.Mockito.mock;

/** S1-02 / SEC-13: roleInOrg y canManage. */
class JwtAuthTest {

    static final String A = "aaaaaaaaaaaaaaaaaaaaaaaa";
    static final String B = "bbbbbbbbbbbbbbbbbbbbbbbb";
    static final String ROOT = "000000000000000000000000";

    private final JwtAuth jwtAuth = new JwtAuth(mock(UserProfileRepository.class));

    @Test
    void roleInOrgOfMember() {
        assertThat(jwtAuth.roleInOrg(auth("u", A, "SUPERVISOR"), A)).isEqualTo("SUPERVISOR");
    }

    @Test
    void roleInOrgOfNonMemberIsNull() {
        // Antes devolvía "OPERATIVO" → hueco explotable al activar method security
        assertThat(jwtAuth.roleInOrg(auth("u", A, "ADMINISTRADOR"), B)).isNull();
        assertThat(jwtAuth.roleInOrg(null, A)).isNull();
        assertThat(jwtAuth.roleInOrg(auth("u", A, "ADMINISTRADOR"), null)).isNull();
    }

    @ParameterizedTest(name = "{0} en A gestiona {1} → {2}")
    @CsvSource({
            "ADMINISTRADOR, SUPERVISOR,    true",
            "ADMINISTRADOR, ADMINISTRADOR, false",
            "ADMINISTRADOR, SUPERADMIN,    false",
            "SUPERVISOR,    CONDOMINO,     true",
            "SUPERVISOR,    OPERATIVO,     true",
            "SUPERVISOR,    SUPERVISOR,    false",
            "SUPERVISOR,    ADMINISTRADOR, false",
            "OPERATIVO,     CONDOMINO,     false",
            "CONDOMINO,     CONDOMINO,     false"
    })
    void canManageTable(String myRole, String target, boolean expected) {
        assertThat(jwtAuth.canManage(auth("u", A, myRole), A, target)).isEqualTo(expected);
    }

    @Test
    void nonMemberCannotManageEvenCondomino() {
        assertThat(jwtAuth.canManage(auth("u", A, "ADMINISTRADOR"), B, "CONDOMINO")).isFalse();
    }

    @Test
    void nullRolesDoNotThrowNpe() {
        assertThatCode(() -> jwtAuth.canManage(auth("u", A, "ADMINISTRADOR"), A, null)).doesNotThrowAnyException();
        assertThat(jwtAuth.canManage(auth("u", A, "ADMINISTRADOR"), A, null)).isFalse();
        assertThat(jwtAuth.canManage(auth("u", A, "ADMINISTRADOR"), A, "INVENTADO")).isFalse();
    }

    @Test
    void superadminCanManageAnything() {
        var root = auth("root", ROOT, "SUPERADMIN");
        assertThat(jwtAuth.canManage(root, A, "ADMINISTRADOR")).isTrue();
        assertThat(jwtAuth.canManage(root, B, "CONDOMINO")).isTrue();
    }
}
