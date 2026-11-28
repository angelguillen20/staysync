package com.staysync.bff.controller;

import com.staysync.bff.config.SecurityConfig;
import com.staysync.bff.security.JwtAuthFilter;
import com.staysync.bff.security.JwtService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.DynamoDbException;
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest;
import software.amazon.awssdk.services.dynamodb.model.GetItemResponse;

import java.util.Map;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@WebMvcTest(controllers = EstadisticasBffController.class)
@Import({SecurityConfig.class, JwtAuthFilter.class})
@DisplayName("Estadísticas del hotel")
class EstadisticasBffControllerTest {

    private static final String AUTH = "Bearer token";

    @Autowired MockMvc mockMvc;
    @MockitoBean DynamoDbClient dynamoDb;
    @MockitoBean JwtService jwtService;
    @MockitoBean com.staysync.bff.client.UsuariosClient usuariosClient; // lo pide HotelPublicoFilter

    @Test
    @WithMockUser(roles = "RECEPCIONISTA")
    @DisplayName("Lee el ítem del mes del hotel del JWT y completa con ceros lo que falta")
    void mesDelHotel() throws Exception {
        when(jwtService.extractTenantId("token")).thenReturn("hotel-andes");
        when(dynamoDb.getItem(any(GetItemRequest.class))).thenReturn(GetItemResponse.builder()
                .item(Map.of("pagos", AttributeValue.fromN("3"), "ingresos", AttributeValue.fromN("135000")))
                .build());

        mockMvc.perform(get("/bff/dashboard/estadisticas").param("periodo", "mes").param("fecha", "2026-11")
                        .header("Authorization", AUTH))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.fecha").value("2026-11"))
                .andExpect(jsonPath("$.pagos").value(3))
                .andExpect(jsonPath("$.ingresos").value(135000))
                .andExpect(jsonPath("$.checkins").value(0));

        verify(dynamoDb).getItem(argThat((GetItemRequest r) -> "staysync-estadisticas".equals(r.tableName())
                && "hotel-andes".equals(r.key().get("pk").s()) && "MES#2026-11".equals(r.key().get("sk").s())));
    }

    @Test
    @WithMockUser(roles = "ADMIN")
    @DisplayName("Un día sin eventos devuelve todo en cero")
    void diaVacio() throws Exception {
        when(jwtService.extractTenantId("token")).thenReturn("hotel-andes");
        when(dynamoDb.getItem(any(GetItemRequest.class))).thenReturn(GetItemResponse.builder().build());

        mockMvc.perform(get("/bff/dashboard/estadisticas").param("periodo", "dia").param("fecha", "2026-11-28")
                        .header("Authorization", AUTH))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.reservasCreadas").value(0));
    }

    @Test
    @WithMockUser(roles = "ADMIN")
    @DisplayName("Fecha o periodo inválidos: 400 sin consultar DynamoDB")
    void validaParametros() throws Exception {
        mockMvc.perform(get("/bff/dashboard/estadisticas").param("periodo", "dia").param("fecha", "2026-13-01")
                .header("Authorization", AUTH)).andExpect(status().isBadRequest());
        mockMvc.perform(get("/bff/dashboard/estadisticas").param("periodo", "anio")
                .header("Authorization", AUTH)).andExpect(status().isBadRequest());
        verifyNoInteractions(dynamoDb);
    }

    @Test
    @WithMockUser(roles = "HUESPED")
    @DisplayName("Un huésped no puede verlas")
    void huespedNo() throws Exception {
        mockMvc.perform(get("/bff/dashboard/estadisticas").header("Authorization", AUTH))
                .andExpect(status().isForbidden());
        verifyNoInteractions(dynamoDb);
    }

    @Test
    @WithMockUser(roles = "ADMIN")
    @DisplayName("DynamoDB caído o sin tabla: 503")
    void dynamoCaido() throws Exception {
        when(jwtService.extractTenantId("token")).thenReturn("hotel-andes");
        when(dynamoDb.getItem(any(GetItemRequest.class))).thenThrow(DynamoDbException.builder().message("no existe").build());

        mockMvc.perform(get("/bff/dashboard/estadisticas").header("Authorization", AUTH))
                .andExpect(status().isServiceUnavailable());
    }
}
