package com.condos.auth.mail;

import com.condos.shared.mail.MailClient;
import com.condos.shared.mail.MailMessage;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.mock.env.MockEnvironment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

/** S12-01: plantillas (HTML + texto, escape, enlace con el token en el fragmento) y APP_URL obligatoria en prod. */
class AuthMailerTest {

    final MailClient client = mock(MailClient.class);
    final String token = "t".repeat(43);

    MailMessage sent() {
        var cap = ArgumentCaptor.forClass(MailMessage.class);
        verify(client).send(cap.capture());
        return cap.getValue();
    }

    @Test
    void passwordResetHasLinkInFragmentHtmlAndText() {
        new AuthMailer(client, "https://app.example.invalid/", new MockEnvironment()).sendPasswordReset("ana@x.invalid", "Ana", token);
        MailMessage m = sent();
        assertThat(m.subject()).isEqualTo("Restablece tu contraseña de condomina");
        assertThat(m.template()).isEqualTo("password-reset");
        assertThat(m.text()).contains("Hola, Ana:").contains("https://app.example.invalid/restablecer#t=" + token)
                .contains("60 minutos").contains("/aviso-de-privacidad");
        assertThat(m.html()).contains("href=\"https://app.example.invalid/restablecer#t=" + token + "\"")
                .contains("lang=\"es-MX\"").contains("Crear contraseña nueva").contains("¿No fuiste tú?");
    }

    @Test
    void namesAreEscapedInHtml() {
        new AuthMailer(client, "https://app.example.invalid", new MockEnvironment()).sendInvite("a@x.invalid",
                new InviteContext("RESIDENT", "<script>x</script>", "Admin & Cía", "Torre <b>", "A-101", null, "CONDOMINO"), token);
        MailMessage m = sent();
        assertThat(m.subject()).isEqualTo("Admin & Cía te dio acceso a condomina");
        assertThat(m.html()).contains("&lt;script&gt;x&lt;/script&gt;").contains("Admin &amp; Cía")
                .contains("Torre &lt;b&gt;").doesNotContain("<script>").contains("/definir-contrasena#t=" + token)
                .contains("72 horas");
        assertThat(m.text()).contains("para A-101 en Torre <b>");
    }

    @Test
    void staffInviteUsesSpanishRoleNeverTheEnum() {
        new AuthMailer(client, "https://app.example.invalid", new MockEnvironment()).sendInvite("a@x.invalid",
                new InviteContext("STAFF", "Luis", "Admin MX", null, null, "Marta", "SUPERVISOR"), token);
        MailMessage m = sent();
        assertThat(m.subject()).isEqualTo("Marta te invitó a Admin MX en condomina");
        assertThat(m.text()).contains("como Supervisor.").doesNotContain("SUPERVISOR");
        assertThat(m.html()).doesNotContain("SUPERVISOR");
    }

    @Test
    void staffWithoutOrgNameDoesNotInventIt() {
        new AuthMailer(client, "https://app.example.invalid", new MockEnvironment()).sendInvite("a@x.invalid",
                new InviteContext("STAFF", "Luis", null, null, null, "Marta", "OPERATIVO"), token);
        MailMessage m = sent();
        assertThat(m.subject()).isEqualTo("Marta te invitó a condomina");
        assertThat(m.text()).contains("te invitó a unirte a su equipo en condomina como Operativo.");
        assertThat(m.html()).contains("a su equipo").doesNotContain("Tu administración");
    }

    @Test
    void residentWithoutOptionalDataOmitsThem() {
        new AuthMailer(client, "https://app.example.invalid", new MockEnvironment()).sendInvite("a@x.invalid",
                new InviteContext("RESIDENT", null, null, null, null, null, null), token);
        MailMessage m = sent();
        assertThat(m.text()).contains("Tu administración te dio acceso a condomina. Desde ahí").doesNotContain("Hola,");
    }

    @Test
    void prodRequiresHttpsAppUrl() {
        var prod = new MockEnvironment();
        prod.setActiveProfiles("prod");
        assertThatThrownBy(() -> new AuthMailer(client, "", prod)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> new AuthMailer(client, "http://app.example.invalid", prod)).isInstanceOf(IllegalStateException.class);
        new AuthMailer(client, "https://app.example.invalid", prod);
    }
}
