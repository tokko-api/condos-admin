package com.condos.auth.mail;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.concurrent.Executor;

/**
 * S12-02: hilo acotado para "¿Olvidaste tu contraseña?" (la respuesta no espera al correo, así el tiempo no revela si
 * la cuenta existe). Cola de 200; si se llena, la solicitud se descarta con un aviso en el log.
 */
@Configuration
public class MailExecutorConfig {

    @Bean(name = "mailExecutor")
    Executor mailExecutor() {
        var ex = new ThreadPoolTaskExecutor();
        ex.setCorePoolSize(2);
        ex.setMaxPoolSize(2);
        ex.setQueueCapacity(200);
        ex.setThreadNamePrefix("mail-");
        ex.initialize();
        return ex;
    }
}
