package com.staysync.eventos;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * Entrega los eventos pendientes del outbox, en orden, a través de un {@link Publicador} (en esta
 * etapa, {@link PublicadorHttp}: una llamada HTTP a cada servicio suscrito). Ningún evento se abandona.
 * <ul>
 *   <li>Error general (un servicio caído o inalcanzable, timeout...): se corta la pasada y el relay
 *       entero se pausa con espera creciente ({@link #ESPERA_BASE}, el doble en cada fallo seguido,
 *       hasta {@link #ESPERA_MAX}). Las filas no se marcan, así que al volver el servicio se sigue
 *       desde el evento más antiguo y se conserva el orden.</li>
 *   <li>Un servicio rechaza ese evento concreto ({@link EventoRechazado}): solo ese evento se aplaza
 *       (proximo_intento) y la pasada sigue, para que un evento defectuoso no bloquee al resto.</li>
 * </ul>
 * Con varias instancias un evento puede publicarse dos veces: por eso los consumidores
 * son idempotentes (ver {@link ProcesadorEventos}).
 */
public class OutboxRelay {

    private static final Logger log = LoggerFactory.getLogger(OutboxRelay.class);
    static final Duration ESPERA_BASE = Duration.ofSeconds(2);
    static final Duration ESPERA_MAX = Duration.ofMinutes(1);
    /** Cada cuántos fallos seguidos se loguea como error, para que una caída larga se note. */
    static final int AVISO_CADA = 10;
    private static final int LOTE = 50;

    private final JdbcTemplate jdbcTemplate;
    private final Publicador publicador;
    private final Clock clock;

    /** Fallos generales seguidos y momento hasta el que el relay no publica. */
    private int fallosSeguidos;
    private Instant pausaHasta = Instant.MIN;

    /** Entrega un evento a quien corresponda. */
    @FunctionalInterface
    public interface Publicador {
        /**
         * Lanza {@link EventoRechazado} si un destino rechaza este evento en concreto; cualquier otra
         * excepción se trata como error general. Si un destino ya lo recibió y otro falla, se vuelve a
         * enviar a todos: los consumidores descartan los duplicados.
         */
        void publicar(String tipo, String tenantId, String contenido);
    }

    /** Un destino rechazó este evento en concreto: se aplaza solo este y la pasada sigue. */
    public static class EventoRechazado extends RuntimeException {
        public EventoRechazado(String mensaje) {
            super(mensaje);
        }
    }

    public OutboxRelay(JdbcTemplate jdbcTemplate, Publicador publicador) {
        this(jdbcTemplate, publicador, Clock.systemUTC());
    }

    OutboxRelay(JdbcTemplate jdbcTemplate, Publicador publicador, Clock clock) {
        this.jdbcTemplate = jdbcTemplate;
        this.publicador = publicador;
        this.clock = clock;
    }

    @Scheduled(fixedDelayString = "${staysync.eventos.relay-ms:2000}")
    public synchronized void publicarPendientes() {
        Instant ahora = clock.instant();
        if (ahora.isBefore(pausaHasta)) {
            return;
        }
        List<Map<String, Object>> pendientes = jdbcTemplate.queryForList(
                "SELECT id, tipo, tenant_id, contenido, intentos FROM outbox_eventos "
                        + "WHERE publicado_en IS NULL AND (proximo_intento IS NULL OR proximo_intento <= ?) "
                        + "ORDER BY id LIMIT " + LOTE,
                Timestamp.from(ahora));
        for (Map<String, Object> fila : pendientes) {
            if (!publicar(fila)) {
                return;
            }
        }
    }

    /** Devuelve false si hay que cortar la pasada (error general). */
    private boolean publicar(Map<String, Object> fila) {
        Object id = fila.get("id");
        String tipo = (String) fila.get("tipo");
        try {
            publicador.publicar(tipo, (String) fila.get("tenant_id"), (String) fila.get("contenido"));
            jdbcTemplate.update("UPDATE outbox_eventos SET publicado_en = ? WHERE id = ?",
                    Timestamp.from(clock.instant()), id);
            log.info("Evento {} entregado (outbox id={})", tipo, id);
            fallosSeguidos = 0;
            return true;
        } catch (RuntimeException e) {
            String error = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            String errorGuardado = error.length() > 500 ? error.substring(0, 500) : error;
            if (esErrorGeneral(e)) {
                fallosSeguidos++;
                Duration espera = espera(fallosSeguidos);
                pausaHasta = clock.instant().plus(espera);
                jdbcTemplate.update("UPDATE outbox_eventos SET intentos = intentos + 1, ultimo_error = ? WHERE id = ?",
                        errorGuardado, id);
                if (fallosSeguidos % AVISO_CADA == 0) {
                    log.error("Los destinos llevan {} fallos seguidos; los eventos esperan en el outbox. Último: {}",
                            fallosSeguidos, error);
                } else {
                    log.warn("No se pudo publicar el evento {} (outbox id={}): {}. Relay en pausa {} s",
                            tipo, id, error, espera.toSeconds());
                }
                return false;
            }
            int intentos = ((Number) fila.get("intentos")).intValue() + 1;
            Duration espera = espera(intentos);
            jdbcTemplate.update("UPDATE outbox_eventos SET intentos = intentos + 1, proximo_intento = ?, "
                            + "ultimo_error = ? WHERE id = ?",
                    Timestamp.from(clock.instant().plus(espera)), errorGuardado, id);
            if (intentos % AVISO_CADA == 0) {
                log.error("Un destino rechaza el evento {} (outbox id={}) tras {} intentos: {}", tipo, id, intentos, error);
            } else {
                log.warn("Un destino rechazó el evento {} (outbox id={}, intento {}): {}. Se reintenta en {} s",
                        tipo, id, intentos, error, espera.toSeconds());
            }
            return true;
        }
    }

    /** false solo si un destino rechazó este evento en concreto: los demás eventos pueden seguir. */
    static boolean esErrorGeneral(RuntimeException e) {
        return !(e instanceof EventoRechazado);
    }

    /** Espera tras el fallo número {@code fallos}: 2 s, 4 s, 8 s... hasta 1 min. */
    static Duration espera(int fallos) {
        Duration espera = ESPERA_BASE.multipliedBy(1L << Math.min(Math.max(fallos - 1, 0), 10));
        return espera.compareTo(ESPERA_MAX) > 0 ? ESPERA_MAX : espera;
    }

}
