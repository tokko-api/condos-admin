package com.condos.shared.mail;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class MailTemplatesTest {

    final MailTemplates t = new MailTemplates("mailtest/");

    @Test
    void escapesVariablesInHtmlButNotInText() {
        var r = t.render("demo", Map.of("nombre", "<script>alert(1)</script>", "administradora", "Pérez & Hijos",
                "asunto", "A \"b\"", "appUrl", "https://app.example.invalid"));
        assertThat(r.html()).contains("Hola, &lt;script&gt;alert(1)&lt;/script&gt;:")
                .contains("Pérez &amp; Hijos").contains("<title>A &quot;b&quot;</title>")
                .contains("https://app.example.invalid/aviso-de-privacidad")
                .doesNotContain("<script>").doesNotContain("<!--BODY-->");
        assertThat(r.text()).contains("Hola, <script>alert(1)</script>:").contains("Pérez & Hijos");
    }

    @Test
    void sectionDisappearsWithoutValue() {
        var r = t.render("demo", Map.of("administradora", "Admin"));
        assertThat(r.html()).doesNotContain("Hola");
        assertThat(r.text()).doesNotContain("Hola");
    }

    @Test
    void valuesAreNeverExpandedTwice() {
        var r = t.render("demo", Map.of("nombre", "{{appUrl}}", "administradora", "x", "appUrl", "https://u.invalid"));
        assertThat(r.html()).contains("Hola, {{appUrl}}:");
        assertThat(r.text()).contains("Hola, {{appUrl}}:");
    }
}
