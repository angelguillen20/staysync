# StaySync — Documentación Completa del Proyecto

**Sistema de Gestión Hotelera — Arquitectura de Microservicios**  
**Versión:** 2.0.0 | **Fecha:** 2026-10-18

> **Novedades de la versión 2.0.** La plataforma ahora es **multi-hotel** y de **marca blanca**, y los
> servicios se comunican por eventos **SNS + SQS**, que reemplazan a RabbitMQ y a varias llamadas HTTP.
> Resumen en las secciones 2, 14 y 15. Contrato de eventos en [docs/eventos.md](docs/eventos.md).

> **Esta rama es la etapa 1 (`etapa-1-cognito`): solo Cognito, sin SNS ni SQS.** Los eventos son los
> mismos, pero viajan por HTTP directo entre servicios (outbox + `POST /internal/eventos`); no hay
> LocalStack ni colas. Donde este documento habla de SNS, SQS, colas o DLQ, en esta etapa aplica lo
> descrito en [docs/eventos.md](docs/eventos.md). Etapas: `etapa-1-cognito` → `etapa-2-cognito-sns-sqs`
> → `etapa-3-cognito-sns-sqs-kinesis`.

---

## Índice

1. [Visión General](#1-visión-general)
2. [Arquitectura del Sistema](#2-arquitectura-del-sistema)
3. [Stack Tecnológico](#3-stack-tecnológico)
4. [Infraestructura y Puertos](#4-infraestructura-y-puertos)
5. [Microservicio: BFF (API Gateway)](#5-microservicio-bff-api-gateway--puerto-8080)
6. [Microservicio: Usuarios](#6-microservicio-usuarios--puerto-8081)
7. [Microservicio: Habitaciones](#7-microservicio-habitaciones--puerto-8082)
8. [Microservicio: Reservas](#8-microservicio-reservas--puerto-8083)
9. [Microservicio: Servicios](#9-microservicio-servicios--puerto-8084)
10. [Microservicio: Pagos](#10-microservicio-pagos--puerto-8085)
11. [Microservicio: Notificaciones](#11-microservicio-notificaciones--puerto-8086)
12. [Microservicio: OTA](#12-microservicio-ota--puerto-8087)
13. [Frontend React](#13-frontend-react--puerto-3000)
14. [Sistema de Mensajería (SNS + SQS)](#14-sistema-de-mensajería-sns--sqs)
15. [Seguridad y Autenticación JWT](#15-seguridad-y-autenticación-jwt)
16. [Resiliencia y Manejo de Fallos](#16-resiliencia-y-manejo-de-fallos)
17. [Flujos Completos del Sistema](#17-flujos-completos-del-sistema)
18. [Variables de Entorno](#18-variables-de-entorno)
19. [Cómo Levantar el Proyecto](#19-cómo-levantar-el-proyecto)

---

## 1. Visión General

StaySync es un sistema de gestión hotelera completo que permite administrar:

- **Habitaciones** — inventario, tipos, amenidades, disponibilidad y estados
- **Reservas** — ciclo de vida completo: PENDIENTE → CONFIRMADA → CHECKIN → CHECKOUT / CANCELADA
- **Usuarios** — registro, autenticación JWT, roles (ADMIN, RECEPCIONISTA, HUESPED)
- **Servicios adicionales** — spa, lavandería, restaurante; solicitudes por reserva
- **Pagos** — procesamiento directo y via Stripe Checkout
- **Notificaciones** — emails automáticos por eventos (registro, reserva, cambios de estado)
- **OTA** — integración con canales externos de distribución (Booking.com, Airbnb, etc.). *Congelado: no se usa en esta etapa.*
- **Multi-hotel (SaaS)** — una sola plataforma atiende a varios hoteles. Cada hotel ve solo sus datos.
- **Marca blanca** — cada hotel tiene su nombre, logo y colores, y su portal `/login?hotel=<slug>`.

---

## 2. Arquitectura del Sistema

```
 Navegador (React, marca del hotel)
        │  HTTPS
        ▼
 API Gateway ──▶ BFF :8080 ── valida el JWT, saca el hotel (tenantId) y lo reenvía como X-Tenant-Id
                   │  HTTP (órdenes: crear, cancelar, pagar...)
        ┌──────────┼──────────┬───────────┬──────────┬───────────────┐
        ▼          ▼          ▼           ▼          ▼               ▼
   Usuarios   Habitaciones  Reservas   Servicios   Pagos      Notificaciones
    :8081       :8082        :8083       :8084      :8085         :8086
   (hoteles)      ▲         publica ▲   ▲          publica ▲         ▲
                  │            │    │   │            │    │          │
                  │            ▼    │   │            ▼    │          │
                  │      ┌──────────────────────────────────┐        │
                  └──────│  SNS staysync-eventos ──▶ 5 colas SQS (con DLQ) │───────┘
                         └──────────────────────────────────┘
```

### Patrón de comunicación

| Tipo | Se usa para |
|---|---|
| HTTP síncrono (BFF → servicio) | **Órdenes** del usuario que esperan respuesta: crear una reserva, pagar, cancelar. |
| Eventos SNS + SQS | **Avisos** de algo que ya pasó, a los que reaccionan otros servicios: confirmar la reserva tras el pago, correos, aseo, estado de la habitación, reembolsos. |
| Outbox transaccional | Cada servicio guarda el evento en su base de datos, en la misma transacción que el cambio. Un proceso lo publica después en SNS. Así no se pierden ni se inventan avisos. |

### Multi-hotel (tenant)

- Cada usuario pertenece a un hotel (`tenant_id`), que viaja **firmado dentro del JWT**.
- El BFF lo reenvía a los servicios internos como `X-Tenant-Id`. Nunca lo toma de lo que manda el navegador.
- En cada servicio, las entidades del hotel tienen `@TenantId`: **Hibernate filtra todas las consultas por hotel** y asigna el hotel al guardar. Sin hotel en la petición, el servicio responde 400.
- Los catálogos (tipos de habitación, amenidades, categorías, plantillas) son comunes a todos los hoteles.
- Librería compartida: `backend/commons/staysync-tenant`.

---

## 3. Stack Tecnológico

### Backend

| Tecnología | Versión | Uso |
|---|---|---|
| Java | 17 | Lenguaje base |
| Spring Boot | 3.4.1 | Framework principal |
| Spring Data JPA | (Boot) | ORM y acceso a datos |
| Spring Security | (Boot) | Autenticación JWT |
| Spring Cloud AWS | 3.3 | Publicación SNS y consumo SQS (@SqsListener) |
| Lombok | (Boot) | Reducción de boilerplate |
| Resilience4j | 2.2.0 | Circuit breaker en BFF |
| MapStruct | 1.6.3 | Mapeo DTO ↔ Entity |
| Stripe Java SDK | 25.3.0 | Pagos con tarjeta |
| JUnit 5 + Mockito 5 | (Boot) | Testing |
| JaCoCo | 0.8.12 | Cobertura de código |

### Base de datos e infraestructura

| Tecnología | Versión | Uso |
|---|---|---|
| MySQL | 8.0 | Base de datos (1 por servicio) |
| Amazon SNS + SQS | — | Mensajería entre servicios (LocalStack 3.8 en local) |
| Docker | - | Contenedores |
| Nginx | 1.27 | Reverse proxy del frontend |
| Maven | 3.9.6 | Build tool |

### Frontend

| Tecnología | Versión | Uso |
|---|---|---|
| React | 18 | UI framework |
| Vite | - | Build y dev server |
| Bootstrap | 5 | Estilos |
| Axios | - | HTTP client |
| React Router | v6 | Routing SPA |
| Vitest | - | Tests unitarios frontend |

---

## 4. Infraestructura y Puertos

### Puertos de servicios

| Servicio | Puerto | Base de datos | Puerto MySQL |
|---|---|---|---|
| Frontend | 3000 (Nginx) | — | — |
| BFF | 8080 | — (sin DB) | — |
| Usuarios | 8081 | `usuarios_db` | interno |
| Habitaciones | 8082 | `habitaciones_db` | interno |
| Reservas | 8083 | `reservas_db` | interno |
| Servicios | 8084 | `servicios_db` | interno |
| Pagos | 8085 | `pagos_db` | interno |
| Notificaciones | 8086 | `notificaciones_db` | interno |
| OTA | 8087 | `ota_db` | interno |
| LocalStack (SNS + SQS) | 4566, solo red interna | — | — |

> Las bases de datos MySQL **no exponen puerto al host** en producción (solo acceso interno entre contenedores Docker).

### Healthchecks

Todos los servicios Java exponen:
```
GET /actuator/health → {"status": "UP"}
```

### Docker

```bash
# Levantar todo el stack local (compila desde fuente)
docker compose up -d
```

Producción se despliega en ECS Fargate desde GitHub Actions en cada push a `master` (ver `DOCKER.md`).

---

## 5. Microservicio: BFF (API Gateway) — Puerto 8080

El BFF (Backend For Frontend) es el único punto de entrada para el frontend. Valida el JWT, reenvía el hotel (`X-Tenant-Id`) a los servicios internos y agrega datos de varios servicios. Ya no publica eventos de negocio: los publica cada servicio desde su outbox.

### Responsabilidades

1. **Validación JWT** — verifica el token antes de reenviar al microservicio destino
2. **Proxy** — reenvía peticiones a los microservicios con el header `Authorization`
3. **Agregación** — combina datos de varios servicios en una sola respuesta (dashboard)
4. **Circuit Breaker** — si un microservicio falla, retorna fallback en lugar de error
5. **Hotel por petición** — saca el `tenantId` del JWT (o del portal `X-Hotel` en rutas públicas) y lo reenvía a los servicios

### Endpoints

#### Auth (`/bff/auth`)

| Método | Ruta | Descripción | Body |
|---|---|---|---|
| POST | `/bff/auth/login` | Proxy → usuarios-service login | `{email, password}` |
| POST | `/bff/auth/registro` | Proxy → usuarios-service registro + publica `usuario.registro` | `{nombre, apellido, email, password, rol}` |
| POST | `/bff/auth/refresh` | Renueva access token | `{refreshToken}` |
| POST | `/bff/auth/logout` | Invalida refresh token | Header: `Authorization: Bearer <token>` |

#### Habitaciones (`/bff/habitaciones`)

| Método | Ruta | Descripción | Roles |
|---|---|---|---|
| GET | `/bff/habitaciones` | Lista todas las habitaciones | ADMIN, RECEPCIONISTA |
| GET | `/bff/habitaciones/disponibles` | Filtra por `capacidad`, `amenidad`, `sort=precio_asc\|precio_desc` | Público |
| GET | `/bff/habitaciones/{id}` | Detalle de habitación | Autenticado |
| POST | `/bff/habitaciones` | Crear habitación | ADMIN |
| PATCH | `/bff/habitaciones/{id}/estado` | Cambiar estado | ADMIN, RECEPCIONISTA |

#### Reservas (`/bff/reservas`)

| Método | Ruta | Descripción | Roles |
|---|---|---|---|
| GET | `/bff/reservas` | Lista todas con paginación | ADMIN, RECEPCIONISTA |
| GET | `/bff/reservas/hoy` | Reservas del día (checkin + checkout pendientes) | ADMIN, RECEPCIONISTA |
| GET | `/bff/reservas/{id}/detalle` | Reserva enriquecida con datos de habitación | Autenticado |
| POST | `/bff/reservas` | Crear reserva + publica `reserva.creada` | Autenticado |
| PATCH | `/bff/reservas/{id}/estado` | Cambiar estado + publica `reserva.estado` | ADMIN, RECEPCIONISTA |
| PATCH | `/bff/reservas/{id}/cancelar` | Cancelar | Autenticado |

#### Dashboard (`/bff/dashboard`)

| Método | Ruta | Descripción |
|---|---|---|
| GET | `/bff/dashboard` | Agrega stats de reservas y habitaciones para panel de recepción |

**Respuesta del dashboard:**
```json
{
  "reservasStats": {
    "total": 42,
    "pendientes": 5,
    "confirmadas": 20,
    "enCheckin": 12,
    "canceladas": 5
  },
  "habitacionesStats": {
    "totalHabitaciones": 30,
    "disponibles": 15,
    "ocupadas": 12,
    "enMantenimiento": 3
  },
  "ultimasReservas": [ ... ]
}
```

#### Otros endpoints BFF

| Prefijo | Descripción |
|---|---|
| `/bff/usuarios` | CRUD de usuarios (proxy a usuarios-service) |
| `/bff/servicios` | CRUD de servicios y solicitudes (proxy a servicios-service) |
| `/bff/pagos` | Procesamiento de pagos + Stripe (proxy a pagos-service) |

#### Operación del hotel y plataforma

| Método y ruta | Quién | Qué hace |
|---|---|---|
| `GET /bff/reservas/{id}/cuenta` | Personal o el huésped dueño | Estadía + consumos − pagos = saldo |
| `POST /bff/reservas/{id}/cuenta/pago` | Personal | Cobra el saldo (`{ metodoPago }`). `PATCH .../estado` con CHECKOUT responde 409 si hay saldo |
| `PATCH /bff/reservas/{id}/modificar` | Personal | Fechas y/o habitación de una PENDIENTE o CONFIRMADA; recalcula el precio |
| `GET /bff/reservas/rango?desde&hasta` | Personal | Calendario de ocupación y reportes |
| `POST /bff/usuarios/huespedes` | Personal | Huésped sin cuenta (walk-in); devuelve una contraseña temporal |
| `GET /bff/servicios/catalogo` y `/categorias`, `POST /bff/servicios`, `PUT /bff/servicios/{id}` | ADMIN | Catálogo de servicios del hotel |
| `POST/DELETE /bff/habitaciones/{id}/imagenes` | ADMIN | Fotos de la habitación (la primera es la portada) |
| `POST /bff/media` (multipart) | ADMIN | Sube una foto a `media/<hotel>/` del bucket del frontend; valida tipo por bytes y 5 MB |
| `GET /bff/habitaciones`, `/bff/reservas`, `/bff/reservas/rango` con `?hotel=todos\|<tenantId>` | SUPER_ADMIN | Vista de plataforma de otros hoteles (solo lectura), cada fila con `hotelNombre` |
| `PUT /bff/hoteles/{tenantId}/marca` | ADMIN (su hotel) o SUPER_ADMIN (cualquiera) | Nombre, logo y colores |

La vista de plataforma cambia el `X-Tenant-Id` con `HotelVista`, solo dentro de código que ya verificó el rol SUPER_ADMIN (`PlataformaService`). Las rutas nuevas de API Gateway apuntan a la integración del ALB (`gu10z3e`); el ALB no cambia porque los paths caen bajo los prefijos existentes.

### Clientes HTTP (RestTemplate con Circuit Breaker)

```
UsuariosClient    → http://localhost:8081
HabitacionesClient → http://localhost:8082
ReservasClient    → http://localhost:8083
ServiciosClient   → http://localhost:8084
PagosClient       → http://localhost:8085
```

### Eventos

Ver la [sección 14](#14-sistema-de-mensajería-sns--sqs) y [docs/eventos.md](docs/eventos.md).

---

## 6. Microservicio: Usuarios — Puerto 8081

Gestión completa de cuentas de usuario, autenticación JWT y refresh tokens.

### Modelos de datos

#### `Usuario` (tabla: `usuarios`)

| Campo | Tipo | Descripción |
|---|---|---|
| id | BIGINT PK | Auto-incremento |
| nombre | VARCHAR(100) | Nombre |
| apellido | VARCHAR(100) | Apellido |
| email | VARCHAR(150) UNIQUE | Email (login) |
| passwordHash | VARCHAR(255) | BCrypt hash |
| telefono | VARCHAR(20) | Opcional |
| rol | ENUM | `ADMIN`, `RECEPCIONISTA`, `HUESPED` |
| activo | BOOLEAN | Soft delete |
| createdAt / updatedAt | DATETIME | Auditoría |

#### `RefreshToken` (tabla: `refresh_tokens`)

| Campo | Tipo | Descripción |
|---|---|---|
| id | BIGINT PK | Auto-incremento |
| usuario_id | BIGINT FK | → usuarios.id |
| token | VARCHAR(255) UNIQUE | UUID generado |
| expiraEn | DATETIME | 7 días desde creación |
| createdAt | DATETIME | Auditoría |

### Endpoints

#### Auth (`/api/v1/auth`) — Público

| Método | Ruta | Body | Respuesta |
|---|---|---|---|
| POST | `/api/v1/auth/registro` | `RegistroRequest` | `UsuarioResponse` (201) |
| POST | `/api/v1/auth/login` | `LoginRequest` | `AuthResponse` (200) |
| POST | `/api/v1/auth/refresh` | `{refreshToken}` | `AuthResponse` (200) |
| POST | `/api/v1/auth/logout` | `{refreshToken}` | (204) |

**`RegistroRequest`:**
```json
{
  "nombre": "Juan",
  "apellido": "García",
  "email": "juan@hotel.com",
  "password": "MiPass@123",
  "rol": "HUESPED"
}
```

**`AuthResponse`:**
```json
{
  "accessToken": "eyJhbGciOiJIUzI1NiJ9...",
  "refreshToken": "550e8400-e29b-41d4-a716-...",
  "email": "juan@hotel.com",
  "rol": "HUESPED",
  "expiresIn": 86400000
}
```

#### Usuarios (`/api/v1/usuarios`) — Protegido

| Método | Ruta | Descripción | Rol mínimo |
|---|---|---|---|
| GET | `/api/v1/usuarios` | Lista paginada | ADMIN |
| GET | `/api/v1/usuarios/huespedes` | Solo huéspedes | RECEPCIONISTA |
| GET | `/api/v1/usuarios/buscar?q=...&rol=...` | Búsqueda | RECEPCIONISTA |
| GET | `/api/v1/usuarios/{id}` | Por ID | RECEPCIONISTA |
| GET | `/api/v1/usuarios/perfil` | Perfil propio | HUESPED |
| PUT | `/api/v1/usuarios/{id}` | Actualizar cualquier usuario | ADMIN |
| PUT | `/api/v1/usuarios/perfil` | Actualizar perfil propio | HUESPED |
| DELETE | `/api/v1/usuarios/{id}` | Desactivar (soft delete) | ADMIN |

### Seguridad

- Contraseñas hasheadas con **BCrypt**
- Access token válido **24 horas** (`${jwt.expiration-ms}`)
- Refresh token válido **7 días** (almacenado en BD)
- Endpoints `/api/v1/auth/**` son **públicos**; todo lo demás requiere JWT

---

## 7. Microservicio: Habitaciones — Puerto 8082

Inventario completo de habitaciones del hotel con tipos, amenidades y estados.

### Modelos de datos

#### `Habitacion` (tabla: `habitaciones`)

| Campo | Tipo | Descripción |
|---|---|---|
| id | BIGINT PK | Auto-incremento |
| numero | VARCHAR(10) UNIQUE | Número de habitación (ej: "101", "302A") |
| piso | INTEGER | Piso del edificio |
| tipo_id | BIGINT FK | → tipos_habitacion.id |
| estado | ENUM | `DISPONIBLE`, `OCUPADA`, `EN_LIMPIEZA`, `MANTENIMIENTO`, `FUERA_DE_SERVICIO` |
| descripcion | TEXT | Descripción detallada |
| precioPorNoche | DECIMAL(10,2) | Precio base por noche |
| activa | BOOLEAN | Soft delete |
| amenidades | Many-to-Many | → amenidades (tabla: habitacion_amenidades) |
| imagenes | One-to-Many | → imagenes_habitacion |
| createdAt / updatedAt | DATETIME | Auditoría |

#### `TipoHabitacion` (tabla: `tipos_habitacion`)

| Campo | Tipo | Descripción |
|---|---|---|
| id | BIGINT PK | Auto-incremento |
| nombre | VARCHAR(100) UNIQUE | ej: "Suite", "Doble", "Individual" |
| descripcion | TEXT | Descripción |
| capacidad | INTEGER | Máximo de huéspedes |
| precioBase | DECIMAL(10,2) | Precio base del tipo |
| activo | BOOLEAN | Disponible para asignar |

#### `Amenidad` (tabla: `amenidades`)

| Campo | Tipo | Descripción |
|---|---|---|
| id | BIGINT PK | Auto-incremento |
| nombre | VARCHAR(100) UNIQUE | ej: "WiFi", "TV", "Jacuzzi" |
| descripcion | TEXT | Descripción |
| icono | VARCHAR(50) | Clase de icono Bootstrap/Font Awesome |

### Endpoints (`/api/v1/habitaciones`)

| Método | Ruta | Descripción | Rol |
|---|---|---|---|
| GET | `/` | Lista todas las activas | RECEPCIONISTA |
| GET | `/disponibles?capacidad=2&amenidad=WiFi&sort=precio_asc` | Filtra disponibles | Público |
| GET | `/{id}` | Detalle por ID | Autenticado |
| GET | `/numero/{numero}` | Detalle por número | Autenticado |
| POST | `/` | Crear habitación | ADMIN |
| PATCH | `/{id}/estado` | Cambiar estado | ADMIN, RECEPCIONISTA |
| DELETE | `/{id}` | Desactivar (soft delete) | ADMIN |

**Parámetros de `buscarDisponibles`:**
- `capacidad` — mínimo de personas requerido (filtra por `tipoHabitacion.capacidad >= valor`)
- `amenidad` — nombre de amenidad requerida (ej: "WiFi")
- `sort` — `precio_asc`, `precio_desc`, `numero_asc` (default)

### Eventos

Ver la [sección 14](#14-sistema-de-mensajería-sns--sqs) y [docs/eventos.md](docs/eventos.md).

---

## 8. Microservicio: Reservas — Puerto 8083

Gestión del ciclo de vida completo de una reserva hotelera.

### Modelos de datos

#### `Reserva` (tabla: `reservas`)

| Campo | Tipo | Descripción |
|---|---|---|
| id | BIGINT PK | Auto-incremento |
| codigo | VARCHAR(20) UNIQUE | Generado: `RES-XXXXXXXX` (8 chars alfanuméricos) |
| usuario_id | BIGINT | Usuario propietario de la reserva |
| habitacion_id | BIGINT | Habitación reservada |
| fechaEntrada | DATE | Día de check-in |
| fechaSalida | DATE | Día de check-out |
| numHuespedes | INTEGER | Total de personas |
| estado | ENUM | `PENDIENTE`, `CONFIRMADA`, `CHECKIN`, `CHECKOUT`, `CANCELADA`, `NO_SHOW` |
| fuente | ENUM | `DIRECTO`, `OTA`, `TELEFONO`, `WEB` |
| precioTotal | DECIMAL(10,2) | Calculado: `precioPorNoche × noches` |
| notas | TEXT | Notas internas |
| createdAt / updatedAt | DATETIME | Auditoría |

#### `HuespedAdicional` (tabla: `huespedes_adicionales`)

| Campo | Tipo | Descripción |
|---|---|---|
| id | BIGINT PK | Auto-incremento |
| reserva_id | BIGINT FK | → reservas.id |
| nombre | VARCHAR(100) | Nombre |
| apellido | VARCHAR(100) | Apellido |
| documento | VARCHAR(50) | DNI / Pasaporte |

### Máquina de estados de una reserva

```
                      PENDIENTE ──── sin pago 24 h / llegada pasada ──┐
                     /         \                                       │
           pago ok /             \ cancelar (> 24h)                    ▼
                  ▼               ▼                                CANCELADA
            CONFIRMADA        CANCELADA
           /          \
  check-in/            \ no llegó (12:00 del día siguiente)
 (desde el día          ▼
  de llegada)         NO_SHOW
          ▼
        CHECKIN
          |
  checkout|
          ▼
        CHECKOUT
```

**Reglas de negocio:**

| Regla | Dónde |
|---|---|
| La fecha de entrada no puede ser pasada **según el día del hotel** (America/Santiago), no el del servidor (UTC). | `ReservaService.crear` |
| El precio sale siempre de habitaciones-service. Si no responde, la reserva se rechaza (503) en vez de cobrar un precio inventado. | `ReservaService.crear` |
| Una reserva PENDIENTE ya bloquea sus noches; si no se paga en **24 h** (o llega su fecha sin pagar) se cancela y las libera. | `cerrarReservasVencidas` |
| El check-in lo hace recepción cuando llega el huésped, y solo **desde el día de llegada**. | `ReservaService.cambiarEstado` |
| Si el huésped confirmado no llega, a las **12:00 del día siguiente** pasa a `NO_SHOW` y se liberan las noches. No se reembolsa. | `cerrarReservasVencidas` |
| Solo se puede cancelar con **más de 24 horas** de anticipación al check-in (15:00). Si no, `CancelacionRestringidaException` (HTTP 422). | `ReservaService.cancelar` |
| El monto de un pago es siempre el `precioTotal` de la reserva y solo se cobra una reserva PENDIENTE (lo fija el BFF). | `AccesoHuesped.reservaPorPagar` |

**Transiciones inválidas** lanzan `TransicionEstadoInvalidaException` (HTTP 400). Ejemplo: CHECKOUT → CHECKIN.

### Endpoints (`/api/v1/reservas`)

| Método | Ruta | Descripción | Rol |
|---|---|---|---|
| POST | `/` | Crear reserva | Autenticado |
| GET | `/` | Lista paginada | RECEPCIONISTA |
| GET | `/hoy` | Reservas del día actual | RECEPCIONISTA |
| GET | `/{id}` | Por ID | Autenticado |
| GET | `/codigo/{codigo}` | Por código | Autenticado |
| GET | `/usuario/{usuarioId}` | Por usuario (paginado) | Autenticado |
| GET | `/habitacion/{habitacionId}/conflictos` | Verificar disponibilidad | Autenticado |
| PATCH | `/{id}/estado` | Cambiar estado | RECEPCIONISTA |
| PATCH | `/{id}/cancelar` | Cancelar reserva | Autenticado |

**Body de `CrearReservaRequest`:**
```json
{
  "usuarioId": 1,
  "habitacionId": 5,
  "fechaEntrada": "2026-12-01",
  "fechaSalida": "2026-12-05",
  "numHuespedes": 2,
  "fuente": "DIRECTO",
  "notas": "Solicitan cuna para bebé",
  "huespedesAdicionales": [
    {"nombre": "María", "apellido": "López", "documento": "12345678"}
  ]
}
```

**Respuesta `GET /hoy`:**
```json
{
  "fecha": "2026-12-01",
  "pendientesCheckin": [
    { ...ReservaResponse CONFIRMADA con fechaEntrada <= hoy (llegadas de hoy y atrasadas)... }
  ],
  "pendientesCheckout": [
    { ...ReservaResponse con estado CHECKIN... }
  ]
}
```

### Scheduler (tareas automáticas)

`cerrarReservasVencidas()` — cada hora y al arrancar, en modo sistema (todos los hoteles):

- `CONFIRMADA` cuyo huésped no llegó → `NO_SHOW` (libera noches, sin evento: Pagos no reembolsa).
- `PENDIENTE` sin pagar tras 24 h, o con la llegada ya pasada → `CANCELADA` (libera noches y publica `ReservaCancelada`).

Ya **no** hay check-in automático: antes el cron de medianoche pasaba a `CHECKIN` todas las confirmadas del día, así que la lista de llegadas de recepción siempre estaba vacía y un huésped que no venía figuraba alojado.

### Llamadas HTTP externas

```
GET http://habitaciones:8082/api/v1/habitaciones/{id}
  → obtener precioPorNoche y capacidad para validación y cálculo de precioTotal
```

### Eventos

Ver la [sección 14](#14-sistema-de-mensajería-sns--sqs) y [docs/eventos.md](docs/eventos.md).

---

## 9. Microservicio: Servicios — Puerto 8084

Catálogo de servicios adicionales del hotel (spa, lavandería, etc.) y gestión de solicitudes.

### Modelos de datos

#### `Servicio` (tabla: `servicios`)

| Campo | Tipo | Descripción |
|---|---|---|
| id | BIGINT PK | Auto-incremento |
| nombre | VARCHAR(100) | ej: "Masaje 60min", "Lavandería Express" |
| descripcion | TEXT | Detalle del servicio |
| precio | DECIMAL(10,2) | Precio unitario |
| categoria_id | BIGINT FK | → categorias_servicio.id |
| disponible | BOOLEAN | Si está activo actualmente |
| requiereReserva | BOOLEAN | Si necesita estar hospedado |
| createdAt / updatedAt | DATETIME | Auditoría |

#### `SolicitudServicio` (tabla: `solicitudes_servicio`)

| Campo | Tipo | Descripción |
|---|---|---|
| id | BIGINT PK | Auto-incremento |
| reserva_id | BIGINT | Reserva asociada |
| usuario_id | BIGINT | Usuario que solicita |
| servicio_id | BIGINT FK | → servicios.id |
| cantidad | INTEGER | Unidades solicitadas |
| fechaServicio | DATE | Fecha deseada |
| estado | ENUM | `PENDIENTE`, `EN_PROCESO`, `COMPLETADO`, `CANCELADO` |
| precioTotal | DECIMAL | `cantidad × servicio.precio` |
| notas | TEXT | Instrucciones especiales |

### Endpoints (`/api/v1`)

| Método | Ruta | Descripción | Rol |
|---|---|---|---|
| GET | `/servicios` | Lista servicios disponibles | Público |
| GET | `/servicios/{id}` | Detalle de servicio | Autenticado |
| GET | `/solicitudes` | Todas las solicitudes | RECEPCIONISTA |
| GET | `/solicitudes/reserva/{reservaId}` | Por reserva | Autenticado |
| GET | `/solicitudes/usuario/{usuarioId}` | Por usuario | Autenticado |
| POST | `/solicitudes` | Crear solicitud | HUESPED |
| PATCH | `/solicitudes/{id}/estado` | Actualizar estado | RECEPCIONISTA |

---

## 10. Microservicio: Pagos — Puerto 8085

Procesamiento de pagos con soporte para pagos directos y checkout via Stripe.

### Modelo de datos

#### `Pago` (tabla: `pagos`)

| Campo | Tipo | Descripción |
|---|---|---|
| id | BIGINT PK | Auto-incremento |
| referencia | VARCHAR(50) UNIQUE | Generada: `PAY-XXXXXXXX` o `STRIPE-XXXXXXXXXX` |
| reserva_id | BIGINT | Reserva asociada |
| usuario_id | BIGINT | Usuario que paga |
| monto | DECIMAL(10,2) | Monto pagado |
| moneda | VARCHAR(3) | `CLP` por defecto |
| metodoPago | ENUM | `TARJETA_CREDITO`, `TARJETA_DEBITO`, `TRANSFERENCIA`, `EFECTIVO`, `PAYPAL`, `MERCADO_PAGO`, `STRIPE` |
| estado | ENUM | `PENDIENTE`, `PROCESANDO`, `COMPLETADO`, `FALLIDO`, `REEMBOLSADO`, `PARCIALMENTE_REEMBOLSADO` |
| gatewayId | VARCHAR(255) | ID en Stripe (ej: `cs_test_ABC123`) |
| gatewayRespuesta | JSON | Respuesta completa del gateway |
| descripcion | TEXT | Descripción legible |
| createdAt / updatedAt | DATETIME | Auditoría |

### Endpoints de pagos directos (`/api/v1/pagos`)

| Método | Ruta | Descripción |
|---|---|---|
| POST | `/` | Registrar pago recibido en recepción (efectivo, transferencia, POS): queda `COMPLETADO` y confirma la reserva. En el BFF solo ADMIN/RECEPCIONISTA |
| GET | `/{id}` | Por ID |
| GET | `/referencia/{referencia}` | Por referencia |
| GET | `/reserva/{reservaId}` | Lista por reserva |
| POST | `/{pagoId}/reembolso` | Solicitar reembolso |

### Endpoints de Stripe (`/api/pagos/stripe`)

| Método | Ruta | Descripción |
|---|---|---|
| POST | `/checkout` | Crear sesión de pago en Stripe → retorna `checkoutUrl` |
| POST | `/confirmar` | Confirmar pago tras redirect de Stripe |

**Flujo Stripe Checkout:**
1. Frontend llama `POST /bff/pagos/stripe/checkout` (con sesión) → el BFF fija el monto con el `precioTotal` de la reserva PENDIENTE del huésped → recibe `{checkoutUrl, sessionId}`
2. Frontend redirige al usuario a `checkoutUrl` (página de pago de Stripe)
3. Stripe redirige al usuario a `successUrl` o `cancelUrl`
4. Frontend llama `POST /api/pagos/stripe/confirmar` con `{sessionId}` → registra el pago

**Idempotencia:** Si se llama a `/confirmar` con el mismo `sessionId` dos veces, retorna el pago existente sin crear duplicado (`existsByGatewayId`).

### Arquitectura de Stripe

```
StripeService
  ├── StripeGateway (interface)
  │    ├── createSession(params) → Session
  │    └── retrieveSession(sessionId) → Session
  └── StripeGatewayImpl (implementación real que llama al SDK)
       ├── Session.create(params)   ← Stripe SDK static call
       └── Session.retrieve(id)     ← Stripe SDK static call
```

> `StripeGateway` es una interfaz que separa la lógica de negocio de las llamadas estáticas del SDK, permitiendo tests sin `MockedStatic`.

### Eventos

Ver la [sección 14](#14-sistema-de-mensajería-sns--sqs) y [docs/eventos.md](docs/eventos.md).

---

## 11. Microservicio: Notificaciones — Puerto 8086

Servicio dirigido por eventos. Consume la cola `notificaciones-q` (SNS + SQS) y envía un correo por cada evento de reserva o pago. Guarda una copia del contacto de cada reserva (`contactos_reserva`) para saber a quién escribir en los eventos de pago.

### Modelos de datos

#### `Notificacion` (tabla: `notificaciones`)

| Campo | Tipo | Descripción |
|---|---|---|
| id | BIGINT PK | Auto-incremento |
| plantilla_id | BIGINT FK | → plantillas_notificacion.id |
| usuario_id | BIGINT | Usuario destinatario |
| canal | ENUM | `EMAIL`, `SMS`, `PUSH` |
| destinatario | VARCHAR(255) | Email / teléfono |
| asunto | VARCHAR(255) | Asunto del email |
| cuerpo | LONGTEXT | HTML renderizado con variables |
| estado | ENUM | `PENDIENTE`, `ENVIADO`, `FALLIDO`, `CANCELADO` |
| intentos | INTEGER | Contador de intentos (máx 3) |
| maxIntentos | INTEGER | Default: 3 |
| errorMsg | TEXT | Mensaje del error SMTP |
| enviadoEn | DATETIME | Timestamp de envío exitoso |
| createdAt / updatedAt | DATETIME | Auditoría |

#### `PlantillaNotificacion` (tabla: `plantillas_notificacion`)

| Campo | Tipo | Descripción |
|---|---|---|
| id | BIGINT PK | Auto-incremento |
| codigo | VARCHAR(50) UNIQUE | Identificador: `USUARIO_REGISTRO`, `RESERVA_CREADA`, `RESERVA_ESTADO` |
| nombre | VARCHAR(100) | Nombre descriptivo |
| canal | ENUM | Canal para esta plantilla |
| asunto | VARCHAR(255) | Asunto con variables: `Reserva {{codigo}} confirmada` |
| cuerpo | LONGTEXT | HTML con variables: `{{nombre}}`, `{{codigo}}`, etc. |
| activa | BOOLEAN | Si está activa |

### Eventos

Ver la [sección 14](#14-sistema-de-mensajería-sns--sqs) y [docs/eventos.md](docs/eventos.md).

---

## 12. Microservicio: OTA — Puerto 8087

Integración con canales externos de distribución (Online Travel Agencies).

### Modelos de datos

#### `CanalOta` (tabla: `canales_ota`)

| Campo | Tipo | Descripción |
|---|---|---|
| id | BIGINT PK | Auto-incremento |
| nombre | VARCHAR(100) UNIQUE | ej: "Booking.com", "Airbnb" |
| codigo | VARCHAR(20) UNIQUE | ej: `BOOKING`, `AIRBNB` |
| apiUrl | VARCHAR(255) | URL de la API del canal |
| activo | BOOLEAN | Si el canal está activo |
| comision | DECIMAL(5,2) | % de comisión del canal |

#### `ReservaOta` (tabla: `reservas_ota`)

| Campo | Tipo | Descripción |
|---|---|---|
| id | BIGINT PK | Auto-incremento |
| canal_id | BIGINT FK | → canales_ota.id |
| reserva_id_local | BIGINT | ID en StaySync |
| reserva_id_ext | VARCHAR(100) UNIQUE | ID en el canal externo |
| estado_ext | VARCHAR(50) | Estado en el sistema externo |
| payloadEntrada | JSON | Payload recibido del canal |
| payloadSalida | JSON | Payload enviado al canal |
| sincronizada | BOOLEAN | Si ya fue procesada |
| errorMsg | TEXT | Error de sincronización |

### Endpoints (`/api/v1`)

| Método | Ruta | Descripción |
|---|---|---|
| GET | `/canales` | Lista canales OTA activos |
| GET | `/canales/{id}` | Detalle de canal |
| GET | `/sincronizacion/pendientes` | Reservas OTA pendientes de sincronizar |
| POST | `/webhooks/{codigoCanal}` | Webhook receptor de reservas externas |

### Eventos

Ver la [sección 14](#14-sistema-de-mensajería-sns--sqs) y [docs/eventos.md](docs/eventos.md).

---

## 13. Frontend React — Puerto 3000

### Tech stack

- **React 18** — componentes funcionales con hooks
- **Vite** — dev server rápido, build optimizado
- **Bootstrap 5** — estilos responsive
- **Axios** — HTTP client con interceptors para JWT
- **React Router v6** — navegación SPA

### Variables de entorno (`.env`)

```bash
VITE_BFF_URL=http://localhost:8080/bff
VITE_PAGOS_URL=http://localhost:8085
VITE_MP_PUBLIC_KEY=TEST-xxxxxxxx-xxxx-xxxx-xxxx-xxxxxxxxxxxx  # Mercado Pago (si aplica)
```

### Scripts

```bash
npm run dev      # Servidor de desarrollo (hot reload)
npm run build    # Build de producción → /dist
npm run test     # Tests unitarios con Vitest
npm run coverage # Reporte de cobertura
```

### Build y producción

El build de producción (`/dist`) se sirve via **Nginx 1.27** con:
- Compresión gzip para JS/CSS/imágenes
- Cache HTTP de 1 año para assets estáticos
- SPA fallback: cualquier ruta desconocida → `index.html`
- Health check en `/health`

---

## 14. Sistema de Mensajería (SNS + SQS)

RabbitMQ fue reemplazado por **Amazon SNS + SQS**. En local se usa **LocalStack**, que levanta `docker compose` junto con el resto.

| Pieza | Nombre |
|---|---|
| Topic SNS | `staysync-eventos` |
| Colas SQS | `notificaciones-q`, `reservas-q`, `habitaciones-q`, `servicios-q`, `pagos-q` |
| DLQ | `<servicio>-dlq`. Recibe un mensaje después de 3 intentos fallidos. |
| Creación | `scripts/mensajeria/crear-mensajeria.sh`. Es el mismo script para LocalStack y para AWS. |

| Evento | Publica | Lo consumen |
|---|---|---|
| `ReservaCreada` | Reservas | Notificaciones |
| `ReservaConfirmada` | Reservas | Notificaciones, Servicios (programa el aseo) |
| `ReservaCancelada` | Reservas | Notificaciones, Servicios (cancela el aseo), Pagos (reembolso) |
| `ReservaCheckin` | Reservas | Notificaciones, Habitaciones (OCUPADA) |
| `ReservaCheckout` | Reservas | Notificaciones, Habitaciones (DISPONIBLE), Servicios (aseo pendiente) |
| `PagoEfectuado` | Pagos | Reservas (confirma), Notificaciones (recibo) |
| `ReembolsoEfectuado` | Pagos | Notificaciones |

Garantías:
- **Nada se pierde.** Un evento se publica si y solo si su cambio se guardó (outbox).
- **Duplicados sin efecto.** Cada consumidor ignora los `eventId` ya procesados.
- **Siempre con el hotel correcto.** El consumidor procesa cada evento con el hotel que trae el propio evento.

Sobre del evento, payloads y operación: **[docs/eventos.md](docs/eventos.md)**.

---

## 15. Seguridad y Autenticación JWT

### Flujo de autenticación

```
1. POST /bff/auth/login {email, password}
   → BFF → usuarios-service → verifica BCrypt → genera JWT + RefreshToken
   ← {accessToken, refreshToken, expiresIn}

2. Todas las llamadas subsecuentes:
   Header: Authorization: Bearer <accessToken>
   → BFF valida JWT (firma + expiración + rol)
   → BFF reenvía Authorization al microservicio destino

3. POST /bff/auth/refresh {refreshToken}
   → Valida refresh token en BD → genera nuevo accessToken
   ← {accessToken, expiresIn}

4. POST /bff/auth/logout {refreshToken}
   → Elimina refresh token de BD
   ← 204 No Content
```

### Estructura del JWT

```json
Header: {"alg": "HS256", "typ": "JWT"}

Payload:
{
  "sub": "juan@hotel.com",        // email del usuario
  "rol": "HUESPED",               // rol para autorización
  "iat": 1717200000,              // issued at
  "exp": 1717286400               // expira (+ 24h)
}

Signature: HMAC-SHA256(base64Header + "." + base64Payload, JWT_SECRET)
```

### Endpoints públicos (sin JWT)

```
POST /api/v1/auth/login
POST /api/v1/auth/registro
POST /api/v1/auth/refresh
GET  /actuator/health
```

### Roles y permisos

| Operación | HUESPED | RECEPCIONISTA | ADMIN | SUPER_ADMIN |
|---|---|---|---|---|
| Ver perfil propio | ✅ | ✅ | ✅ | ✅ |
| Ver otras reservas (de su hotel) | ❌ | ✅ | ✅ | ✅ |
| Crear reserva | ✅ | ✅ | ✅ | ✅ |
| Cambiar estado reserva | ❌ | ✅ | ✅ | ✅ |
| Gestionar habitaciones | ❌ | PATCH estado | ✅ CRUD | ✅ CRUD |
| Gestionar usuarios | ❌ | Ver | ✅ de su hotel | ✅ de todos los hoteles |
| Editar la marca del hotel | ❌ | ❌ | ✅ la suya | ✅ cualquiera |
| Mover personal entre hoteles | ❌ | ❌ | ❌ | ✅ |
| Dashboard | ❌ | ✅ | ✅ | ✅ |

- **SUPER_ADMIN** es el operador de la plataforma (StaySync) y hereda todos los permisos de ADMIN.
- Un ADMIN **no puede** dar el rol SUPER_ADMIN ni modificar la cuenta de un SUPER_ADMIN.
- Un usuario de otro hotel responde **404**, para no revelar que existe.
- El **registro público** siempre crea un HUESPED, en el hotel del portal (`hotelSlug`).
- Cambiar el rol o el hotel de alguien **cierra sus sesiones**. El access token dura 15 minutos y el frontend lo renueva solo.
- El JWT incluye los claims `rol`, `userId` y **`tenantId`**.

---

## 16. Resiliencia y Manejo de Fallos

### Circuit Breaker (Resilience4j en BFF)

Configurado en todos los `*Client` del BFF:

```yaml
resilience4j.circuitbreaker:
  instances:
    habitaciones-cb:
      slidingWindowSize: 10
      failureRateThreshold: 50        # % de fallos para abrir el circuito
      waitDurationInOpenState: 10s    # Tiempo en estado abierto
      slowCallDurationThreshold: 3s   # Llamada lenta
      permittedNumberOfCallsInHalfOpenState: 3
```

Cuando el circuito está abierto, se ejecuta el **fallback**:
```java
// Ejemplo: si habitaciones-service no responde
public HabitacionResponse fallbackObtenerHabitacion(Long id, Throwable t) {
    return HabitacionResponse.builder().id(id).error("Servicio temporalmente no disponible").build();
}
```

### Manejo de excepciones en microservicios

Cada servicio tiene un `@ControllerAdvice` que mapea excepciones a códigos HTTP:

| Excepción | HTTP | Descripción |
|---|---|---|
| `ReservaNotFoundException` | 404 | Recurso no encontrado |
| `HabitacionNoDisponibleException` | 409 | Conflicto de fechas |
| `CancelacionRestringidaException` | 422 | Regla de negocio violada |
| `TransicionEstadoInvalidaException` | 400 | Estado inválido |
| `PagoFallidoException` | 400 | Error en pago |
| `EmailDuplicadoException` | 409 | Email ya registrado |
| `MethodArgumentNotValidException` | 400 | Bean Validation fallida |
| `BadCredentialsException` | 401 | Credenciales incorrectas |

**Formato de error estándar:**
```json
{
  "status": 409,
  "message": "La habitación 5 no está disponible para las fechas seleccionadas",
  "timestamp": "2026-12-01T15:30:00",
  "validationErrors": null
}
```

---

## 17. Flujos Completos del Sistema

### Flujo 1: Registro de huésped

```
Frontend → POST /bff/auth/registro
  {nombre: "Ana", email: "ana@mail.com", password: "Pass@123", rol: "HUESPED"}

BFF:
  1. Llama POST /api/v1/auth/registro en usuarios-service
  2. Recibe UsuarioResponse {id: 5, email: "ana@mail.com", ...}
  3. Avisa a notificaciones-service por HTTP (con el hotel del usuario en X-Tenant-Id):
     POST /api/v1/notificaciones/usuario-registrado
     Payload: {usuarioId: 5, nombre: "Ana", email: "ana@mail.com"}

Notificaciones (async):
  4. Listener recibe UsuarioRegistradoEvent
  5. Busca plantilla "USUARIO_REGISTRO"
  6. Renderiza: "Bienvenida Ana a StaySync!"
  7. Envía email via SMTP Brevo
  8. Guarda Notificacion {estado: ENVIADO}

Frontend ← {accessToken, refreshToken, email, rol}
```

### Flujo 2: Crear y pagar una reserva

```
Frontend → POST /bff/reservas
  {habitacionId: 3, fechaEntrada: "2026-12-10", fechaSalida: "2026-12-15", numHuespedes: 2}

BFF → reservas-service POST /api/v1/reservas
  reservas-service:
    1. Verifica conflicto de fechas para habitación 3
    2. Llama habitaciones-service → {precioPorNoche: 90.00, capacidad: 3}
    3. Calcula precioTotal = 90 × 5 noches = 450
    4. Guarda Reserva {estado: PENDIENTE, codigo: "RES-A1B2C3D4", precioTotal: 450}
  
  BFF publica evento:
    Exchange: staysync.notificaciones, Key: reserva.creada
    → Notificaciones envía email de confirmación

Frontend ← {id: 12, codigo: "RES-A1B2C3D4", estado: PENDIENTE, ...}

---

Frontend → POST /bff/pagos/stripe/checkout
  {reservaId: 12, monto: 450.00, tituloReserva: "Habitación 301 - 5 noches"}

pagos-service:
  1. Construye SessionCreateParams (monto, URLs de éxito/cancel)
  2. Llama Stripe API → Stripe crea sesión de pago
  3. Retorna {sessionId: "cs_test_ABC", checkoutUrl: "https://checkout.stripe.com/..."}

Frontend ← {checkoutUrl, sessionId}
Frontend redirige al usuario a checkoutUrl (paga con tarjeta en Stripe)
Stripe redirige → successUrl = /huesped/pago-exitoso?session_id=cs_test_ABC

---

Frontend → POST /bff/pagos/stripe/confirmar
  {sessionId: "cs_test_ABC", usuarioId: 5}

pagos-service:
  1. Verifica idempotencia: existsByGatewayId → false
  2. Llama Stripe API: Session.retrieve("cs_test_ABC")
  3. Verifica paymentStatus === "paid"
  4. Registra Pago {estado: COMPLETADO, referencia: "STRIPE-XY1234", monto: 450, moneda: "CLP"}
  5. Publica: Exchange staysync.pagos, Key: pago.completado
  6. (Internamente) llama reservas-service PATCH /estado → CONFIRMADA

reservas-service recibe pago.completado:
  → Cambia Reserva a CONFIRMADA
  → Publica reserva.confirmada → Notificaciones (email adicional)

Frontend ← {id: 8, referencia: "STRIPE-XY1234", estado: COMPLETADO}
```

### Flujo 3: Check-in

```
Recepcionista → PATCH /bff/reservas/12/estado {estado: "CHECKIN"}

BFF → reservas-service PATCH /api/v1/reservas/12/estado
  reservas-service:
    1. Verifica transición CONFIRMADA → CHECKIN (válida)
    2. Cambia estado a CHECKIN
    3. Publica: Exchange staysync.reservas, Key: reserva.checkin
       Payload: {reservaId: 12, habitacionId: 3, ...}

habitaciones-service recibe reserva.checkin:
  → Cambia habitación 3 a estado OCUPADA

BFF publica evento:
  Exchange: staysync.notificaciones, Key: reserva.estado
  → Notificaciones envía email "Tu check-in ha sido registrado"

Frontend ← {id: 12, estado: CHECKIN, ...}
```

---

## 18. Variables de Entorno

### Variables requeridas (`.env` — nunca subir a git)

```bash
# MySQL
MYSQL_ROOT_PASSWORD=supersecreto
MYSQL_USER=staysync
MYSQL_PASSWORD=staysync_pass

# JWT (mínimo 64 caracteres para HMAC-SHA256)
JWT_SECRET=tu-clave-secreta-muy-larga-aqui-minimo-64-caracteres-para-produccion

# Stripe (NUNCA hardcodear en código)
STRIPE_SECRET_KEY=sk_test_...

# Mensajería SNS + SQS (docker-compose ya las define para LocalStack)
EVENTOS_ENABLED=true                     # false = los eventos esperan en el outbox
EVENTOS_TOPIC_ARN=arn:aws:sns:us-east-1:000000000000:staysync-eventos
AWS_REGION=us-east-1
# Hotel al que se asignan los datos anteriores al multi-hotel
DEFAULT_TENANT_ID=staysync-demo

# Email (Brevo / Mailtrap)
MAIL_HOST=smtp-relay.brevo.com
MAIL_PORT=587
MAIL_USERNAME=tu-email@brevo.com
MAIL_PASSWORD=tu-smtp-key

# Cifrado AES-256 de datos personales (usuarios-service): openssl rand -base64 32
AES_ENCRYPTION_KEY=clave_de_32_bytes_en_base64
```

### Archivos de ejemplo

- `.env.example` — en la raíz del proyecto
- `frontend/.env.example` — variables de Vite (`VITE_*`)

---

## 19. Cómo Levantar el Proyecto

### Prerequisitos

| Herramienta | Versión mínima |
|---|---|
| Docker Desktop | 24+ |
| Java JDK | 17 |
| Maven | 3.9+ |
| Node.js | 20+ |
| npm | 10+ |

### Opción A: Docker Compose (todo el stack)

```bash
# 1. Clonar y entrar al directorio
cd StaySync

# 2. Crear variables de entorno
cp .env.example .env
# editar .env con valores reales

# 3. Levantar todo
docker compose up -d

# 4. Verificar que todos los servicios estén UP
docker compose ps

# 5. Verificar health de cada servicio
curl http://localhost:8080/actuator/health   # BFF
curl http://localhost:8081/actuator/health   # Usuarios
curl http://localhost:8082/actuator/health   # Habitaciones
# ... etc

# 6. Abrir la app
open http://localhost:3000
```

### Opción B: Servicios individuales (desarrollo)

```bash
# Infraestructura mínima (MySQL + SNS/SQS en LocalStack)
docker compose up -d mysql-usuarios localstack

# Usuarios-service
cd backend/usuarios
mvn spring-boot:run

# En otra terminal — BFF
cd backend/bff
mvn spring-boot:run

# Frontend
cd frontend
npm install
npm run dev
```

### Ejecutar tests

```bash
# Tests de un microservicio
cd backend/reservas
mvn test

# Tests + reporte de cobertura JaCoCo
mvn verify
# Abrir: target/site/jacoco/index.html

# Solo unitarios (rápido)
mvn test -Dtest="*ServiceTest,*ListenerTest"

# Solo integración
mvn test -Dtest="*IntegrationTest"

# Frontend
cd frontend
npm run test
npm run coverage
```

### Mensajería en local (LocalStack)

```bash
# Colas y mensajes pendientes
docker exec staysync-localstack awslocal sqs list-queues
docker exec staysync-localstack awslocal sqs get-queue-attributes \
  --queue-url http://localhost:4566/000000000000/notificaciones-q --attribute-names All

# Mensajes que fallaron 3 veces
docker exec staysync-localstack awslocal sqs receive-message \
  --queue-url http://localhost:4566/000000000000/notificaciones-dlq
```

### Probar dos hoteles

| Cuenta | Contraseña | Hotel |
|---|---|---|
| `superadmin@staysync.com` | `Super@1234` | Plataforma (ve todos) |
| `admin@staysync.com` | `Admin@1234` | StaySync Demo |
| `admin@hotelandes.com` | `Admin@1234` | Hotel Andes |

Portal con la marca de un hotel: `http://localhost:3000/login?hotel=hotel-andes`

---

## Resumen rápido de la arquitectura

```
┌─────────────────────────────────────────────────────────────┐
│ SERVICIO        │ PUERTO │ DB              │ FUNCIÓN        │
├─────────────────┼────────┼─────────────────┼────────────────┤
│ Frontend        │ 3000   │ —               │ React SPA      │
│ BFF             │ 8080   │ —               │ Gateway/Auth   │
│ Usuarios        │ 8081   │ usuarios_db     │ Auth + CRUD    │
│ Habitaciones    │ 8082   │ habitaciones_db │ Inventario     │
│ Reservas        │ 8083   │ reservas_db     │ Ciclo reserva  │
│ Servicios       │ 8084   │ servicios_db    │ Servicios hotel│
│ Pagos           │ 8085   │ pagos_db        │ Pagos + Stripe │
│ Notificaciones  │ 8086   │ notificaciones_db│ Emails async  │
│ OTA             │ 8087   │ ota_db          │ Canales extern.│
│ LocalStack      │ (int.) │ —               │ SNS + SQS local│
└─────────────────┴────────┴─────────────────┴────────────────┘
```

---

*Documentación actualizada el 2026-10-18 — StaySync Hotel Management System v2.0.0*
