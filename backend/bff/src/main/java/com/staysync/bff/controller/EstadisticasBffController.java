package com.staysync.bff.controller;

import com.staysync.bff.security.JwtService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Estadísticas del día o del mes del hotel. Las calcula la Lambda backend/estadisticas-lambda a
 * partir del Kinesis Data Stream de eventos y quedan en DynamoDB (pk = hotel, sk = DIA#/MES#).
 */
@RestController
@RequestMapping("/bff/dashboard/estadisticas")
@RequiredArgsConstructor
@Tag(name = "BFF Estadísticas", description = "Resumen del día o del mes del hotel")
public class EstadisticasBffController {

    static final List<String> CONTADORES = List.of("reservasCreadas", "reservasConfirmadas", "reservasCanceladas",
            "checkins", "checkouts", "pagos", "ingresos", "reembolsos", "montoReembolsado");
    private static final ZoneId ZONA_HOTEL = ZoneId.of("America/Santiago");

    private final DynamoDbClient dynamoDb;
    private final JwtService jwtService;

    @Value("${staysync.estadisticas.tabla:staysync-estadisticas}")
    private String tabla;

    @Operation(summary = "Estadísticas del hotel",
               description = "periodo=dia (fecha yyyy-MM-dd) o periodo=mes (fecha yyyy-MM). Sin fecha: hoy o el mes actual")
    @GetMapping
    @PreAuthorize("hasAnyRole('ADMIN', 'RECEPCIONISTA')")
    public Map<String, Object> obtener(@RequestHeader("Authorization") String authHeader,
                                       @RequestParam(defaultValue = "dia") String periodo,
                                       @RequestParam(required = false) String fecha) {
        String sk = switch (periodo) {
            case "dia" -> "DIA#" + (fecha == null ? LocalDate.now(ZONA_HOTEL) : parsear(() -> LocalDate.parse(fecha)));
            case "mes" -> "MES#" + (fecha == null ? YearMonth.now(ZONA_HOTEL) : parsear(() -> YearMonth.parse(fecha)));
            default -> throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "periodo debe ser dia o mes");
        };
        // El hotel sale del JWT firmado: nadie puede pedir las cifras de otro hotel
        String token = authHeader.startsWith("Bearer ") ? authHeader.substring(7) : authHeader;
        String hotel = jwtService.extractTenantId(token);

        Map<String, AttributeValue> item;
        try {
            item = dynamoDb.getItem(GetItemRequest.builder().tableName(tabla)
                    .key(Map.of("pk", AttributeValue.fromS(hotel), "sk", AttributeValue.fromS(sk)))
                    .build()).item();
        } catch (SdkException e) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Las estadísticas no están disponibles ahora");
        }

        Map<String, Object> respuesta = new LinkedHashMap<>();
        respuesta.put("periodo", periodo);
        respuesta.put("fecha", sk.substring(4));
        // Un día sin eventos no tiene ítem: todo en cero
        for (String c : CONTADORES) {
            AttributeValue v = item == null ? null : item.get(c);
            respuesta.put(c, v == null || v.n() == null ? BigDecimal.ZERO : new BigDecimal(v.n()));
        }
        return respuesta;
    }

    private static Object parsear(java.util.function.Supplier<Object> parser) {
        try {
            return parser.get();
        } catch (DateTimeParseException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "fecha inválida");
        }
    }
}
