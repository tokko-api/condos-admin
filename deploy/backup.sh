#!/usr/bin/env bash
# Backup diario cifrado de MongoDB + adjuntos a DigitalOcean Spaces (S2-08 / DEV-03).
# Corre como root desde cron (ver GO-LIVE §7):
#   20 3 * * *  /opt/condos/deploy/backup.sh >> /var/log/condos-backup.log 2>&1
#
# 1. mongodump --oplog --archive --gzip (consistente gracias al replica set, A1) en streaming
#    desde el contenedor; se verifica con mongorestore --dryRun.
# 2. Conteos por colección de `condos` (counts.json) para comparar en la restauración.
# 3. mc mirror del bucket de adjuntos (Spaces o MinIO, según OBJECT_STORAGE) -> tar.gz.
# 4. Empaqueta y CIFRA con age (llave PÚBLICA en el servidor; la privada vive FUERA).
# 5. Sube a Spaces (llave limitada a un bucket, SIN permiso de borrado; retención por lifecycle rule).
# 6. Escribe /var/lib/condos/backup-status y avisa a BACKUP_PING_URL (dead man's switch:
#    si el cron no corre o falla, el servicio de ping alerta por correo).
# Nunca imprime secretos. Ningún archivo sin cifrar sale del droplet ni queda en disco.
# Comillas simples a propósito: las variables se expanden DENTRO del contenedor.
# shellcheck disable=SC2016
set -Eeuo pipefail
umask 077
SCRIPT_NAME=backup
# shellcheck source=deploy/lib.sh
source "$(dirname "$(readlink -f "$0")")/lib.sh"

SPACES_ENV="${SPACES_ENV:-$CONDOS_HOME/secrets/spaces.env}"   # SPACES_ENDPOINT, SPACES_BUCKET, SPACES_KEY, SPACES_SECRET, SPACES_PREFIX
AGE_RECIPIENTS="${AGE_RECIPIENTS:-$CONDOS_HOME/secrets/backup-age.pub}"
STATUS_FILE="${STATUS_FILE:-/var/lib/condos/backup-status}"
RETENTION_DAYS="${RETENTION_DAYS:-14}"
WORK="$(mktemp -d /var/tmp/condos-backup.XXXXXX)"
TS="$(date -u +%Y%m%dT%H%M%SZ)"
NAME="condos-${TS}"

spaces_get() { grep -E "^$1=" "$SPACES_ENV" | tail -n1 | cut -d= -f2- || true; }

ping_url() {
  local url
  url="$(spaces_get BACKUP_PING_URL)"
  [[ -n "$url" ]] && curl -fsS -m 10 --retry 3 -o /dev/null "${url}${1:-}" || true
}

write_status() {
  mkdir -p "$(dirname "$STATUS_FILE")"
  printf '%s status=%s %s\n' "$(date -u +%FT%TZ)" "$1" "${2:-}" > "$STATUS_FILE"
}

on_error() {
  local rc=$? line=$1
  log "FALLÓ en la línea $line (exit $rc)"
  write_status FAIL "line=$line rc=$rc"
  ping_url /fail
  rm -rf "$WORK"
  exit "$rc"
}
trap 'on_error $LINENO' ERR
trap 'rm -rf "$WORK"' EXIT

[[ -r "$SPACES_ENV" ]] || { log "no se puede leer $SPACES_ENV"; false; }
[[ -s "$AGE_RECIPIENTS" ]] || { log "falta la llave pública age en $AGE_RECIPIENTS"; false; }
command -v age >/dev/null || { log "age no está instalado (apt install age)"; false; }

MC_IMAGE="$(env_get MC_IMAGE)"
[[ "$MC_IMAGE" == *@sha256:* ]] || { log "MC_IMAGE debe ir fijada por digest"; false; }

# Las variables MONGO_BACKUP_* ya están DENTRO del contenedor: no pasan por el host.
mongo_exec() { dc exec -T mongo "$@"; }
# `exec` no necesita API_TAG/WEB_TAG reales, pero compose interpola todo el archivo.
export API_TAG=v0.0.0 WEB_TAG=v0.0.0

log "1/6 mongodump --oplog (usuario de respaldo, no root)"
# S2-11 (S2-SEC-10): usuario MONGO_BACKUP_USER (roles backup + clusterMonitor). La contraseña no va en argv:
# mongodump/mongorestore la leen de un --config temporal (0600, dentro del contenedor) y mongosh de una URI
# armada en el propio script de mongosh desde process.env.
MONGO_CFG='umask 077; f=$(mktemp); p=$(printf "%s" "$MONGO_BACKUP_PASSWORD" | sed "s/[\\\"]/\\\\&/g"); printf "password: \"%s\"\n" "$p" > "$f"; trap "rm -f $f" EXIT;'
mongo_exec sh -c "$MONGO_CFG"' mongodump --quiet --oplog --archive --gzip --config "$f" -u "$MONGO_BACKUP_USER" --authenticationDatabase admin' \
  > "$WORK/mongo.archive.gz"
