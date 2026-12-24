package com.condos.shared.security;

import io.jsonwebtoken.Claims;

import java.util.Collection;
import java.util.Map;

/**
 * S12-06 (S12-REV-02): versión vigente del aviso de privacidad y regla de aceptación, compartidas por todos los
 * servicios. La versión vive en el servidor (aquí); el frontend la recibe en {@code GET /auth/me}
 * ({@code privacy.currentVersion}) y la envía al aceptar.
 * <ul>
 *   <li>Al publicar un aviso nuevo se cambia {@link #CURRENT_VERSION} (y el texto del frontend) y se despliega todo:
 *       los tokens con la versión anterior reciben 403 {@value #ERROR_CODE} hasta aceptar de nuevo.</li>
 *   <li>El JWT lleva la versión aceptada en el claim {@value #CLAIM} (login la toma de la cuenta; aceptar devuelve
 *       un token renovado con el mismo vencimiento). SUPERADMIN (operador de la plataforma) queda exento.</li>
 * </ul>
 */
public final class PrivacyNotice {

    /** Debe coincidir con {@code PRIVACY_VERSION} de {@code content/avisoPrivacidad.ts} (frontend). */
    public static final String CURRENT_VERSION = "2027-01-borrador";
    /** Claim del JWT con la versión del aviso aceptada por la cuenta. */
    public static final String CLAIM = "pv";
    public static final String ERROR_CODE = "PRIVACY_NOT_ACCEPTED";

    private PrivacyNotice() {}

    /** true si alguno de los roles del claim {@code orgs} es SUPERADMIN. */
    public static boolean isExempt(Claims claims) {
        if (claims != null && claims.get("orgs") instanceof Collection<?> col) {
            for (Object o : col) {
                if (o instanceof Map<?, ?> m && "SUPERADMIN".equals(String.valueOf(m.get("role")))) return true;
            }
        }
        return false;
    }

    /** true si la cuenta del token puede usar las APIs de negocio (aceptó la versión vigente o está exenta). */
    public static boolean isSatisfied(Claims claims) {
        return isExempt(claims) || (claims != null && CURRENT_VERSION.equals(claims.get(CLAIM)));
    }

    /** ¿Debe aceptar la versión vigente la cuenta con estos roles y esta versión aceptada? */
    public static boolean isRequired(boolean exempt, String acceptedVersion) {
        return !exempt && !CURRENT_VERSION.equals(acceptedVersion);
    }
}
