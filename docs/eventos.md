# Contrato de eventos de dominio

> **Etapa 1 (solo Cognito).** En esta versión no hay SNS ni SQS: los servicios se avisan con llamadas HTTP directas. La etapa 2 (rama `etapa-2-cognito-sns-sqs`) cambia el transporte a SNS + SQS sin tocar los eventos ni los manejadores.

Los microservicios se comunican con eventos. Quien publica guarda el evento en su outbox y el relay lo entrega con un `POST /internal/eventos` a cada servicio suscrito a ese tipo, con el hotel en `X-Tenant-Id`. No hay broker: es una llamada directa entre servicios.

```
 ms_reservas ─┐                    ┌─► POST /internal/eventos ─► ms_notificaciones
              ├─► outbox ─► relay ─┼─► POST /internal/eventos ─► ms_reservas
 ms_pago     ─┘   (BD)     HTTP    ├─► POST /internal/eventos ─► ms_habitaciones
                                   ├─► POST /internal/eventos ─► ms_servicios
                                   └─► POST /internal/eventos ─► ms_pago
```

La librería común es `backend/commons/staysync-eventos`. Incluye el sobre de los eventos, el outbox, el relay (`OutboxRelay` + `PublicadorHttp`) y el procesador idempotente para consumidores. Los servicios que la usan son `ms_reservas`, `ms_pago`, `ms_habitaciones`, `ms_notificaciones` y `ms_servicios`. `ms_usuarios`, `ms_OTA` y `ms_BFF` no participan.

## Sobre del evento

Todos los eventos usan el record `EventoDominio`. El cuerpo del mensaje es su JSON:

```json
{
  "eventId": "3f1c9a2e-7b4d-4e8a-9c1f-2d6b8e0a5f47",
  "tipo": "ReservaConfirmada",
  "version": 1,
  "tenantId": "hotel-andes",
  "ocurridoEn": "2026-11-04T17:35:21.123Z",
  "payload": { "reservaId": 42, "...": "..." }
}
```

