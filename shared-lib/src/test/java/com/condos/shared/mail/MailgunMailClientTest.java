package com.condos.shared.mail;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.*;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class MailgunMailClientTest {

    final String key = "k".repeat(24);

    @Test
    void sendsTextAndHtmlWithFromAndBasicAuth() {
        RestTemplate rest = new RestTemplate();
        var server = MockRestServiceServer.bindTo(rest).build();
        server.expect(requestTo("https://api.mailgun.net/v3/mg.example.invalid/messages"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header("Authorization", org.hamcrest.Matchers.startsWith("Basic ")))
                .andExpect(content().string(org.hamcrest.Matchers.allOf(
                        org.hamcrest.Matchers.containsString("from=condomina"),
                        org.hamcrest.Matchers.containsString("html=%3Cp%3E"),
                        org.hamcrest.Matchers.containsString("text=hola"))))
                .andRespond(withSuccess());
        var c = new MailgunMailClient(key, "mg.example.invalid", "condomina <no-responder@example.invalid>", null, rest);
        c.send(new MailMessage("a@example.invalid", "Asunto", "hola", "<p>hola</p>", "demo"));
        server.verify();
    }

    @Test
    void plainTextOnlyHasNoHtmlField() {
        RestTemplate rest = new RestTemplate();
        var server = MockRestServiceServer.bindTo(rest).build();
        server.expect(requestTo("https://api.mailgun.net/v3/d.invalid/messages"))
                .andExpect(content().string(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("html="))))
                .andRespond(withSuccess());
        new MailgunMailClient(key, "d.invalid", "x@d.invalid", "", rest).send(MailMessage.plain("a@d.invalid", "s", "t"));
        server.verify();
    }

    @Test
    void providerErrorDoesNotLeakResponseBody() {
        RestTemplate rest = new RestTemplate();
        var server = MockRestServiceServer.bindTo(rest).build();
        server.expect(requestTo("https://api.mailgun.net/v3/d.invalid/messages"))
                .andRespond(withStatus(HttpStatus.UNAUTHORIZED).body("secret-ish provider body"));
        var c = new MailgunMailClient(key, "d.invalid", "x@d.invalid", null, rest);
        assertThatThrownBy(() -> c.send(MailMessage.plain("a@d.invalid", "s", "t")))
                .isInstanceOf(MailDeliveryException.class)
                .hasMessage("Mailgun respondió 401")
                .satisfies(e -> assertThat(((MailDeliveryException) e).isNotConfigured()).isFalse());
    }

    @Test
    void notConfiguredFailsWithoutCallingProvider() {
        var c = new MailgunMailClient("", "d.invalid", "x@d.invalid", null, new RestTemplate());
        assertThat(c.isConfigured()).isFalse();
        assertThatThrownBy(() -> c.send(MailMessage.plain("a@d.invalid", "s", "t")))
                .isInstanceOf(MailDeliveryException.class)
                .satisfies(e -> assertThat(((MailDeliveryException) e).isNotConfigured()).isTrue());
    }

    @Test
    void factoryChoosesByDeliveryAndRejectsUnknown() {
        assertThat(MailClient.create("log", null, null, null, null)).isInstanceOf(LogOnlyMailClient.class);
        assertThat(MailClient.create(null, key, "d", "f", null)).isInstanceOf(MailgunMailClient.class);
        assertThatThrownBy(() -> MailClient.create("smtp", key, "d", "f", null)).isInstanceOf(IllegalStateException.class);
    }
}
