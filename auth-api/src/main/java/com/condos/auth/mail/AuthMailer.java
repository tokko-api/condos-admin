package com.condos.auth.mail;

import com.condos.shared.mail.MailClient;
import com.condos.shared.mail.MailMessage;
import com.condos.shared.mail.MailTemplates;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.Map;

/**
 * S12-01/02/03: arma y envía los correos de auth-api (recuperar contraseña e invitaciones) con las plantillas de
 * {@code resources/mail}. El enlace lleva el token en el FRAGMENTO ({@code #t=}), que el navegador no manda al
 * servidor ni en el {@code Referer}. Nunca se registra el enlace: el {@link MailClient} solo loguea destinatario,
 * plantilla y asunto.
 */
@Component
public class AuthMailer {

    private final MailClient client;
    private final MailTemplates templates = new MailTemplates();
    private final String appUrl;

    public AuthMailer(MailClient client, @Value("${app.mail.app-url:}") String appUrl, Environment env) {
        this.client = client;
        String u = appUrl == null ? "" : appUrl.trim().replaceAll("/+$", "");
        boolean prod = env.acceptsProfiles(Profiles.of("prod"));
        if (prod && !u.matches("https://[A-Za-z0-9.-]+")) {
            // Fail-closed: en prod un enlace mal formado mandaría a los usuarios a otro sitio.
            throw new IllegalStateException("APP_URL debe ser https://host en el perfil prod");
        }
        this.appUrl = u.isEmpty() ? "http://localhost:8081" : u;
    }

    public void sendPasswordReset(String to, String fullName, String token) {
        Map<String, String> v = base("Restablece tu contraseña de condomina", "El enlace vence en 60 minutos.",
                "Restablece tu contraseña", "Crear contraseña nueva", appUrl + "/restablecer#t=" + token,
                "¿No fuiste tú? Ignora este correo: tu contraseña no cambiará. Nunca te pediremos tu contraseña por correo, teléfono ni WhatsApp.");
        put(v, "nombre", fullName);
        put(v, "correo", to);
        send(to, "password-reset", v);
    }

    public void sendInvite(String to, InviteContext ctx, String token) {
        String link = appUrl + "/definir-contrasena#t=" + token;
        String admin = orDefault(ctx.orgName(), "Tu administración");
        Map<String, String> v;
        String template;
        if (ctx.resident()) {
            template = "invite-resident";
            v = base(admin + " te dio acceso a condomina",
                    "Define tu contraseña para ver tu estado de cuenta y reservar áreas comunes.",
                    "Ya tienes acceso al portal de tu condominio", "Definir mi contraseña", link,
                    "¿No esperabas este correo? Si no vives en ese condominio o no conoces a " + admin
                            + ", ignóralo: sin definir una contraseña nadie puede entrar con tu correo. Si el enlace venció, pide a tu administración que te reenvíe la invitación.");
            put(v, "unidad", ctx.unitIdentifier());
            put(v, "condominio", ctx.boardName());
        } else {
            template = "invite-staff";
            String by = orDefault(ctx.invitedBy(), "Tu administración");
            boolean hasOrg = ctx.orgName() != null && !ctx.orgName().isBlank();
            v = base(hasOrg ? by + " te invitó a " + admin + " en condomina" : by + " te invitó a condomina",
                    "Define tu contraseña para empezar a trabajar en condomina.",
                    "Te invitaron a condomina", "Definir mi contraseña", link,
                    "¿No esperabas esta invitación? Ignora este correo; sin definir una contraseña nadie puede entrar con tu correo. Si el enlace venció, pide a "
                            + by + " que te reenvíe la invitación.");
            put(v, "invitadoPor", by);
            put(v, "rol", roleLabel(ctx.role()));
            put(v, "rolAyuda", roleHelp(ctx.role()));
        }
        // Personal sin nombre de la administradora: el correo dice "te invitó a unirte a su equipo" (sin inventarlo).
        if (ctx.resident() || (ctx.orgName() != null && !ctx.orgName().isBlank())) put(v, "administradora", admin);
        else put(v, "sinAdministradora", "1");
        put(v, "nombre", ctx.fullName());
        send(to, template, v);
    }

    /** Nombre del rol en español; nunca el enum. */
    static String roleLabel(String role) {
        if (role == null) return "parte del equipo";
        return switch (role) {
            case "ADMINISTRADOR" -> "Administrador";
            case "SUPERVISOR" -> "Supervisor";
            case "OPERATIVO" -> "Operativo";
            default -> "parte del equipo";
        };
    }

    static String roleHelp(String role) {
        if (role == null) return "";
        return switch (role) {
            case "SUPERVISOR" -> "Verás los condominios que te asignen y darás seguimiento a tareas y cobranza.";
            case "OPERATIVO" -> "Verás y atenderás las tareas que te asignen.";
            default -> "";
        };
    }

    private Map<String, String> base(String subject, String preheader, String title, String button, String link, String security) {
        Map<String, String> v = new HashMap<>();
        v.put("asunto", subject);
        v.put("preheader", preheader);
        v.put("titulo", title);
        v.put("boton", button);
        v.put("enlace", link);
        v.put("avisoSeguridad", security);
        v.put("appUrl", appUrl);
        return v;
    }

    private void send(String to, String template, Map<String, String> v) {
        var r = templates.render(template, v);
        client.send(new MailMessage(to, v.get("asunto"), r.text(), r.html(), template));
    }

    private static void put(Map<String, String> v, String k, String val) {
        if (val != null && !val.isBlank()) v.put(k, val.trim());
    }

    private static String orDefault(String s, String d) {
        return s == null || s.isBlank() ? d : s.trim();
    }
}
