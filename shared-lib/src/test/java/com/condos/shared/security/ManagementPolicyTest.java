package com.condos.shared.security;

import com.condos.shared.security.ManagementPolicy.Assignment;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** S3-12 (A6, QA-S3-12b): matriz de gestión y regla "en todas las orgs". */
class ManagementPolicyTest {

    @Test
    void matrix() {
        assertThat(ManagementPolicy.canManage("ADMINISTRADOR", "SUPERVISOR")).isTrue();
        assertThat(ManagementPolicy.canManage("ADMINISTRADOR", "OPERATIVO")).isTrue();
        assertThat(ManagementPolicy.canManage("ADMINISTRADOR", "CONDOMINO")).isTrue();
        assertThat(ManagementPolicy.canManage("ADMINISTRADOR", "ADMINISTRADOR")).isFalse(); // par
        assertThat(ManagementPolicy.canManage("ADMINISTRADOR", "SUPERADMIN")).isFalse();
        assertThat(ManagementPolicy.canManage("SUPERVISOR", "OPERATIVO")).isTrue();
        assertThat(ManagementPolicy.canManage("SUPERVISOR", "SUPERVISOR")).isFalse();
        assertThat(ManagementPolicy.canManage("SUPERVISOR", "ADMINISTRADOR")).isFalse();
        assertThat(ManagementPolicy.canManage("OPERATIVO", "CONDOMINO")).isFalse();
        assertThat(ManagementPolicy.canManage("CONDOMINO", "CONDOMINO")).isFalse();
        assertThat(ManagementPolicy.canManage("SUPERADMIN", "SUPERADMIN")).isTrue();
        assertThat(ManagementPolicy.canManage(null, "CONDOMINO")).isFalse();
        assertThat(ManagementPolicy.canManage("ADMINISTRADOR", null)).isFalse();
        assertThat(ManagementPolicy.canManage("JEFE", "CONDOMINO")).isFalse();
        assertThat(ManagementPolicy.canManage("administrador", "condomino")).isTrue();
    }

    @Test
    void adminInAAndCondominoInBCannotManageAdminOfB() {
        var actor = Map.of("A", "ADMINISTRADOR", "B", "CONDOMINO");
        assertThat(ManagementPolicy.canManageEverywhere(actor, List.of(new Assignment("B", "ADMINISTRADOR")))).isFalse();
    }

    @Test
    void adminManagesUserOnlyInHisOrgs() {
        var actor = Map.of("A", "ADMINISTRADOR");
        assertThat(ManagementPolicy.canManageEverywhere(actor, List.of(new Assignment("A", "OPERATIVO")))).isTrue();
        // también está en B, donde el actor no tiene rol → false
        assertThat(ManagementPolicy.canManageEverywhere(actor,
                List.of(new Assignment("A", "OPERATIVO"), new Assignment("B", "CONDOMINO")))).isFalse();
        assertThat(ManagementPolicy.canManageEverywhere(actor, List.of(new Assignment("A", "ADMINISTRADOR")))).isFalse();
    }

    @Test
    void superadminTargetEmptyOrNullAreDenied() {
        var actor = Map.of("A", "ADMINISTRADOR");
        assertThat(ManagementPolicy.canManageEverywhere(actor,
                List.of(new Assignment("A", "OPERATIVO"), new Assignment("R", "SUPERADMIN")))).isFalse();
        assertThat(ManagementPolicy.canManageEverywhere(actor, List.of())).isFalse();
        assertThat(ManagementPolicy.canManageEverywhere(actor, null)).isFalse();
        assertThat(ManagementPolicy.canManageEverywhere(null, List.of(new Assignment("A", "OPERATIVO")))).isFalse();
        assertThat(ManagementPolicy.canManageEverywhere(actor, List.of(new Assignment(null, "OPERATIVO")))).isFalse();
    }
}
