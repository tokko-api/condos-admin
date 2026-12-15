package com.condos.user.model;

public enum UserRole {
    SUPERADMIN,
    ADMINISTRADOR,
    SUPERVISOR,
    OPERATIVO,
    CONDOMINO;

    public static boolean canManage(UserRole actor, UserRole target) {
        if (actor == SUPERADMIN) return true;
        if (actor == ADMINISTRADOR) {
            return target == SUPERVISOR || target == OPERATIVO || target == CONDOMINO;
        }
        if (actor == SUPERVISOR) {
            // S1-12 (decisión de producto a): SUPERVISOR gestiona OPERATIVOS y CONDÓMINOS,
            // nunca administradores ni otros supervisores.
            return target == OPERATIVO || target == CONDOMINO;
        }
        return false;
    }
}