| Campo | Tipo | Significado |
|---|---|---|
| `eventId` | String (UUID) | Identificador único. Los consumidores lo usan para descartar duplicados. |
| `tipo` | String | Uno de los tipos de [Catálogo](#catálogo-de-eventos). El relay lo usa para saber a qué servicios enviarlo. |
| `version` | int | Versión del payload, para evolucionarlo sin romper consumidores. Hoy siempre vale `1`, y ningún consumidor la comprueba todavía. |
| `tenantId` | String | Hotel al que pertenece el evento. Debe cumplir `^[a-z0-9][a-z0-9-]{1,63}$`. |
| `ocurridoEn` | Instant | Momento en que ocurrió el hecho. |
| `payload` | objeto | Datos del evento. Depende del tipo. |

El cuerpo del `POST` es directamente el JSON del evento, y el header `X-Tenant-Id` lleva el hotel (el filtro de hotel de cada servicio lo exige).

## Catálogo de eventos

Las constantes están en `TiposEvento`.

| Tipo | Publica | Cuándo |
|---|---|---|
| `ReservaCreada` | ms_reservas | Se crea una reserva en estado `PENDIENTE` (falta el pago). `POST /api/v1/reservas`. |
| `ReservaConfirmada` | ms_reservas | La reserva pasa a `CONFIRMADA`: por cambio de estado manual o automáticamente al recibir `PagoEfectuado` si seguía `PENDIENTE`. |
| `ReservaCancelada` | ms_reservas | La reserva pasa a `CANCELADA`: cancelación del huésped (`PATCH /api/v1/reservas/{id}/cancelar` o `DELETE /api/v1/reservas/{id}`), cambio de estado manual o cierre automático de reservas `PENDIENTE` vencidas (cada hora y al arrancar ms_reservas). |
| `ReservaCheckin` | ms_reservas | La reserva pasa a `CHECKIN`. |
| `ReservaCheckout` | ms_reservas | La reserva pasa a `CHECKOUT`. |
| `PagoEfectuado` | ms_pago | Pago cobrado (`COMPLETADO`), en recepción (`POST /api/v1/pagos`) o por Stripe al confirmar una sesión pagada. |
| `ReembolsoEfectuado` | ms_pago | Pago marcado como `REEMBOLSADO`: reembolso manual (`POST /api/v1/pagos/{pagoId}/reembolso`) o automático al recibir `ReservaCancelada`, con un evento por cada pago. Solo cambia el estado en la base de datos: no devuelve el dinero en Stripe ni en caja. |

Los siguientes cambios **no** publican evento:

- El paso de `CONFIRMADA` a `NO_SHOW`.
- La modificación de una reserva (fechas, habitación o precio).

En consecuencia, los consumidores no se enteran de ellos. La tarea de aseo conserva la habitación y la fecha de salida originales, y en un `NO_SHOW` queda `PROGRAMADA`. Tampoco se envía email al huésped.

### Payload de los eventos de reserva

Todos los tipos `Reserva*` comparten el mismo payload (`ReservaService.publicar`):

| Clave | Tipo JSON | Notas |
|---|---|---|
| `reservaId` | número | |
| `codigo` | string | `RES-` seguido de 8 caracteres |
| `usuarioId` | número | |
| `habitacionId` | número | |
| `fechaEntrada` | string | `yyyy-MM-dd` |
| `fechaSalida` | string | `yyyy-MM-dd` |
| `precioTotal` | número | Decimal. No tiene un número fijo de decimales (en `ReservaCreada` suele llevar 1 y en el resto 2): no dependas de ello. |
| `estado` | string | Estado tras el cambio, que siempre corresponde al tipo: `PENDIENTE` (en `ReservaCreada`), `CONFIRMADA`, `CANCELADA`, `CHECKIN` o `CHECKOUT` |
| `huespedEmail` | string | Opcional: solo si la reserva lo tiene |
| `huespedNombre` | string | Opcional: solo si la reserva lo tiene |

### Payload de los eventos de pago

`PagoEfectuado` y `ReembolsoEfectuado` comparten el mismo payload (`PagoEventos`):

| Clave | Tipo JSON | Notas |
|---|---|---|
| `pagoId` | número | |
| `referencia` | string | `PAY-…` (recepción) o `STRIPE-…` (Stripe) |
| `reservaId` | número | |
| `usuarioId` | número | |
| `monto` | número | Importe. El número de decimales varía: entero en los pagos de Stripe, el valor recibido en los de recepción y 2 decimales en `ReembolsoEfectuado`. No dependas de ello. |
| `moneda` | string | Código de 3 letras (en la práctica `CLP`) |

## Suscripciones y consumidores

El reparto está en `PublicadorHttp.SUSCRIPCIONES`:

| Servicio | Tipos que recibe |
|---|---|
| ms_reservas | `PagoEfectuado` |
| ms_pago | `ReservaCancelada` |
| ms_habitaciones | `ReservaCheckin`, `ReservaCheckout` |
| ms_servicios | `ReservaConfirmada`, `ReservaCancelada`, `ReservaCheckout` |
| ms_notificaciones | Los 7 tipos |

Cada servicio recibe los eventos en `POST /internal/eventos` (su clase `Eventos*Listener`).

Qué hace cada consumidor:

- **ms_reservas**: `PagoEfectuado` confirma la reserva si sigue `PENDIENTE`. A su vez, eso publica `ReservaConfirmada`.
- **ms_pago**: `ReservaCancelada` marca como `REEMBOLSADO` todos los pagos `COMPLETADO` de la reserva y publica un `ReembolsoEfectuado` por cada uno. La devolución real del dinero (en Stripe o en caja) se hace a mano.
- **ms_habitaciones**: `ReservaCheckin` marca la habitación `OCUPADA` y `ReservaCheckout` la marca `DISPONIBLE`. En los dos casos avisa a OTA por HTTP, sin garantía de entrega: si OTA falla, solo queda un aviso en el log y el evento se da por procesado igualmente.
- **ms_servicios**: `ReservaConfirmada` programa el aseo para la fecha de salida. `ReservaCancelada` cancela el aseo programado. `ReservaCheckout` lo deja `PENDIENTE`.
- **ms_notificaciones**: los eventos de reserva guardan el contacto del huésped (email y nombre) y envían el email correspondiente. Los eventos de pago envían el email usando el contacto guardado antes. Por eso, si nunca llegó un evento de reserva con email, el email de pago no se envía (solo queda un aviso en el log). Si el envío por SMTP falla, el correo queda `PENDIENTE` y un job lo reintenta (ver [Configuración](#configuración)).

Flujo típico de una reserva pagada por Stripe:

```
POST /reservas ─► ReservaCreada ─────────────► notificaciones (email "reserva creada")
pago Stripe    ─► PagoEfectuado ──┬──────────► notificaciones (email "pago recibido")
                                  └► reservas ─► ReservaConfirmada ─┬► notificaciones
                                                                    └► servicios (programa aseo)
```

## Garantías

**Publicación: outbox transaccional.** El servicio no llama a los demás directamente al guardar. `Outbox.registrar(...)` inserta el evento en la tabla `outbox_eventos` de su propia base de datos, dentro de la misma transacción que guarda el cambio de negocio. Por eso debe llamarse desde un método `@Transactional`. Si no hay transacción, el evento se guarda igualmente, pero en autocommit y sin atarlo al cambio de negocio, y se registra un aviso en el log. Si la transacción se revierte, el evento no existe. Si se confirma, el evento se entrega aunque el servicio destino esté caído: el relay lo reintenta hasta que vuelva.

**Relay.** `OutboxRelay` revisa la tabla cada 2 s (`staysync.eventos.relay-ms`). En cada pasada envía, por orden de inserción, hasta 50 eventos pendientes. Ningún evento se abandona. Si un envío falla, incrementa `intentos` y guarda `ultimo_error`, y lo que hace después depende del tipo de error:

- **Error general** (un servicio destino caído o inalcanzable, timeout, 404 por una URL o ruta mal configurada, 502/503/504): corta la pasada y **pausa el relay** con espera creciente (2 s, 4 s, 8 s… hasta **1 minuto**). Los eventos no se marcan, así que cuando el servicio vuelve el relay sigue desde el más antiguo y **conserva el orden**. Cada 10 fallos seguidos registra un `ERROR` en el log.
- **El destino no pudo procesar ese evento** (cualquier otro 4xx o 5xx, por ejemplo un 500 porque su manejador lanzó una excepción): aplaza solo ese evento (`proximo_intento`, con la misma espera creciente) y sigue con los demás, para que un evento defectuoso no bloquee al resto.

Un evento con varios destinos se da por entregado cuando todos respondieron 2xx. Si uno falla, el reintento se envía otra vez a todos, y los que ya lo tenían lo descartan como duplicado.

**Orden.** El relay entrega en orden de inserción; solo un evento aplazado queda atrás.

**Entrega al menos una vez.** Un reintento puede llegar a un servicio que ya procesó el evento, y con varias instancias del servicio el relay también puede publicar un evento dos veces. Los consumidores deben ser idempotentes.

**Consumo idempotente.** `ProcesadorEventos.procesar(mensaje, manejadores)`:

1. Lee el evento. Si el mensaje no es un evento válido, lanza una excepción.
2. Si el servicio no tiene manejador para ese tipo, ignora el mensaje sin marcarlo.
3. Valida el `tenantId`. Si no es válido, lanza una excepción.
4. En una transacción, inserta el `eventId` en `eventos_procesados` y ejecuta el manejador con `TenantContext` fijado al hotel del evento. Las consultas del manejador quedan así filtradas por ese hotel.
5. Si el `eventId` ya estaba registrado, ignora el mensaje como duplicado.
6. Si el manejador lanza una excepción, la transacción se revierte y el `eventId` no queda marcado.

En todos los casos de excepción el servicio responde un error y el relay de quien publicó reintenta el evento (no hay DLQ: se reintenta sin abandonarlo, como máximo una vez por minuto).

Además, los manejadores de ms_pago, ms_servicios, ms_reservas y ms_habitaciones están escritos para que repetir un evento no tenga efecto. Por ejemplo, no se reembolsa un pago ya reembolsado ni se duplican tareas de aseo. ms_notificaciones depende solo de `eventos_procesados`: si su transacción falla después de enviar el email, el reintento lo vuelve a enviar.

Las tablas `outbox_eventos`, `eventos_procesados` y `eventos_migraciones` las crea la librería al arrancar (`EsquemaEventos`, con `CREATE TABLE IF NOT EXISTS`) en la base de datos de cada servicio.

## Configuración

| Propiedad | Variable de entorno | Valor por defecto | Efecto |
|---|---|---|---|
| `staysync.eventos.publicar` | `EVENTOS_ENABLED` | `false` | Activa el relay. Con `false`, los eventos se acumulan en el outbox y se publican cuando se active. |
| `staysync.eventos.destinos.<servicio>` | `STAYSYNC_EVENTOS_DESTINOS_<SERVICIO>` | `http://localhost:<puerto>` (8082 habitaciones, 8083 reservas, 8084 servicios, 8085 pagos, 8086 notificaciones) | URL base de cada servicio suscrito. En docker compose, `http://<servicio>:<puerto>`. |
| `staysync.eventos.relay-ms` | — | `2000` | Intervalo del relay, en ms. |
| `notificaciones.reintentos.espera-base` | `MAIL_REINTENTO_ESPERA` | `5m` | Solo ms_notificaciones. Espera antes de reintentar un correo fallido; se duplica en cada fallo (5, 10, 20, 40 min). Al agotar `max_intentos` (5 en los correos nuevos, envío inicial incluido; los creados antes conservan 3) el correo queda `FALLIDO`. |
| `notificaciones.reintentos.revision-ms` | — | `60000` | Solo ms_notificaciones. Cada cuánto busca el job correos para reintentar. |
| `notificaciones.reintentos.caducidad` | — | `24h` | Solo ms_notificaciones. Un correo que lleva más que esto en `PENDIENTE` ya no se envía: queda `FALLIDO` con `error_msg` "Caducado sin enviar". |

Con los valores por defecto (tests, ejecución local sin Docker) el relay está apagado y los eventos esperan en el outbox.

## Entornos

**Local (docker compose).** El ancla `x-eventos` de `docker-compose.yml` activa el relay (`EVENTOS_ENABLED=true`) y da la URL de cada servicio en la red de Docker. Si un servicio arranca antes que otro, sus eventos esperan en el outbox hasta que el destino responda.

**AWS.** No hay nada que crear. En las task definitions de los servicios con eventos hay que definir `EVENTOS_ENABLED=true` y `STAYSYNC_EVENTOS_DESTINOS_<SERVICIO>` con la URL interna de cada servicio (por ejemplo, la del ALB interno; su regla por path debe incluir `/internal/eventos` hacia cada servicio). El CI no las define (`task_definition.py` conserva el `environment` que ya tenga cada task definition).

## Añadir un evento nuevo

1. Declarar la constante en `TiposEvento`.
2. En el servicio que publica, llamar a `outbox.registrar(tipo, tenantId, payload)` dentro de la transacción que guarda el cambio.
3. En cada servicio consumidor, añadir el manejador al mapa `manejadores()` de su listener. El manejador debe ser idempotente.
4. Añadir el tipo a cada servicio consumidor en `PublicadorHttp.SUSCRIPCIONES`, incluido `notificaciones` si debe enviar email.
5. Documentarlo en este fichero.

Para un cambio incompatible en el payload de un tipo existente, incrementar `version`. Como hoy ningún consumidor comprueba `version`, antes hay que hacer que los manejadores distingan las versiones y mantener el soporte de la anterior mientras convivan.

## Limitaciones conocidas

- No hay limpieza de `outbox_eventos` ni de `eventos_procesados`: las tablas crecen indefinidamente.
- Un evento que un destino rechaza siempre (por ejemplo, porque su manejador falla) no bloquea a los demás, pero se reintenta indefinidamente, una vez por minuto. Solo deja rastro en el log (`ultimo_error` y un `ERROR` cada 10 intentos): no hay alarma.
- **Acoplamiento entre servicios.** Es la principal limitación de esta etapa: si un servicio suscrito está caído, quien publica no entrega **ningún** evento (para conservar el orden) hasta que vuelva. Por ejemplo, con ms_notificaciones caído, un pago no confirma la reserva hasta que notificaciones responda. Con SNS + SQS (etapa 2) cada servicio tiene su cola y la caída de uno no frena a los demás.
- `/internal/eventos` no tiene autenticación propia, igual que el resto de las rutas de los servicios: confía en que solo se llega a ellos por la red interna (el BFF y el ALB interno). No debe publicarse en API Gateway.
- **Eventos aparcados.** Al actualizar desde la versión anterior del relay, que abandonaba un evento tras 10 fallos, esos eventos abandonados no se publican solos: podrían tener semanas y aplicar cambios fuera de contexto (por ejemplo, un check-in viejo dejaría ocupada una habitación libre). Quedan con `proximo_intento = 2037-12-31` y un aviso en el log al arrancar. El aparcado se hace una sola vez por base de datos y queda registrado en la tabla `eventos_migraciones`. Para revisarlos: `SELECT * FROM outbox_eventos WHERE publicado_en IS NULL AND proximo_intento >= '2037-01-01'`. Para publicar uno: `UPDATE outbox_eventos SET proximo_intento = NULL WHERE id = ...`. Si no aplica, bórralo.
- ms_notificaciones no relanza los errores SMTP, así que un email fallido no se reintenta por el relay. El job de reintentos lo reenvía. Si la caída de SMTP dura más que la suma de las esperas (~75 min con los valores por defecto), o el correo lleva más de 24 h sin enviarse, queda `FALLIDO` y no hay alarma. Al desplegar esta versión, los correos atascados en `PENDIENTE` de las últimas 24 h se reintentan y los más antiguos pasan a `FALLIDO`.
- Los reembolsos (`ReembolsoEfectuado`) solo cambian el estado del pago: no hay integración con la API de reembolsos de Stripe.
- Si un pago llega cuando la reserva ya está `CANCELADA` (por ejemplo, una sesión de Stripe confirmada después de que la tarea horaria cerrara la reserva vencida), ms_reservas ignora el `PagoEfectuado`. El pago queda `COMPLETADO` sin reembolso automático, porque `ReservaCancelada` se procesó antes de que existiera el pago. Hay que revisarlo a mano.
