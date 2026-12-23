package com.condos.user.api;

import com.condos.user.model.UserStatus;

import java.util.List;

public class Dtos {
    public record UpdateUserRequest(String fullName, String email) {}
    public record ChangeRoleRequest(String role) {}
    public record ChangeStatusRequest(UserStatus status) {}       // ACTIVE | INACTIVE
    /**
     * S12-03: {@code accessState} = ACTIVE | INVITED | INVITE_EXPIRED (null si auth-api no respondió), con las fechas de
     * la invitación; {@code invite} solo en la respuesta de invitar (¿salió el correo?).
     */
    public record UserSummary(String id, String fullName, String email, List<Org> orgs,
                              String accessState, java.util.Date invitedAt, java.util.Date inviteExpiresAt,
                              InviteOutcome invite) {
        public UserSummary(String id, String fullName, String email, List<Org> orgs) {
            this(id, fullName, email, orgs, null, null, null, null);
        }

        public UserSummary withAccess(AccessInfo a) {
            return a == null ? this : new UserSummary(id, fullName, email, orgs, a.accessState(), a.invitedAt(), a.inviteExpiresAt(), invite);
        }

        public UserSummary withInvite(InviteOutcome i) {
            return new UserSummary(id, fullName, email, orgs, accessState, invitedAt, inviteExpiresAt, i);
        }

        public record Org(String orgId, String role, String status) {}
    }

    /** S12-03: estado de acceso de una cuenta según auth-api. */
    public record AccessInfo(String id, String accessState, java.util.Date invitedAt, java.util.Date inviteExpiresAt) {}

    /** S12-03: resultado de enviar la invitación. */
    public record InviteOutcome(boolean sent, java.util.Date invitedAt, java.util.Date inviteExpiresAt) {}

    /** S12-03: datos de presentación para el correo (los escapa y filtra auth-api; nunca deciden permisos). */
    /** S12-06 (S12-REV-09): {@code orgName} se ignora (el correo usa el texto genérico). */
    public record InviteRequest(String orgName, String boardName, String unitIdentifier) {}
    public record ChangeOrgRequest(String orgId) {}
}