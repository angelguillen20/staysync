package com.staysync.eventos;

import com.staysync.tenant.TenantHeaders;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.web.client.HttpStatusCodeException;
import org.springframework.web.client.RestTemplate;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * Entrega cada evento con un POST a /internal/eventos de cada servicio suscrito a su tipo, con el
 * hotel en X-Tenant-Id. Es la comunicación directa entre servicios, sin broker: si un servicio está
 * caído, el evento espera en el outbox de quien lo publicó (y los siguientes también, para
 * conservar el orden).
 * <p>
 * Errores de la respuesta:
 * <ul>
 *   <li>404 (ruta o URL mal configurada), 502, 503, 504 y sin respuesta (conexión rechazada,
 *       timeout): error general, el relay se pausa y reintenta en orden.</li>
 *   <li>Cualquier otro 4xx/5xx: ese servicio no pudo procesar este evento. Se aplaza solo este
 *       evento ({@link OutboxRelay.EventoRechazado}) para no bloquear al resto.</li>
 * </ul>
 */
public class PublicadorHttp implements OutboxRelay.Publicador {

    public static final String RUTA = "/internal/eventos";

    /**
     * Quién recibe cada tipo (el mismo reparto que los filtros de las colas de la etapa con SNS/SQS),
     * en un orden fijo para que entregas y reintentos se lean igual en los logs.
     */
    static final Map<String, Set<String>> SUSCRIPCIONES = new LinkedHashMap<>();

    static {
        SUSCRIPCIONES.put("reservas", Set.of(TiposEvento.PAGO_EFECTUADO));
        SUSCRIPCIONES.put("pagos", Set.of(TiposEvento.RESERVA_CANCELADA));
        SUSCRIPCIONES.put("habitaciones", Set.of(TiposEvento.RESERVA_CHECKIN, TiposEvento.RESERVA_CHECKOUT));
        SUSCRIPCIONES.put("servicios", Set.of(TiposEvento.RESERVA_CONFIRMADA, TiposEvento.RESERVA_CANCELADA,
                TiposEvento.RESERVA_CHECKOUT));
        SUSCRIPCIONES.put("notificaciones", Set.of(TiposEvento.RESERVA_CREADA, TiposEvento.RESERVA_CONFIRMADA,
                TiposEvento.RESERVA_CANCELADA, TiposEvento.RESERVA_CHECKIN, TiposEvento.RESERVA_CHECKOUT,
                TiposEvento.PAGO_EFECTUADO, TiposEvento.REEMBOLSO_EFECTUADO));
    }

    /** URL de cada servicio si no se configura staysync.eventos.destinos.&lt;servicio&gt; (desarrollo sin Docker). */
    static final Map<String, String> URL_LOCAL = Map.of(
            "habitaciones", "http://localhost:8082",
            "reservas", "http://localhost:8083",
            "servicios", "http://localhost:8084",
            "pagos", "http://localhost:8085",
            "notificaciones", "http://localhost:8086");

    private static final Set<Integer> ERRORES_GENERALES = Set.of(404, 502, 503, 504);

    private final RestTemplate restTemplate;
    private final Map<String, String> urls;

    /** @param urls URL base de cada servicio suscrito (sin la ruta), p. ej. http://reservas:8083 */
    public PublicadorHttp(RestTemplate restTemplate, Map<String, String> urls) {
        for (String servicio : SUSCRIPCIONES.keySet()) {
            if (!urls.containsKey(servicio)) {
                throw new IllegalArgumentException("Falta la URL del servicio " + servicio);
            }
        }
        this.restTemplate = restTemplate;
        this.urls = urls;
    }

    @Override
    public void publicar(String tipo, String tenantId, String contenido) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set(TenantHeaders.HEADER, tenantId);
        HttpEntity<String> peticion = new HttpEntity<>(contenido, headers);
        SUSCRIPCIONES.forEach((servicio, tipos) -> {
            if (!tipos.contains(tipo)) {
                return;
            }
            try {
                restTemplate.postForEntity(urls.get(servicio) + RUTA, peticion, Void.class);
            } catch (HttpStatusCodeException e) {
                if (ERRORES_GENERALES.contains(e.getStatusCode().value())) {
                    throw e;
                }
                throw new OutboxRelay.EventoRechazado(servicio + " respondió " + e.getStatusCode().value()
                        + " al evento " + tipo);
            }
        });
    }

}
