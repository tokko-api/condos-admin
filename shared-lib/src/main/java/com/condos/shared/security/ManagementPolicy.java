package com.condos.shared.security;

import java.util.Collection;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * S3-12 (A6): única regla de "quién gestiona a quién", pura y null-safe, compartida por user-api y auth-api.
 * <ul>
 *   <li>{@link #canManage}: matriz de roles. SUPERADMIN → todos; ADMINISTRADOR → SUPERVISOR/OPERATIVO/CONDOMINO;
 *       SUPERVISOR → OPERATIVO/CONDOMINO; el resto → nadie. Un SUPERADMIN solo lo gestiona un SUPERADMIN.</li>
 *   <li>{@link #canManageEverywhere}: rango estrictamente mayor en <b>todas</b> las orgs del objetivo (se exige
 *       para datos globales: contraseña y email). Falso si el objetivo no tiene asignaciones o es SUPERADMIN en
 *       alguna.</li>
 * </ul>
 * Roles desconocidos, nulos o membresías sin org → false.
 */
public final class ManagementPolicy {

    public static final String SUPERADMIN = "SUPERADMIN";
    public static final String ADMINISTRADOR = "ADMINISTRADOR";
    public static final String SUPERVISOR = "SUPERVISOR";
    public static final String OPERATIVO = "OPERATIVO";
    public static final String CONDOMINO = "CONDOMINO";

    /** Una membresía (orgId, rol). */
    public record Assignment(String orgId, String role) {}

    private ManagementPolicy() {}

    public static boolean canManage(String actorRole, String targetRole) {
        String actor = normalize(actorRole);
        String target = normalize(targetRole);
        if (actor == null || target == null) return false;
        if (SUPERADMIN.equals(actor)) return true;
        if (SUPERADMIN.equals(target)) return false;
        return switch (actor) {
            case ADMINISTRADOR -> Set.of(SUPERVISOR, OPERATIVO, CONDOMINO).contains(target);
            case SUPERVISOR -> Set.of(OPERATIVO, CONDOMINO).contains(target);
            default -> false;
        };
    }

    /**
     * @param actorRoleByOrg orgId → rol del actor en esa org (del JWT validado)
     * @param target         asignaciones del objetivo (todas, sin importar el estado)
     */
    public static boolean canManageEverywhere(Map<String, String> actorRoleByOrg, Collection<Assignment> target) {
        if (actorRoleByOrg == null || target == null || target.isEmpty()) return false;
        for (Assignment a : target) {
            if (a == null || a.orgId() == null || a.role() == null) return false;
            if (SUPERADMIN.equals(normalize(a.role()))) return false;
        }
        for (Assignment a : target) {
            String actorRole = roleIn(actorRoleByOrg, a.orgId());
            if (!canManage(actorRole, a.role())) return false;
        }
        return true;
    }

    private static String roleIn(Map<String, String> actorRoleByOrg, String orgId) {
        for (var e : actorRoleByOrg.entrySet()) {
            if (e.getKey() != null && e.getKey().equalsIgnoreCase(orgId)) return e.getValue();
        }
        return null;
    }

    private static String normalize(String role) {
        if (role == null) return null;
        String r = role.trim().toUpperCase(Locale.ROOT);
        return Set.of(SUPERADMIN, ADMINISTRADOR, SUPERVISOR, OPERATIVO, CONDOMINO).contains(r) ? r : null;
    }

    /** Utilidad para tests y callers: ¿el rol es SUPERADMIN? */
    public static boolean isSuperadmin(String role) {
        return Objects.equals(SUPERADMIN, normalize(role));
    }
}
