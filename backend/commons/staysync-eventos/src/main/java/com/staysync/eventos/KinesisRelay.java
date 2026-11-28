package com.staysync.eventos;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.services.kinesis.KinesisClient;
import software.amazon.awssdk.services.kinesis.model.PutRecordsRequest;
import software.amazon.awssdk.services.kinesis.model.PutRecordsRequestEntry;
import software.amazon.awssdk.services.kinesis.model.PutRecordsResponse;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * Copia los eventos del outbox a un Kinesis Data Stream (analítica: estadísticas por hotel y
 * archivo en S3 vía Firehose). Es independiente del relay a SNS: lleva su propia marca
 * (kinesis_en), así que si Kinesis falla SNS sigue igual y viceversa.
 * <p>
 * No conserva el orden (PutRecords no lo garantiza): los consumidores solo suman contadores.
 * Un evento puede enviarse dos veces (varias instancias o caída tras enviar): el consumidor
 * descarta duplicados por eventId. Al activarlo por primera vez envía también los eventos
 * antiguos del outbox, así las estadísticas incluyen el historial.
 */
public class KinesisRelay {

    private static final Logger log = LoggerFactory.getLogger(KinesisRelay.class);
    /** PutRecords admite hasta 500 registros por llamada. */
    private static final int LOTE = 100;

    private final JdbcTemplate jdbcTemplate;
    private final KinesisClient kinesisClient;
    private final String stream;
    private final Clock clock;

    private int fallosSeguidos;
    private Instant pausaHasta = Instant.MIN;

    public KinesisRelay(JdbcTemplate jdbcTemplate, KinesisClient kinesisClient, String stream) {
        this(jdbcTemplate, kinesisClient, stream, Clock.systemUTC());
    }

    KinesisRelay(JdbcTemplate jdbcTemplate, KinesisClient kinesisClient, String stream, Clock clock) {
        this.jdbcTemplate = jdbcTemplate;
        this.kinesisClient = kinesisClient;
        this.stream = stream;
        this.clock = clock;
    }

    @Scheduled(fixedDelayString = "${staysync.eventos.relay-ms:2000}")
    public synchronized void enviarPendientes() {
        if (clock.instant().isBefore(pausaHasta)) {
            return;
        }
        List<Map<String, Object>> pendientes = jdbcTemplate.queryForList(
                "SELECT id, tenant_id, contenido FROM outbox_eventos WHERE kinesis_en IS NULL ORDER BY id LIMIT " + LOTE);
        if (pendientes.isEmpty()) {
            return;
        }
        try {
            PutRecordsResponse respuesta = kinesisClient.putRecords(PutRecordsRequest.builder()
                    .streamName(stream)
                    .records(pendientes.stream().map(fila -> PutRecordsRequestEntry.builder()
                            .partitionKey((String) fila.get("tenant_id"))
                            .data(SdkBytes.fromUtf8String((String) fila.get("contenido")))
                            .build()).toList())
                    .build());
            // La respuesta trae un resultado por registro, en el mismo orden: se marcan los aceptados
            Timestamp ahora = Timestamp.from(clock.instant());
            for (int i = 0; i < pendientes.size(); i++) {
                if (respuesta.records().get(i).errorCode() == null) {
                    jdbcTemplate.update("UPDATE outbox_eventos SET kinesis_en = ? WHERE id = ?",
                            ahora, pendientes.get(i).get("id"));
                }
            }
            int fallidos = respuesta.failedRecordCount() == null ? 0 : respuesta.failedRecordCount();
            if (fallidos == 0) {
                fallosSeguidos = 0;
                log.debug("{} evento(s) enviados a Kinesis {}", pendientes.size(), stream);
            } else {
                // Rechazos por registro: throttling del shard o fallo interno. Se reintentan tras una pausa
                pausar(fallidos + " de " + pendientes.size() + " registros rechazados");
            }
        } catch (RuntimeException e) {
            pausar(e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
        }
    }

    private void pausar(String error) {
        fallosSeguidos++;
        Duration espera = OutboxRelay.espera(fallosSeguidos);
        pausaHasta = clock.instant().plus(espera);
        if (fallosSeguidos % OutboxRelay.AVISO_CADA == 0) {
            log.error("Kinesis lleva {} fallos seguidos; los eventos esperan en el outbox. Último: {}",
                    fallosSeguidos, error);
        } else {
            log.warn("No se pudo enviar a Kinesis {}: {}. Relay en pausa {} s", stream, error, espera.toSeconds());
        }
    }
}
