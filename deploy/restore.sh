#!/usr/bin/env bash
# Restauración de un backup de backup.sh (S2-08, QA-S2-08b/e). Corre como root.
#
#   restore.sh --verify <archivo.tar.age> --identity <llave-privada-age>
#       Restaura en un Mongo DESECHABLE (contenedor aparte, sin red) y compara los conteos
#       por colección y el digest de montos de `charges` con los del momento del backup.
#       No toca producción. Imprime el tiempo total.
#   restore.sh --apply  <archivo.tar.age> --identity <llave> --yes-overwrite-production
#       Detiene las APIs, restaura Mongo (--drop --oplogReplay) en el Mongo de prod y los
#       adjuntos (si OBJECT_STORAGE=minio; con Spaces se usa mc mirror hacia el bucket),
#       y vuelve a levantar la release activa.
#
# La llave privada age NO vive en el servidor: se copia solo para la prueba
# (scp a /dev/shm) y se borra al terminar (este script la borra si está en /dev/shm).
# Para bajar el archivo de Spaces: ver GO-LIVE §7.3.
# Comillas simples a propósito: las variables se expanden DENTRO del contenedor.
# shellcheck disable=SC2016
set -Eeuo pipefail
umask 077
SCRIPT_NAME=restore
# shellcheck source=deploy/lib.sh
source "$(dirname "$(readlink -f "$0")")/lib.sh"

MODE=""; FILE=""; IDENTITY=""; CONFIRM=0
while (($#)); do
  case "$1" in
    --verify) MODE=verify; FILE="${2:-}"; shift 2 ;;
    --apply)  MODE=apply;  FILE="${2:-}"; shift 2 ;;
    --identity) IDENTITY="${2:-}"; shift 2 ;;
    --yes-overwrite-production) CONFIRM=1; shift ;;
    *) echo "uso: restore.sh --verify|--apply <archivo.tar.age> --identity <llave> [--yes-overwrite-production]" >&2; exit 64 ;;
  esac
done
[[ -n "$MODE" && -f "$FILE" && -f "$IDENTITY" ]] || die "faltan argumentos o archivos" 64
[[ "$(id -u)" == "0" ]] || die "debe correr como root"

WORK="$(mktemp -d /var/tmp/condos-restore.XXXXXX)"
TEST_CTR="condos-restore-test-$$"
cleanup() {
  docker rm -f "$TEST_CTR" >/dev/null 2>&1 || true
  rm -rf "$WORK"
  [[ "$IDENTITY" == /dev/shm/* ]] && rm -f "$IDENTITY"
  return 0
}
trap cleanup EXIT
start=$(date +%s)

log "descifrando y verificando checksums"
age -d -i "$IDENTITY" "$FILE" | tar -C "$WORK" -xf -
( cd "$WORK" && sha256sum -c --quiet SHA256SUMS ) || die "checksums no coinciden"

COUNT_JS='const d = db.getSiblingDB("condos"); const o = {};
  d.getCollectionNames().sort().forEach(c => { o[c] = d.getCollection(c).countDocuments({}); });
  const h = require("crypto").createHash("sha256");
  d.getCollection("charges").find({}, {amount: 1, paidAmount: 1}).sort({_id: 1})
    .forEach(x => h.update(String(x._id) + "|" + String(x.amount) + "|" + String(x.paidAmount) + "\n"));
  o._chargesDigest = h.digest("hex");
  print(JSON.stringify(o));'

if [[ "$MODE" == verify ]]; then
  MONGO_IMG="mongo:7.0"   # misma imagen que docker-compose.prod.yml
  log "Mongo desechable ($MONGO_IMG, sin red)"
  docker run -d --name "$TEST_CTR" --network none "$MONGO_IMG" mongod --bind_ip 127.0.0.1 >/dev/null
  for _ in $(seq 1 30); do
    docker exec "$TEST_CTR" mongosh --quiet --norc --eval 'db.adminCommand("ping").ok' >/dev/null 2>&1 && break
    sleep 2
  done
  docker exec -i "$TEST_CTR" mongorestore --quiet --archive --gzip --oplogReplay < "$WORK/mongo.archive.gz"
  docker exec "$TEST_CTR" mongosh --quiet --norc --eval "$COUNT_JS" > "$WORK/restored.json"
  log "conteos en el backup:   $(cat "$WORK/counts.json")"
  log "conteos restaurados:    $(cat "$WORK/restored.json")"
  if python3 -c 'import json,sys; a=json.load(open(sys.argv[1])); b=json.load(open(sys.argv[2])); sys.exit(0 if a==b else 1)' \
       "$WORK/counts.json" "$WORK/restored.json"; then
    log "VERIFICACIÓN OK (conteos y montos de charges idénticos) en $(( $(date +%s) - start ))s"
    log "adjuntos en el backup: $(tar -tzf "$WORK/objects.tar.gz" | grep -cv '/$') objetos"
    exit 0
  fi
  die "los conteos/montos NO coinciden"
fi

# ---------- apply ----------
(( CONFIRM == 1 )) || die "--apply requiere --yes-overwrite-production"
acquire_lock
check_env_file
IFS=$'\t' read -r api web _ < <(current_release) || die "no hay release activa en RELEASES"
export API_TAG="$api" WEB_TAG="$web"
log "deteniendo APIs (api=$api)"
dc stop auth-api user-api tenant-api board-api billing-api frontend
log "mongorestore --drop --oplogReplay en el Mongo de prod"
dc exec -T mongo sh -c 'mongorestore --quiet --drop --archive --gzip --oplogReplay -u "$MONGO_INITDB_ROOT_USERNAME" -p "$MONGO_INITDB_ROOT_PASSWORD" --authenticationDatabase admin' \
  < "$WORK/mongo.archive.gz"
dc exec -T mongo sh -c 'mongosh --quiet --norc -u "$MONGO_INITDB_ROOT_USERNAME" -p "$MONGO_INITDB_ROOT_PASSWORD" --authenticationDatabase admin --eval "$0"' "$COUNT_JS" > "$WORK/restored.json"
log "conteos restaurados: $(cat "$WORK/restored.json")"
log "restaurando adjuntos"
tar -C "$WORK" -xzf "$WORK/objects.tar.gz"
BUCKET="$(env_get S3_BUCKET)"
MC_IMAGE="$(env_get MC_IMAGE)"
if [[ "$(object_storage)" == minio ]]; then
  DST_ENV="$(mc_envfile dst http "$(env_get MINIO_ROOT_USER)" "$(env_get MINIO_ROOT_PASSWORD)" minio:9000)"
  NET=(--network condos_backend)
else
  H="$(env_get S3_ENDPOINT)"
  DST_ENV="$(mc_envfile dst https "$(env_get S3_ACCESS_KEY)" "$(env_get S3_SECRET_KEY)" "${H#https://}")"
  NET=()
fi
docker run --rm "${NET[@]}" --env-file "$DST_ENV" -v "$WORK/objects:/restore:ro" "$MC_IMAGE" \
  mirror --quiet --overwrite "/restore/${BUCKET}" "dst/${BUCKET}"
log "levantando la release activa"
compose_up "$api" "$web" || die "las APIs no quedaron sanas tras la restauración"
log "RESTAURACIÓN APLICADA en $(( $(date +%s) - start ))s"
