package com.staysync.servicios.messaging;

import com.staysync.eventos.EventoDominio;
import com.staysync.eventos.ProcesadorEventos;
import com.staysync.eventos.TiposEvento;
import com.staysync.servicios.service.AseoService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.util.Map;
import java.util.function.Consumer;

/** Eventos recibidos por HTTP: agenda, cancela o libera las tareas de aseo según la reserva. */
@RestController
@RequiredArgsConstructor
public class EventosServiciosListener {

    private final ProcesadorEventos procesador;
    private final AseoService aseoService;

    /** El outbox de quien publica envía aquí cada evento por HTTP (OutboxRelay). */
    @PostMapping("/internal/eventos")
    public void recibir(@RequestBody String mensaje) {
        procesador.procesar(mensaje, manejadores());
    }

    Map<String, Consumer<EventoDominio>> manejadores() {
        return Map.of(
                TiposEvento.RESERVA_CONFIRMADA, e -> aseoService.programar(
                        e.payloadLong("reservaId"), e.payloadLong("habitacionId"), fechaSalida(e)),
                TiposEvento.RESERVA_CANCELADA, e -> aseoService.cancelar(e.payloadLong("reservaId")),
                TiposEvento.RESERVA_CHECKOUT, e -> aseoService.marcarPendiente(
                        e.payloadLong("reservaId"), e.payloadLong("habitacionId"), fechaSalida(e)));
    }

    private static LocalDate fechaSalida(EventoDominio e) {
        return LocalDate.parse(e.payloadString("fechaSalida"));
    }
}
