"""
StaySync: estadísticas por hotel a partir del Kinesis Data Stream de eventos.

Lambda disparada por el stream "staysync-eventos-stream" (lo llena KinesisRelay). Cada evento
suma contadores en la tabla DynamoDB "staysync-estadisticas", en dos ítems del hotel: el del día
(sk = DIA#yyyy-mm-dd) y el del mes (sk = MES#yyyy-mm), con la fecha en hora del hotel.

El relay puede enviar un evento dos veces: en la misma transacción se escribe EVT#<eventId>
con la condición "si no existe", así un duplicado no suma de nuevo. Esos ítems caducan solos
(TTL en el atributo "expira").

Sin dependencias: boto3 viene en el runtime de Lambda (python3.12). Contrato de eventos: docs/eventos.md
"""
import base64
import json
import logging
import os
import time
from datetime import datetime, timezone
from decimal import Decimal

log = logging.getLogger()
log.setLevel(logging.INFO)

TABLA = os.environ.get("TABLA", "staysync-estadisticas")
DEDUP_SEGUNDOS = 30 * 86400


def _monto(p):
    return Decimal(str(p.get("monto") or 0))


# Qué suma cada tipo de evento (los tipos están en TiposEvento.java)
CONTADORES = {
    "ReservaCreada": lambda p: {"reservasCreadas": 1},
    "ReservaConfirmada": lambda p: {"reservasConfirmadas": 1},
    "ReservaCancelada": lambda p: {"reservasCanceladas": 1},
    "ReservaCheckin": lambda p: {"checkins": 1},
    "ReservaCheckout": lambda p: {"checkouts": 1},
    "PagoEfectuado": lambda p: {"pagos": 1, "ingresos": _monto(p)},
    "ReembolsoEfectuado": lambda p: {"reembolsos": 1, "montoReembolsado": _monto(p)},
}


def handler(event, context, db=None, zona=None):
    if db is None:
        import boto3
        db = boto3.client("dynamodb")
    if zona is None:
        from zoneinfo import ZoneInfo
        zona = ZoneInfo(os.environ.get("ZONA_HOTEL", "America/Santiago"))
    sumados = 0
    for registro in event.get("Records", []):
        try:
            evento = json.loads(base64.b64decode(registro["kinesis"]["data"]))
            operacion = transaccion(evento, zona)
        except (ValueError, KeyError, TypeError) as e:
            # Un registro mal formado no debe bloquear el shard: se descarta y queda en el log
            log.error("Registro descartado (%s): %s", e, registro.get("kinesis", {}).get("sequenceNumber"))
            continue
        if operacion and escribir(db, operacion):
            sumados += 1
    log.info("%d de %d evento(s) sumados", sumados, len(event.get("Records", [])))
    return {"sumados": sumados}


def transaccion(evento, zona):
    """Ítems de TransactWriteItems para el evento, o None si su tipo no suma nada."""
    sumas = CONTADORES.get(evento["tipo"])
    if sumas is None:
        return None
    valores = sumas(evento.get("payload") or {})
    tenant = evento["tenantId"]
    dia = _fecha(evento["ocurridoEn"]).astimezone(zona).strftime("%Y-%m-%d")

    expresion = "ADD " + ", ".join(f"{k} :{k}" for k in valores)
    atributos = {f":{k}": {"N": str(v)} for k, v in valores.items()}

    def sumar(sk):
        return {"Update": {"TableName": TABLA, "Key": {"pk": {"S": tenant}, "sk": {"S": sk}},
                           "UpdateExpression": expresion, "ExpressionAttributeValues": atributos}}

    return [
        {"Put": {"TableName": TABLA,
                 "Item": {"pk": {"S": tenant}, "sk": {"S": "EVT#" + evento["eventId"]},
                          "expira": {"N": str(int(time.time()) + DEDUP_SEGUNDOS)}},
                 "ConditionExpression": "attribute_not_exists(pk)"}},
        sumar("DIA#" + dia),
        sumar("MES#" + dia[:7]),
    ]


def escribir(db, operacion):
    """True si sumó; False si el evento ya estaba sumado. Otros errores se propagan y Lambda reintenta."""
    try:
        db.transact_write_items(TransactItems=operacion)
        return True
    except Exception as e:  # botocore.ClientError; se mira su respuesta para no depender de botocore en los tests
        error = getattr(e, "response", {}) or {}
        duplicado = error.get("Error", {}).get("Code") == "TransactionCanceledException" and any(
            r.get("Code") == "ConditionalCheckFailed" for r in error.get("CancellationReasons", []))
        if duplicado:
            return False
        raise


def _fecha(ocurrido_en):
    """ocurridoEn llega como ISO-8601 en UTC ("2026-11-04T17:35:21.123Z") o, por si acaso, como epoch."""
    if isinstance(ocurrido_en, (int, float)):
        return datetime.fromtimestamp(ocurrido_en, timezone.utc)
    # Hasta los segundos basta para saber el día; evita depender del número de decimales
    return datetime.strptime(ocurrido_en[:19], "%Y-%m-%dT%H:%M:%S").replace(tzinfo=timezone.utc)
