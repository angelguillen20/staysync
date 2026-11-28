package com.staysync.eventos;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.jackson.JacksonAutoConfiguration;
import org.springframework.boot.autoconfigure.jdbc.JdbcTemplateAutoConfiguration;
import org.springframework.boot.autoconfigure.transaction.TransactionAutoConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.core.env.Environment;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.RestTemplate;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;

/**
 * Outbox y procesador siempre disponibles en servicios con base de datos. La entrega por HTTP
 * (relay) solo con staysync.eventos.publicar=true: en tests los eventos quedan guardados en el
 * outbox y se entregan cuando se active.
 */
@AutoConfiguration(after = {JdbcTemplateAutoConfiguration.class, TransactionAutoConfiguration.class,
        JacksonAutoConfiguration.class})
@ConditionalOnBean({JdbcTemplate.class, PlatformTransactionManager.class})
public class EventosAutoConfiguration {

    @Bean
    public EsquemaEventos esquemaEventos(JdbcTemplate jdbcTemplate) {
        return new EsquemaEventos(jdbcTemplate);
    }

    @Bean
    public Outbox outbox(JdbcTemplate jdbcTemplate, ObjectMapper objectMapper, EsquemaEventos esquema) {
        return new Outbox(jdbcTemplate, objectMapper);
    }

    @Bean
    public ProcesadorEventos procesadorEventos(ObjectMapper objectMapper, JdbcTemplate jdbcTemplate,
                                               PlatformTransactionManager transactionManager,
                                               EsquemaEventos esquema) {
        return new ProcesadorEventos(objectMapper, jdbcTemplate, new TransactionTemplate(transactionManager));
    }

    @Configuration(proxyBeanMethods = false)
    @EnableScheduling
    @ConditionalOnProperty(prefix = "staysync.eventos", name = "publicar", havingValue = "true")
    static class RelayConfiguration {

        /** URL de cada servicio: staysync.eventos.destinos.<servicio> (env STAYSYNC_EVENTOS_DESTINOS_<SERVICIO>). */
        @Bean
        public OutboxRelay outboxRelay(JdbcTemplate jdbcTemplate, Environment env, EsquemaEventos esquema) {
            Map<String, String> urls = new HashMap<>();
            PublicadorHttp.URL_LOCAL.forEach((servicio, local) ->
                    urls.put(servicio, env.getProperty("staysync.eventos.destinos." + servicio, local)));
            SimpleClientHttpRequestFactory timeouts = new SimpleClientHttpRequestFactory();
            timeouts.setConnectTimeout(Duration.ofSeconds(3));
            timeouts.setReadTimeout(Duration.ofSeconds(10));
            return new OutboxRelay(jdbcTemplate, new PublicadorHttp(new RestTemplate(timeouts), urls));
        }
    }
}
