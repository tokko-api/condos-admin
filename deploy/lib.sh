#!/usr/bin/env bash
# Funciones comunes de deploy.sh / rollback.sh (S2-07). Se carga con `source`.
# Rutas del servidor (D2): /opt/condos/{deploy,secrets,.env,RELEASES}.
# shellcheck shell=bash

CONDOS_HOME="${CONDOS_HOME:-/opt/condos}"
DEPLOY_DIR="${DEPLOY_DIR:-$CONDOS_HOME/deploy}"
ENV_FILE="${ENV_FILE:-$CONDOS_HOME/.env}"
RELEASES_FILE="${RELEASES_FILE:-$CONDOS_HOME/RELEASES}"
LOCK_FILE="${LOCK_FILE:-$CONDOS_HOME/.deploy.lock}"
COMPOSE_FILE="${COMPOSE_FILE_PROD:-$DEPLOY_DIR/docker-compose.prod.yml}"
PROJECT="${COMPOSE_PROJECT:-condos}"
WAIT_TIMEOUT="${WAIT_TIMEOUT:-240}"
KEEP_RELEASES="${KEEP_RELEASES:-3}"
API_SERVICES=(auth-api user-api tenant-api board-api billing-api)
# Regex de Seguridad (S2-07 §4). Se valida ANTES de usar el tag en cualquier comando.
TAG_RE='^v[0-9]+\.[0-9]+\.[0-9]+(-rc[0-9]+)?$'

log()  { printf '%s [%s] %s\n' "$(date -u +%FT%TZ)" "${SCRIPT_NAME:-condos}" "$*" >&2; }
die()  { log "ERROR: $*"; exit "${2:-1}"; }

validate_tag() {
  local tag="$1" what="$2"
  [[ "$tag" =~ $TAG_RE ]] || die "$what inválido: debe cumplir $TAG_RE"
}

# Lee una variable del .env SIN ejecutarlo (no se hace `source` del .env).
env_get() {
  local key="$1"
  grep -E "^${key}=" "$ENV_FILE" | tail -n1 | cut -d= -f2- || true
}

check_env_file() {
  [[ -f "$ENV_FILE" ]] || die "no existe $ENV_FILE (ver GO-LIVE §4)"
  local perm owner
  perm="$(stat -c '%a' "$ENV_FILE")"
  owner="$(stat -c '%U' "$ENV_FILE")"
  [[ "$perm" == "600" || "$perm" == "400" ]] || die "$ENV_FILE debe tener chmod 600 (tiene $perm)"
  # S2-11 (S2-SEC-07): solo root (root:root 600). `deploy` no puede editar lo que root interpola.
  [[ "$owner" == "root" ]] || die "$ENV_FILE debe ser de root:root (es de $owner)"
  case "$(object_storage)" in
    spaces) ;;
    minio)
      local img
      for img in MINIO_IMAGE MINIO_MC_IMAGE; do
        [[ "$(env_get "$img")" == *@sha256:* ]] || die "$img debe ir fijada por digest (@sha256:...)"
      done ;;
    *) die "OBJECT_STORAGE debe ser 'spaces' o 'minio'" ;;
  esac
  [[ "$(env_get MC_IMAGE)" == *@sha256:* ]] || die "MC_IMAGE (cliente mc para backups) debe ir fijada por digest"
  check_mongo_service_users
}

# S5-04 (ARQ-26): un usuario de Mongo por servicio. Van dentro de la URI de cada servicio sin escapar:
# solo alfanuméricos (openssl rand -hex), contraseñas de 24+ y usuarios distintos entre sí. No imprime valores.
MONGO_SERVICES=(AUTH USER TENANT BOARD BILLING)
check_mongo_service_users() {
  local s u p seen=" "
  for s in "${MONGO_SERVICES[@]}"; do
    u="$(env_get "MONGO_${s}_API_USER")"; p="$(env_get "MONGO_${s}_API_PASSWORD")"
    [[ "$u" =~ ^[A-Za-z0-9]{4,64}$ ]] || die "MONGO_${s}_API_USER falta o no es alfanumérico (4-64; ver GO-LIVE §4.2)"
    [[ "$p" =~ ^[A-Za-z0-9]{24,128}$ ]] || die "MONGO_${s}_API_PASSWORD falta o no es alfanumérica de 24+ (openssl rand -hex 32)"
    [[ "$seen" != *" $u "* ]] || die "MONGO_${s}_API_USER repite el usuario de otro servicio"
    seen="$seen$u "
  done
}

# spaces (default, DO Spaces) | minio (overlay docker-compose.minio.yml)
object_storage() { local o; o="$(env_get OBJECT_STORAGE)"; echo "${o:-spaces}"; }

# docker compose con el .env y el compose de prod. API_TAG/WEB_TAG vienen del entorno.
dc() {
  local files=(-f "$COMPOSE_FILE")
  [[ "$(object_storage)" == "minio" ]] && files+=(-f "$DEPLOY_DIR/docker-compose.minio.yml")
  docker compose --project-name "$PROJECT" --env-file "$ENV_FILE" "${files[@]}" "$@"
}

acquire_lock() {
  exec 9>"$LOCK_FILE"
  flock -n 9 || die "otro deploy/rollback está en curso ($LOCK_FILE)"
}

image_prefix() { local p; p="$(env_get IMAGE_PREFIX)"; echo "${p:-ghcr.io/tokko-api/condos}"; }
web_image()    { local w; w="$(env_get WEB_IMAGE)";    echo "${w:-ghcr.io/jolvera70/condos-web}"; }

