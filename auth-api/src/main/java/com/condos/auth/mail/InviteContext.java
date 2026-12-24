package com.condos.auth.mail;

/**
 * S12-03: datos para mostrar en el correo de invitación y en "Define tu contraseña". Solo texto de presentación
 * (nunca decide permisos). {@code kind}: RESIDENT (condómino) o STAFF (personal de la administradora).
 */
public record InviteContext(String kind, String fullName, String orgName, String boardName, String unitIdentifier,
                            String invitedBy, String role) {

    public boolean resident() {
        return !"STAFF".equals(kind);
    }
}
