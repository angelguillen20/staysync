#!/usr/bin/env bash
# ─────────────────────────────────────────────────────────────────────────────
# StaySync — analítica con Kinesis (aparte de SNS + SQS, que siguen igual)
#
#   outbox ─► KinesisRelay ─► Kinesis "staysync-eventos-stream" ─┬─► Lambda ─► DynamoDB "staysync-estadisticas"
#                                                               └─► Firehose ─► S3 (historial de eventos)
#
# Crea el stream (1 shard), la tabla DynamoDB, el bucket, el Firehose y la Lambda con su
# disparador. Es idempotente: se puede volver a ejecutar; la Lambda se actualiza con el código actual.
#
#   LocalStack (automático): lo ejecuta el hook infra/localstack/ready.d con AWS_CMD=awslocal
#   AWS (manual, p. ej. en CloudShell, con el repo clonado):
#       AWS_CMD=aws AWS_REGION=us-east-1 bash scripts/mensajeria/crear-kinesis.sh
#   En AWS Academy todo usa LabRole (no se pueden crear roles). Otro rol: ROLE_ARN=arn:aws:iam::...
#
# Después, en ECS: EVENTOS_KINESIS_STREAM=staysync-eventos-stream en reservas y pagos (docs/eventos.md).
# Ojo: el stream cobra por hora aunque no se use. Para borrarlo: aws kinesis delete-stream --stream-name staysync-eventos-stream
# ─────────────────────────────────────────────────────────────────────────────
set -euo pipefail

AWS_CMD="${AWS_CMD:-aws}"
STREAM="${STREAM:-staysync-eventos-stream}"
TABLA="${TABLA:-staysync-estadisticas}"
FIREHOSE="${FIREHOSE:-staysync-eventos-firehose}"
FUNCION="${FUNCION:-staysync-estadisticas}"
LAMBDA_DIR="${LAMBDA_DIR:-$(cd "$(dirname "$0")/../../backend/estadisticas-lambda" && pwd)}"
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT

cuenta=$($AWS_CMD sts get-caller-identity --query Account --output text)
ROLE_ARN="${ROLE_ARN:-arn:aws:iam::$cuenta:role/LabRole}"
BUCKET="${BUCKET:-staysync-eventos-historico-$cuenta}"   # los nombres de bucket son globales

# ── Kinesis Data Stream ──
if ! $AWS_CMD kinesis describe-stream-summary --stream-name "$STREAM" > /dev/null 2>&1; then
  $AWS_CMD kinesis create-stream --stream-name "$STREAM" --shard-count 1
fi
$AWS_CMD kinesis wait stream-exists --stream-name "$STREAM"
stream_arn=$($AWS_CMD kinesis describe-stream-summary --stream-name "$STREAM" \
    --query StreamDescriptionSummary.StreamARN --output text)
echo "Stream: $stream_arn"

# ── DynamoDB: pk = hotel, sk = DIA#yyyy-mm-dd | MES#yyyy-mm | EVT#<eventId> (dedupe, con TTL) ──
if ! $AWS_CMD dynamodb describe-table --table-name "$TABLA" > /dev/null 2>&1; then
  $AWS_CMD dynamodb create-table --table-name "$TABLA" --billing-mode PAY_PER_REQUEST \
      --attribute-definitions AttributeName=pk,AttributeType=S AttributeName=sk,AttributeType=S \
      --key-schema AttributeName=pk,KeyType=HASH AttributeName=sk,KeyType=RANGE > /dev/null
  $AWS_CMD dynamodb wait table-exists --table-name "$TABLA"
  $AWS_CMD dynamodb update-time-to-live --table-name "$TABLA" \
      --time-to-live-specification Enabled=true,AttributeName=expira > /dev/null
fi
echo "Tabla: $TABLA"

# ── S3 + Firehose: historial de todos los eventos (JSON), agrupado cada 5 min ──
$AWS_CMD s3api head-bucket --bucket "$BUCKET" 2>/dev/null || $AWS_CMD s3api create-bucket --bucket "$BUCKET" > /dev/null
if ! $AWS_CMD firehose describe-delivery-stream --delivery-stream-name "$FIREHOSE" > /dev/null 2>&1; then
  $AWS_CMD firehose create-delivery-stream --delivery-stream-name "$FIREHOSE" \
      --delivery-stream-type KinesisStreamAsSource \
      --kinesis-stream-source-configuration "KinesisStreamARN=$stream_arn,RoleARN=$ROLE_ARN" \
      --extended-s3-destination-configuration \
        "RoleARN=$ROLE_ARN,BucketARN=arn:aws:s3:::$BUCKET,Prefix=eventos/,ErrorOutputPrefix=errores/,BufferingHints={SizeInMBs=5,IntervalInSeconds=300}" \
      > /dev/null
fi
echo "Firehose: $FIREHOSE -> s3://$BUCKET/eventos/"

# ── Lambda de estadísticas + disparador desde el stream ──
(cd "$LAMBDA_DIR" && python3 -m zipfile -c "$TMP/lambda.zip" handler.py)
if $AWS_CMD lambda get-function --function-name "$FUNCION" > /dev/null 2>&1; then
  $AWS_CMD lambda update-function-code --function-name "$FUNCION" --zip-file "fileb://$TMP/lambda.zip" > /dev/null
else
  $AWS_CMD lambda create-function --function-name "$FUNCION" --runtime python3.12 \
      --handler handler.handler --role "$ROLE_ARN" --timeout 30 \
      --environment "Variables={TABLA=$TABLA,ZONA_HOTEL=America/Santiago}" \
      --zip-file "fileb://$TMP/lambda.zip" > /dev/null
fi
$AWS_CMD lambda wait function-active-v2 --function-name "$FUNCION" 2>/dev/null || true
mapeos=$($AWS_CMD lambda list-event-source-mappings --function-name "$FUNCION" \
    --event-source-arn "$stream_arn" --query 'length(EventSourceMappings)' --output text)
if [ "$mapeos" = "0" ]; then
  # TRIM_HORIZON: al crearla procesa también lo que ya esté en el stream
  $AWS_CMD lambda create-event-source-mapping --function-name "$FUNCION" --event-source-arn "$stream_arn" \
      --starting-position TRIM_HORIZON --batch-size 100 > /dev/null
fi
echo "Lambda: $FUNCION <- $STREAM"

echo "Kinesis listo."
