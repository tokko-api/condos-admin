package com.condos.user.dto;

import com.condos.user.model.UserRole;

public record CreateUserRequest(
        String email,
        String fullName,
        String orgId,
        UserRole role,              // ADMINISTRADOR | SUPERVISOR | OPERATIVO | SUPERADMIN
        boolean provisionAccount, // true => crear en auth_account
        String tempPassword,      // S12-03: opcional y solo por compatibilidad (la UI ya no lo manda); null = invitación
        Boolean sendInvite,       // S12-03: true => envía el correo de invitación al crear (sin contraseña)
        String orgName            // S12-03; S12-06 (S12-REV-09): IGNORADO, el servidor no confía en el nombre que manda el cliente
) {
    public CreateUserRequest(String email, String fullName, String orgId, UserRole role, boolean provisionAccount, String tempPassword) {
        this(email, fullName, orgId, role, provisionAccount, tempPassword, null, null);
    }
}