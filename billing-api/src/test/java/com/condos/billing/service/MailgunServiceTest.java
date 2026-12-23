package com.condos.billing.service;

import com.condos.shared.mail.MailClient;
import com.condos.shared.mail.MailDeliveryException;
import com.condos.shared.mail.MailMessage;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.web.server.ResponseStatusException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/** S12-01: el adaptador de billing conserva el contrato previo (texto plano, 503 sin configurar, 502 si falla). */
class MailgunServiceTest {

    @Test
    void sendsPlainTextThroughSharedClient() {
        MailClient c = mock(MailClient.class);
        new MailgunService(c).send("a@x.invalid", "Recordatorio", "Hola");
        var cap = ArgumentCaptor.forClass(MailMessage.class);
        verify(c).send(cap.capture());
        assertThat(cap.getValue().html()).isNull();
        assertThat(cap.getValue().text()).isEqualTo("Hola");
    }

    @Test
    void notConfiguredIs503AndProviderErrorIs502() {
        MailClient c = mock(MailClient.class);
        doThrow(new MailDeliveryException("x", true, null)).when(c).send(any());
        assertThatThrownBy(() -> new MailgunService(c).send("a@x.invalid", "s", "t"))
                .isInstanceOfSatisfying(ResponseStatusException.class, e -> assertThat(e.getStatusCode().value()).isEqualTo(503));
        doThrow(new MailDeliveryException("Mailgun respondió 500", false, null)).when(c).send(any());
        assertThatThrownBy(() -> new MailgunService(c).send("a@x.invalid", "s", "t"))
                .isInstanceOfSatisfying(ResponseStatusException.class, e -> assertThat(e.getStatusCode().value()).isEqualTo(502));
    }

    @Test
    void logModeNeverFails() {
        var s = new MailgunService("log", "", "", "x@x.invalid", "");
        assertThat(s.isConfigured()).isTrue();
        s.send("a@x.invalid", "s", "t");
    }
}
