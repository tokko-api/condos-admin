package com.condos.shared.mail;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * S12-01: plantillas de correo en el classpath ({@code mail/<nombre>.html} y {@code mail/<nombre>.txt}).
 * <ul>
 *   <li>{@code {{var}}}: valor de la variable; en HTML <b>siempre escapado</b> (nombres que escribe un administrador).</li>
 *   <li>{@code {{#var}}...{{/var}}}: el bloque solo aparece si la variable tiene valor (p. ej. el saludo con nombre).</li>
 *   <li>El HTML se envuelve en {@code mail/layout.html}, que inserta el cuerpo en {@code <!--BODY-->} (sin escapar,
 *       porque ya se renderizó escapado).</li>
 * </ul>
 * Mínimo a propósito: sin lógica, sin includes, sin expresiones.
 */
public final class MailTemplates {

    private static final Pattern SECTION = Pattern.compile("\\{\\{#(\\w+)}}(.*?)\\{\\{/\\1}}", Pattern.DOTALL);
    static final String BODY = "<!--BODY-->";
    private static final Pattern VAR = Pattern.compile("\\{\\{(\\w+)}}");

    public record Rendered(String text, String html) {}

    private final String basePath;

    public MailTemplates() {
        this("mail/");
    }

    MailTemplates(String basePath) {
        this.basePath = basePath;
    }

    public Rendered render(String name, Map<String, String> vars) {
        Map<String, String> v = new HashMap<>(vars);
        String text = apply(load(name + ".txt"), v, false);
        String body = apply(load(name + ".html"), v, true);
        // El layout se renderiza ANTES de insertar el cuerpo: así un valor que contenga "{{...}}" nunca se expande dos veces.
        String html = apply(load("layout.html"), v, true).replace(BODY, body);
        return new Rendered(text, html);
    }

    static String apply(String tpl, Map<String, String> vars, boolean html) {
        Matcher s = SECTION.matcher(tpl);
        StringBuilder out = new StringBuilder();
        while (s.find()) {
            String val = vars.get(s.group(1));
            s.appendReplacement(out, Matcher.quoteReplacement(val == null || val.isBlank() ? "" : s.group(2)));
        }
        s.appendTail(out);
        Matcher m = VAR.matcher(out.toString());
        StringBuilder res = new StringBuilder();
        while (m.find()) {
            String val = vars.getOrDefault(m.group(1), "");
            if (val == null) val = "";
            m.appendReplacement(res, Matcher.quoteReplacement(html ? escapeHtml(val) : val));
        }
        m.appendTail(res);
        return res.toString();
    }

    public static String escapeHtml(String s) {
        StringBuilder b = new StringBuilder(s.length());
        for (char c : s.toCharArray()) {
            switch (c) {
                case '&' -> b.append("&amp;");
                case '<' -> b.append("&lt;");
                case '>' -> b.append("&gt;");
                case '"' -> b.append("&quot;");
                case '\'' -> b.append("&#39;");
                default -> b.append(c);
            }
        }
        return b.toString();
    }

    private String load(String file) {
        String path = basePath + file;
        try (InputStream in = Thread.currentThread().getContextClassLoader().getResourceAsStream(path)) {
            if (in == null) throw new IllegalStateException("Plantilla de correo no encontrada: " + path);
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
