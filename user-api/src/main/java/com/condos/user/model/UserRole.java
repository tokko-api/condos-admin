package com.condos.user.model;

public enum UserRole {
    SUPERADMIN,
    ADMINISTRADOR,
    SUPERVISOR,
    OPERATIVO,
    CONDOMINO;

    /** S3-12 (A6): delega en la regla única {@link com.condos.shared.security.ManagementPolicy}. */
    public static boolean canManage(UserRole actor, UserRole target) {
        return com.condos.shared.security.ManagementPolicy.canManage(
                actor == null ? null : actor.name(), target == null ? null : target.name());
    }
}