[[ -s "$WORK/mongo.archive.gz" ]] || { log "dump vacío"; false; }
mongo_exec sh -c "$MONGO_CFG"' mongorestore --quiet --dryRun --archive --gzip --config "$f" -u "$MONGO_BACKUP_USER" --authenticationDatabase admin' \
  < "$WORK/mongo.archive.gz"

log "2/6 conteos por colección"
mongo_exec mongosh --quiet --norc --nodb --eval "
  const uri = 'mongodb://' + encodeURIComponent(process.env.MONGO_BACKUP_USER) + ':' + encodeURIComponent(process.env.MONGO_BACKUP_PASSWORD) + '@localhost:27017/admin?directConnection=true';
  const d = connect(uri).getSiblingDB('condos'); const o = {};
  d.getCollectionNames().sort().forEach(c => { o[c] = d.getCollection(c).countDocuments({}); });
  const h = require('crypto').createHash('sha256');
  d.getCollection('charges').find({}, {amount: 1, paidAmount: 1}).sort({_id: 1})
    .forEach(x => h.update(String(x._id) + '|' + String(x.amount) + '|' + String(x.paidAmount) + '\\n'));
  o._chargesDigest = h.digest('hex');
  print(JSON.stringify(o));" > "$WORK/counts.json"

log "3/6 copia de adjuntos ($(object_storage))"
mkdir -p "$WORK/objects"
BUCKET="$(env_get S3_BUCKET)"
if [[ "$(object_storage)" == "minio" ]]; then
  SRC_ENV="$(mc_envfile src http "$(env_get MINIO_ROOT_USER)" "$(env_get MINIO_ROOT_PASSWORD)" minio:9000)"
  SRC_NET=(--network condos_backend)
else
  # Spaces: se lee con la llave del bucket de adjuntos que ya usa board-api.
  SRC_HOST="$(env_get S3_ENDPOINT)"; SRC_HOST="${SRC_HOST#https://}"
  SRC_ENV="$(mc_envfile src https "$(env_get S3_ACCESS_KEY)" "$(env_get S3_SECRET_KEY)" "$SRC_HOST")"
  SRC_NET=()
fi
docker run --rm "${SRC_NET[@]}" --env-file "$SRC_ENV" \
  -v "$WORK/objects:/backup" "$MC_IMAGE" mirror --quiet --overwrite "src/${BUCKET}" "/backup/${BUCKET}"
tar -C "$WORK" -czf "$WORK/objects.tar.gz" objects
rm -rf "$WORK/objects"

log "4/6 empaquetado y cifrado (age)"
( cd "$WORK" && sha256sum mongo.archive.gz objects.tar.gz counts.json > SHA256SUMS )
tar -C "$WORK" -cf - mongo.archive.gz objects.tar.gz counts.json SHA256SUMS \
  | age -R "$AGE_RECIPIENTS" -o "$WORK/${NAME}.tar.age"
rm -f "$WORK/mongo.archive.gz" "$WORK/objects.tar.gz"
SIZE="$(du -h "$WORK/${NAME}.tar.age" | cut -f1)"
# Suma del archivo CIFRADO: la verifica la copia externa (deploy/offsite/pull-backups.sh, D6).
( cd "$WORK" && sha256sum "${NAME}.tar.age" > "${NAME}.tar.age.sha256" )

log "5/6 subida a Spaces (la retención la aplica la lifecycle rule del bucket)"
S_ENDPOINT="$(spaces_get SPACES_ENDPOINT)"; S_BUCKET="$(spaces_get SPACES_BUCKET)"
S_PREFIX="$(spaces_get SPACES_PREFIX)"; S_PREFIX="${S_PREFIX:-prod}"
S_KEY="$(spaces_get SPACES_KEY)"; S_SECRET="$(spaces_get SPACES_SECRET)"
[[ -n "$S_ENDPOINT" && -n "$S_BUCKET" && -n "$S_KEY" && -n "$S_SECRET" ]] || { log "spaces.env incompleto"; false; }
DST_ENV="$(mc_envfile spaces https "$S_KEY" "$S_SECRET" "$S_ENDPOINT")"
# Red por defecto (con salida a internet), no la interna.
docker run --rm --env-file "$DST_ENV" \
  -v "$WORK/${NAME}.tar.age:/backup/${NAME}.tar.age:ro" -v "$WORK/${NAME}.tar.age.sha256:/backup/${NAME}.tar.age.sha256:ro" \
  "$MC_IMAGE" cp --quiet "/backup/${NAME}.tar.age" "/backup/${NAME}.tar.age.sha256" "spaces/${S_BUCKET}/${S_PREFIX}/"
# S2-11/S2-13 (S2-SEC-01): NO se borra nada desde el servidor; la retención de 14 días la aplica una
# lifecycle rule del bucket. Spaces no ofrece llaves "solo escritura" (la del droplet es Read/Write/Delete),
# así que el anti-borrado es la copia EXTERNA por pull con llave de solo lectura (D6, deploy/offsite/).
unset S_KEY S_SECRET

log "6/6 estado"
write_status OK "file=${S_PREFIX}/${NAME}.tar.age size=${SIZE} counts=$(tr -d ' \n' < "$WORK/counts.json")"
ping_url ""
log "OK ${NAME}.tar.age (${SIZE})"
