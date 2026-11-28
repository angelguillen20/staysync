package com.staysync.eventos;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestTemplate;

import java.io.IOException;
import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.*;
import static org.springframework.test.web.client.response.MockRestResponseCreators.*;

@DisplayName("Entrega de eventos por HTTP")
class PublicadorHttpTest {

    private static final String EVENTO = "{\"eventId\":\"e1\",\"tipo\":\"PagoEfectuado\"}";

    private MockRestServiceServer servidor;
    private PublicadorHttp publicador;

    @BeforeEach
    void preparar() {
        RestTemplate rest = new RestTemplate();
        servidor = MockRestServiceServer.bindTo(rest).build();
        publicador = new PublicadorHttp(rest, PublicadorHttp.URL_LOCAL);
    }

    @Test
    @DisplayName("Envía el evento solo a los servicios suscritos a su tipo, con el hotel en X-Tenant-Id")
    void soloSuscritos() {
        for (String url : new String[] {"http://localhost:8083", "http://localhost:8086"}) {   // reservas y notificaciones
            servidor.expect(requestTo(url + "/internal/eventos"))
                    .andExpect(method(HttpMethod.POST))
                    .andExpect(header("X-Tenant-Id", "hotel-andes"))
                    .andExpect(content().string(EVENTO))
                    .andRespond(withSuccess());
        }

        publicador.publicar(TiposEvento.PAGO_EFECTUADO, "hotel-andes", EVENTO);

        servidor.verify();   // y nada a pagos, habitaciones ni servicios
    }

    @Test
    @DisplayName("Si el servicio no pudo procesar ese evento (500), se rechaza solo ese evento")
    void errorDelConsumidorRechazaElEvento() {
        servidor.expect(requestTo("http://localhost:8085/internal/eventos")).andRespond(withServerError());

        assertThatThrownBy(() -> publicador.publicar(TiposEvento.RESERVA_CANCELADA, "hotel-andes", EVENTO))
                .isInstanceOf(OutboxRelay.EventoRechazado.class)
                .hasMessageContaining("pagos");
    }

    @Test
    @DisplayName("Servicio caído, sin la ruta o inalcanzable: error general (el relay se pausa)")
    void errorGeneral() {
        servidor.expect(requestTo("http://localhost:8082/internal/eventos")).andRespond(withStatus(HttpStatus.SERVICE_UNAVAILABLE));
        assertThatThrownBy(() -> publicador.publicar(TiposEvento.RESERVA_CHECKIN, "hotel-andes", EVENTO))
                .isInstanceOf(HttpServerErrorException.class);

        servidor.reset();
        servidor.expect(requestTo("http://localhost:8082/internal/eventos")).andRespond(withStatus(HttpStatus.NOT_FOUND));
        assertThatThrownBy(() -> publicador.publicar(TiposEvento.RESERVA_CHECKIN, "hotel-andes", EVENTO))
                .isInstanceOf(HttpClientErrorException.class);

        servidor.reset();
        servidor.expect(requestTo("http://localhost:8082/internal/eventos")).andRespond(withException(new IOException("Connection refused")));
        assertThatThrownBy(() -> publicador.publicar(TiposEvento.RESERVA_CHECKIN, "hotel-andes", EVENTO))
                .isInstanceOf(ResourceAccessException.class);
        assertThat(OutboxRelay.esErrorGeneral(new ResourceAccessException("x"))).isTrue();
    }

    @Test
    @DisplayName("Exige la URL de cada servicio suscrito")
    void exigeUrls() {
        Map<String, String> incompletas = new HashMap<>(PublicadorHttp.URL_LOCAL);
        incompletas.remove("servicios");
        assertThatThrownBy(() -> new PublicadorHttp(new RestTemplate(), incompletas))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("servicios");
    }
}
