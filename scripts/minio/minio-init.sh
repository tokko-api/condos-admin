#!/bin/sh
# S2-02 / SEC-17: aprovisiona MinIO de forma IDEMPOTENTE con el usuario root:
#   1) bucket de adjuntos,
#   2) política "condos-attachments-rw" limitada a ese bucket,
#   3) usuario de servicio de board-api con esa política (sin admin, sin otros buckets).
# Lo ejecuta el servicio one-shot `minio-init` del compose (imagen minio/mc). También sirve a mano:
#   docker compose run --rm minio-init
# Variables (obligatorias, sin default): MINIO_ROOT_USER, MINIO_ROOT_PASSWORD,
#   MINIO_SERVICE_ACCESS_KEY, MINIO_SERVICE_SECRET_KEY. Opcionales: MINIO_ENDPOINT, MINIO_BUCKET.
# Nunca imprime secretos.
set -eu

: "${MINIO_ROOT_USER:?MINIO_ROOT_USER es obligatorio}"
: "${MINIO_ROOT_PASSWORD:?MINIO_ROOT_PASSWORD es obligatorio}"
: "${MINIO_SERVICE_ACCESS_KEY:?MINIO_SERVICE_ACCESS_KEY es obligatorio}"
: "${MINIO_SERVICE_SECRET_KEY:?MINIO_SERVICE_SECRET_KEY es obligatorio}"
ENDPOINT="${MINIO_ENDPOINT:-http://minio:9000}"
BUCKET="${MINIO_BUCKET:-condos-attachments}"
POLICY="condos-attachments-rw"

if [ "${#MINIO_SERVICE_SECRET_KEY}" -lt 24 ]; then
  echo "MINIO_SERVICE_SECRET_KEY debe tener al menos 24 caracteres" >&2
  exit 1
fi

# Espera a MinIO (hasta ~60 s)
i=0
until mc alias set condos "$ENDPOINT" "$MINIO_ROOT_USER" "$MINIO_ROOT_PASSWORD" >/dev/null 2>&1; do
  i=$((i + 1))
  if [ "$i" -ge 30 ]; then echo "MinIO no responde en $ENDPOINT" >&2; exit 1; fi
  sleep 2
done

mc mb --ignore-existing "condos/$BUCKET" >/dev/null
echo "bucket '$BUCKET' listo"

# Política: solo objetos del bucket de adjuntos. ListBucket SOLO sobre ese bucket (lo exige el
# HEAD bucket con el que board-api verifica al arrancar que el bucket existe).
POLICY_FILE="$(mktemp)"
cat > "$POLICY_FILE" <<JSON
{
  "Version": "2012-10-17",
  "Statement": [
    {
      "Effect": "Allow",
      "Action": ["s3:GetObject", "s3:PutObject", "s3:DeleteObject"],
      "Resource": ["arn:aws:s3:::${BUCKET}/*"]
    },
    {
      "Effect": "Allow",
      "Action": ["s3:ListBucket"],
      "Resource": ["arn:aws:s3:::${BUCKET}"]
    }
  ]
}
JSON
mc admin policy create condos "$POLICY" "$POLICY_FILE" >/dev/null
rm -f "$POLICY_FILE"
echo "política '$POLICY' lista"

# Usuario de servicio: crear (o actualizar la contraseña si rotó) y adjuntar la política.
mc admin user add condos "$MINIO_SERVICE_ACCESS_KEY" "$MINIO_SERVICE_SECRET_KEY" >/dev/null
mc admin policy attach condos "$POLICY" --user "$MINIO_SERVICE_ACCESS_KEY" >/dev/null 2>&1 || true
echo "usuario de servicio listo (política '$POLICY')"
