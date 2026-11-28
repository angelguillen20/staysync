package com.staysync.reservas.messaging;

import com.staysync.eventos.EventoDominio;
import com.staysync.eventos.ProcesadorEventos;
import com.staysync.eventos.TiposEvento;
import com.staysync.reservas.service.ReservaService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;
import java.util.function.Consumer;

/** Eventos recibidos por HTTP: cuando Pagos cobra, la reserva pendiente pasa a CONFIRMADA. */
@RestController
@RequiredArgsConstructor
public class EventosReservaListener {

    private final ProcesadorEventos procesador;
    private final ReservaService reservaService;

    /** El outbox de quien publica envía aquí cada evento por HTTP (OutboxRelay). */
    @PostMapping("/internal/eventos")
    public void recibir(@RequestBody String mensaje) {
        procesador.procesar(mensaje, manejadores());
    }

    Map<String, Consumer<EventoDominio>> manejadores() {
        return Map.of(TiposEvento.PAGO_EFECTUADO,
                e -> reservaService.confirmarPorPago(e.payloadLong("reservaId")));
    }
}
