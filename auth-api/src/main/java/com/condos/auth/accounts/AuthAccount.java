package com.condos.auth.accounts;

import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.index.Indexed;
import org.springframework.data.mongodb.core.mapping.Document;
import java.util.Date;

@Document("auth_account")
public class AuthAccount {
    @Id public String id;
    @Indexed(unique = true) public String email;
    /** S12-03: null = cuenta invitada que aún no define su contraseña (el login responde 401 como siempre). */
    public String passwordHash;
    public Long accountVersion; // p.ej. inicia en 1L
    public Date createdAt;
    public Date updatedAt;

    // S12-03: última invitación enviada (solo mientras no tenga contraseña tiene sentido) y lo que muestra el correo.
    public Date invitedAt;
    public Date inviteExpiresAt;
    public Invite invite;

    // S12-04: aviso de privacidad aceptado (versión y fecha).
    public String privacyAcceptedVersion;
    public Date privacyAcceptedAt;

    /** S12-03: datos de presentación de la invitación (para reenviarla y para "Define tu contraseña"). */
    public static class Invite {
        public String kind;
        public String fullName;
        public String orgName;
        public String boardName;
        public String unitIdentifier;
        public String invitedBy;
        public String role;
    }
}
