package com.staysync.pagos.messaging;

import com.staysync.eventos.EventoDominio;
import com.staysync.eventos.ProcesadorEventos;
import com.staysync.eventos.TiposEvento;
import com.staysync.pagos.service.PagoService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;
import java.util.function.Consumer;

/** Eventos recibidos por HTTP: si se cancela una reserva ya pagada, se reembolsa automáticamente. */
@RestController
@RequiredArgsConstructor
public class EventosPagoListener {

    private final ProcesadorEventos procesador;
    private final PagoService pagoService;

    /** El outbox de quien publica envía aquí cada evento por HTTP (OutboxRelay). */
    @PostMapping("/internal/eventos")
    public void recibir(@RequestBody String mensaje) {
        procesador.procesar(mensaje, manejadores());
    }

    Map<String, Consumer<EventoDominio>> manejadores() {
        return Map.of(TiposEvento.RESERVA_CANCELADA,
                e -> pagoService.reembolsarPorCancelacion(e.payloadLong("reservaId")));
    }
}
