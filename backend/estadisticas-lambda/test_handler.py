"""Tests de la Lambda de estadísticas. Ejecutar: python -m unittest discover backend/estadisticas-lambda"""
import base64
import json
import unittest
from datetime import timedelta, timezone

import handler

CHILE_VERANO = timezone(timedelta(hours=-3))


def registro(tipo, ocurrido="2026-11-28T02:30:00.123456Z", event_id="e1", **payload):
    evento = {"eventId": event_id, "tipo": tipo, "version": 1, "tenantId": "hotel-andes",
              "ocurridoEn": ocurrido, "payload": payload}
    return {"kinesis": {"data": base64.b64encode(json.dumps(evento).encode()).decode(), "sequenceNumber": "1"}}


class DynamoFalso:
    """Aplica las transacciones en memoria, con la condición attribute_not_exists del ítem EVT#."""

    def __init__(self):
        self.items = {}

    def transact_write_items(self, TransactItems):
        put = TransactItems[0]["Put"]
        clave = (put["Item"]["pk"]["S"], put["Item"]["sk"]["S"])
        if clave in self.items:
            error = Exception("duplicado")
            error.response = {"Error": {"Code": "TransactionCanceledException"},
                              "CancellationReasons": [{"Code": "ConditionalCheckFailed"}, {"Code": "None"}, {"Code": "None"}]}
            raise error
        self.items[clave] = put["Item"]
        for op in TransactItems[1:]:
            u = op["Update"]
            item = self.items.setdefault((u["Key"]["pk"]["S"], u["Key"]["sk"]["S"]), {})
            for nombre, valor in u["ExpressionAttributeValues"].items():
                item[nombre[1:]] = item.get(nombre[1:], 0) + float(valor["N"])


class EstadisticasTest(unittest.TestCase):

    def setUp(self):
        self.db = DynamoFalso()

    def ejecutar(self, *registros):
        return handler.handler({"Records": list(registros)}, None, db=self.db, zona=CHILE_VERANO)

    def test_suma_en_el_dia_y_mes_del_hotel(self):
        # 02:30 UTC del 28 son las 23:30 del 27 en Chile
        self.ejecutar(registro("PagoEfectuado", monto=45000))
        self.assertEqual(self.db.items[("hotel-andes", "DIA#2026-11-27")], {"pagos": 1, "ingresos": 45000})
        self.assertEqual(self.db.items[("hotel-andes", "MES#2026-11")], {"pagos": 1, "ingresos": 45000})

    def test_duplicado_no_suma_dos_veces(self):
        resultado = self.ejecutar(registro("ReservaCreada"), registro("ReservaCreada"))
        self.assertEqual(resultado, {"sumados": 1})
        self.assertEqual(self.db.items[("hotel-andes", "MES#2026-11")], {"reservasCreadas": 1})

    def test_registro_mal_formado_se_descarta_y_sigue(self):
        roto = {"kinesis": {"data": base64.b64encode(b"no es json").decode(), "sequenceNumber": "9"}}
        resultado = self.ejecutar(roto, registro("ReservaCheckin", event_id="e2"))
        self.assertEqual(resultado, {"sumados": 1})

    def test_tipo_desconocido_se_ignora(self):
        self.assertEqual(self.ejecutar(registro("OtraCosa")), {"sumados": 0})
        self.assertEqual(self.db.items, {})

    def test_error_de_dynamo_se_propaga_para_reintentar(self):
        class Caido:
            def transact_write_items(self, TransactItems):
                raise RuntimeError("DynamoDB no disponible")
        with self.assertRaises(RuntimeError):
            handler.handler({"Records": [registro("ReservaCreada")]}, None, db=Caido(), zona=CHILE_VERANO)


if __name__ == "__main__":
    unittest.main()