# Lista "servicio=repo@sha256:..." de las imágenes locales para (api_tag, web_tag).
# Falla si alguna imagen no está local.
collect_digests() {
  local api="$1" web="$2" prefix svc ref d out=()
  prefix="$(image_prefix)"
  for svc in "${API_SERVICES[@]}"; do
    ref="${prefix}-${svc}:${api}"
    d="$(docker image inspect --format '{{range .RepoDigests}}{{println .}}{{end}}' "$ref" 2>/dev/null | grep -F "${prefix}-${svc}@" | head -n1)" \
      || return 1
    [[ -n "$d" ]] || return 1
    out+=("${svc}=${d}")
  done
  ref="$(web_image):${web}"
  d="$(docker image inspect --format '{{range .RepoDigests}}{{println .}}{{end}}' "$ref" 2>/dev/null | grep -F "$(web_image)@" | head -n1)" \
    || return 1
  [[ -n "$d" ]] || return 1
  out+=("frontend=${d}")
  local IFS=,
  echo "${out[*]}"
}

# RELEASES: una línea por evento, separada por TAB:
#   <fecha UTC>  <deploy|rollback|failed>  <api_tag>  <web_tag>  <digests>
record_release() {
  local kind="$1" api="$2" web="$3" digests="${4:--}"
  printf '%s\t%s\t%s\t%s\t%s\n' "$(date -u +%FT%TZ)" "$kind" "$api" "$web" "$digests" >> "$RELEASES_FILE"
  chmod 640 "$RELEASES_FILE"
}

# Release activa: última línea deploy|rollback. Imprime "api<TAB>web<TAB>digests".
current_release() {
  [[ -f "$RELEASES_FILE" ]] || return 1
  awk -F'\t' '$2=="deploy"||$2=="rollback"{l=$3"\t"$4"\t"$5} END{if(l=="")exit 1; print l}' "$RELEASES_FILE"
}

# Objetivo de rollback: la release buena más reciente distinta de la activa
# y que nunca se haya marcado "failed".
rollback_target() {
  [[ -f "$RELEASES_FILE" ]] || return 1
  local cur_api cur_web
  IFS=$'\t' read -r cur_api cur_web _ < <(current_release) || return 1
  awk -F'\t' -v ca="$cur_api" -v cw="$cur_web" '
    $2=="failed" {bad[$3"\t"$4]=1}
    $2=="deploy"||$2=="rollback" {n++; a[n]=$3; w[n]=$4; d[n]=$5}
    END {
      for (i=n; i>=1; i--) {
        k=a[i]"\t"w[i]
        if ((a[i]==ca && w[i]==cw) || (k in bad)) continue
        print a[i]"\t"w[i]"\t"d[i]; exit 0
      }
      exit 1
    }' "$RELEASES_FILE"
}

# Levanta (api, web) sin build y espera healthchecks. Devuelve el código de compose.
# S5-04: primero mongo (sano) y sus usuarios por servicio (idempotente; en un volumen existente los crea),
# después todo lo demás: así ninguna API arranca con un usuario que todavía no existe.
compose_up() {
  local api="$1" web="$2"
  API_TAG="$api" WEB_TAG="$web" dc up -d --no-build --pull never --wait --wait-timeout "$WAIT_TIMEOUT" mongo || return $?
  # shellcheck source=mongo/migrate-users.sh
  source "$DEPLOY_DIR/mongo/migrate-users.sh"
  API_TAG="$api" WEB_TAG="$web" mongo_migrate_users dc || return $?
  API_TAG="$api" WEB_TAG="$web" dc up -d --no-build --pull never --remove-orphans \
    --wait --wait-timeout "$WAIT_TIMEOUT"
}

# Conserva solo las imágenes de las últimas $KEEP_RELEASES releases (y las activas).
prune_images() {
  [[ -f "$RELEASES_FILE" ]] || return 0
  local keep prefix web ref
  keep="$(awk -F'\t' '$2=="deploy"||$2=="rollback"{print $3"\t"$4}' "$RELEASES_FILE" \
          | tac | awk '!seen[$0]++' | head -n "$KEEP_RELEASES")"
  prefix="$(image_prefix)"; web="$(web_image)"
  while read -r ref; do
    local repo="${ref%:*}" tag="${ref##*:}" keepit=0 api_k web_k
    while IFS=$'\t' read -r api_k web_k; do
      if [[ "$repo" == "$web" && "$tag" == "$web_k" ]] || [[ "$repo" != "$web" && "$tag" == "$api_k" ]]; then
        keepit=1; break
      fi
    done <<< "$keep"
    if (( keepit == 0 )); then
      docker image rm "$ref" >/dev/null 2>&1 && log "imagen eliminada: $ref" || true
    fi
  done < <(docker image ls --format '{{.Repository}}:{{.Tag}}' \
            | grep -E "^(${prefix//./\\.}-(auth|user|tenant|board|billing)-api|${web//./\\.}):v" || true)
}

# Codifica para URL (las llaves de Spaces y MinIO pueden traer / + =).
urlencode() {
  local str="$1" enc="" c i
  for ((i = 0; i < ${#str}; i++)); do
    c="${str:i:1}"
    case "$c" in [a-zA-Z0-9.~_-]) enc+="$c" ;; *) printf -v c '%%%02X' "'$c"; enc+="$c" ;; esac
  done
  printf '%s' "$enc"
}

# Credenciales de mc por --env-file (archivo 600 temporal), nunca por argumentos de docker.
mc_envfile() {  # mc_envfile <alias> <scheme> <user> <pass> <host> -> ruta del archivo
  local f="${WORK:?}/.mc-$1.env"
  printf 'MC_HOST_%s=%s://%s:%s@%s\n' "$1" "$2" "$(urlencode "$3")" "$(urlencode "$4")" "$5" > "$f"
  echo "$f"
}
