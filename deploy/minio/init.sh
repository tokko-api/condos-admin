#!/bin/sh
# minio-init (S2-02 parte OPS / SEC-17). One-shot e idempotente.
# - Crea el bucket de adjuntos (privado, sin acceso anónimo).
# - Crea/actualiza el usuario de servicio de board-api con una política limitada a
#   s3:GetObject/PutObject (sin DeleteObject, S2-11) sobre arn:aws:s3:::<bucket>/* y s3:ListBucket SOLO
#   sobre arn:aws:s3:::<bucket> (lo exige el HEAD bucket con el que board-api verifica al
#   arrancar; sin admin, sin otros buckets). Script único para dev, CI y prod con MinIO.
# Es el ÚNICO lugar donde se usa el root de MinIO. No imprime secretos.
set -eu

: "${MINIO_ROOT_USER:?}" "${MINIO_ROOT_PASSWORD:?}" "${MINIO_SERVICE_ACCESS_KEY:?}" "${MINIO_SERVICE_SECRET_KEY:?}"
BUCKET="${MINIO_BUCKET:-condos-attachments}"
POLICY="condos-attachments-rw"

case "$BUCKET" in
  *[!a-z0-9.-]*|"") echo "minio-init: nombre de bucket inválido" >&2; exit 1 ;;
esac
if [ "${#MINIO_SERVICE_SECRET_KEY}" -lt 24 ]; then
  echo "minio-init: MINIO_SERVICE_SECRET_KEY debe tener al menos 24 caracteres" >&2; exit 1
fi
if [ "$MINIO_SERVICE_ACCESS_KEY" = "$MINIO_ROOT_USER" ]; then
  echo "minio-init: el usuario de servicio no puede ser el root" >&2; exit 1
fi

# Credenciales por variable de entorno (no por argumentos de mc alias).
MC_HOST_root="http://${MINIO_ROOT_USER}:${MINIO_ROOT_PASSWORD}@minio:9000"
export MC_HOST_root

# Espera de salud (sustituye al healthcheck que la imagen de Chainguard no puede tener).
i=0
until mc ready root >/dev/null 2>&1; do
  i=$((i + 1))
  if [ "$i" -ge 30 ]; then echo "minio-init: MinIO no respondió en 60 s" >&2; exit 1; fi
  sleep 2
done

mc mb --ignore-existing "root/${BUCKET}"
mc anonymous set none "root/${BUCKET}"

# S2-11 (S2-SEC-09): sin s3:DeleteObject: board-api nunca borra objetos; uno comprometido tampoco podrá.
policy_file="$(mktemp)"
cat > "$policy_file" <<EOF
{
  "Version": "2012-10-17",
  "Statement": [
    {
      "Effect": "Allow",
      "Action": ["s3:GetObject", "s3:PutObject"],
      "Resource": ["arn:aws:s3:::${BUCKET}/*"]
    },
    {
      "Effect": "Allow",
      "Action": ["s3:ListBucket"],
      "Resource": ["arn:aws:s3:::${BUCKET}"]
    }
  ]
}
EOF
# `policy create` sobrescribe si ya existe (idempotente).
mc admin policy create root "$POLICY" "$policy_file"
rm -f "$policy_file"

# `user add` crea o actualiza la contraseña del usuario (idempotente).
mc admin user add root "$MINIO_SERVICE_ACCESS_KEY" "$MINIO_SERVICE_SECRET_KEY" >/dev/null
# attach falla si ya está asociada: se tolera solo ese caso.
if ! out="$(mc admin policy attach root "$POLICY" --user "$MINIO_SERVICE_ACCESS_KEY" 2>&1)"; then
  case "$out" in
    *"already"*) : ;;
    *) echo "minio-init: error al asociar la política: $out" >&2; exit 1 ;;
  esac
fi

echo "minio-init: bucket=${BUCKET} política=${POLICY} usuario de servicio listo"
