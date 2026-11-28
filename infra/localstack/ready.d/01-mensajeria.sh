#!/bin/bash
# Hook de LocalStack (se ejecuta cuando SNS y SQS están listos): crea el topic, las colas
# y las suscripciones con el mismo script que se usa en AWS.
set -e
AWS_CMD=awslocal bash /opt/staysync/crear-mensajeria.sh
# Analítica (Kinesis, Firehose, DynamoDB, Lambda). Opcional en local: si falla (p. ej. Docker sin
# el socket para la Lambda) el resto del sistema arranca igual, solo sin estadísticas.
AWS_CMD=awslocal LAMBDA_DIR=/opt/staysync-lambda bash /opt/staysync/crear-kinesis.sh \
  || echo "Kinesis no quedó listo en LocalStack: la página de estadísticas mostrará el error"
# Marca para el healthcheck de docker-compose: los servicios arrancan después de esto
touch /tmp/staysync-mensajeria-lista
