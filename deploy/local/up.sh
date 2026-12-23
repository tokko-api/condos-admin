#!/usr/bin/env bash
# =====================================================================
# Condomina — entorno local en un comando (S3-11). Pensado para Podman en macOS Apple Silicon;
# también corre con Docker en Linux (CONTAINER_ENGINE=docker) para pruebas.
#
#   deploy/local/up.sh [up] [opciones]     levanta (o deja como está si ya está sano)
#   deploy/local/up.sh status              estado de los contenedores (no borra nada)
#   deploy/local/up.sh down                detiene y borra contenedores (NUNCA volúmenes)
#
# Opciones de `up`:
#   --build                 compila las APIs con el Dockerfile común (por defecto)
#   --images ghcr:<tag>     usa las imágenes de GHCR (vX.Y.Z[-rcN] o sha-<7>; arm64 nativo)
#   --with-web <dir>        construye y levanta la web desde el repo del frontend en <dir>
#   --reset-data            borra los volúmenes de ESTE entorno local (pide escribir BORRAR)
#   --safari-hosts          agrega los 2 hosts locales a /etc/hosts (Safari; pide sudo)
#   --yes                   acepta los avisos (instalar la CA de mkcert); NO aplica a --reset-data
#   --dry-run               valida requisitos, .env y compose y muestra el plan, sin levantar nada
#
# Lo que hace (ver deploy/local/README.md):
#  1. Requisitos: podman (máquina iniciada, ≥ 6 GB), `podman compose` con docker-compose ≥ 2.24, mkcert, openssl.
#  2. deploy/local/.env (600, fuera de git): lo crea completo o agrega SOLO las claves que faltan
#     (secretos con openssl rand; imprime solo nombres). Se niega a usar valores comprometidos o de prod.
#  3. Keyfile de Mongo (deploy/local/secrets/, 400) y certificado de mkcert para *.condomina.localhost
#     (deploy/local/certs/; la CA nunca sale del Mac ni se monta).
#  4. Levanta SOLO mongo y prueba la contraseña del .env contra el volumen ANTES de crear las APIs.
#  5. Levanta todo (compose de prod + MinIO + overlay local), espera los healthchecks y muestra las URLs.
# Nunca imprime secretos. Compatible con el bash 3.2 de macOS.
# =====================================================================
set -euo pipefail
umask 077

HERE="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(cd "$HERE/../.." && pwd)"
DEPLOY="$ROOT/deploy"
ENV_FILE="${CONDOMINA_LOCAL_ENV:-$HERE/.env}"
SECRETS="$HERE/secrets"
CERTS="$HERE/certs"
KEYFILE="$SECRETS/mongo-keyfile"
FINGERPRINT="$SECRETS/mongo-cred.fingerprint"
PROJECT_NAME="${CONDOMINA_LOCAL_PROJECT:-condomina-local}"
ENGINE="${CONTAINER_ENGINE:-podman}"
API_HOST=api.condomina.localhost
APP_HOST=app.condomina.localhost
HTTPS_PORT=8443
WAIT_TIMEOUT="${WAIT_TIMEOUT:-480}"
# Digests de Chainguard (índices multi-arquitectura) para MinIO local; se pueden cambiar en el .env.
DEF_MINIO_IMAGE="cgr.dev/chainguard/minio@sha256:28f164c066f5ed71e8735361910308da83c38782dd239e9a1218f515063a4f9c"
DEF_MC_IMAGE="cgr.dev/chainguard/minio-client@sha256:cc80d38b740d9360db207fea5f07d138f91f18e7c145c82674e7cd75efe49cdb"
# GO-LIVE §4.1: valores comprometidos que no se aceptan en ningún .env.
COMPROMISED_RE='changeme|change-me|minioadmin|dsfgsdfg|ASDFJ|SDFGM'

# ---------------------------------------------------------------- utilidades
info() { printf '==> %s\n' "$*"; }
note() { printf '    %s\n' "$*"; }
warn() { printf 'AVISO: %s\n' "$*" >&2; }
die()  { printf 'ERROR: %s\n' "$*" >&2; exit 1; }
is_tty() { [[ -t 0 ]]; }
confirm() {  # confirm <pregunta>  (--yes => sí; sin TTY => no)
  [[ "$YES" == 1 ]] && return 0
  is_tty || return 1
  local a; printf '%s [s/N] ' "$1"; read -r a || return 1
  [[ "$a" == s || "$a" == S || "$a" == si || "$a" == sí || "$a" == y ]]
}
file_mode()  { if [[ "$(uname -s)" == Darwin ]]; then stat -f '%Lp' "$1"; else stat -c '%a' "$1"; fi; }
file_owner() { if [[ "$(uname -s)" == Darwin ]]; then stat -f '%u' "$1"; else stat -c '%u' "$1"; fi; }
rand_hex() { openssl rand -hex "$1"; }

# S4-04 (ARQ-33): Docker Hub limita las descargas anónimas por IP. Ante `toomanyrequests` en un
# pull (build, up, web) se termina con qué hacer en vez del error crudo del daemon.
DOCKERHUB_LIMIT_RE='toomanyrequests|pull rate limit'
dockerhub_limit_msg() {
  printf 'Límite de descargas de Docker Hub: corre `%s login docker.io` (cuenta gratuita, token de solo lectura) o espera unas horas y repite.' "$ENGINE"
}
hub_guard() {  # hub_guard <comando...>: lo corre tal cual (stdout intacto, stderr también a un log temporal)
  local log rc=0
  log="$(mktemp "${TMPDIR:-/tmp}/condomina-pull.XXXXXX")"
  { "$@" 2>&1 1>&3 3>&- | tee "$log" >&2; } 3>&1 || rc=$?
  if (( rc != 0 )) && grep -qiE "$DOCKERHUB_LIMIT_RE" "$log"; then
    rm -f "$log"
    die "$(dockerhub_limit_msg)"
  fi
  rm -f "$log"
  return "$rc"
}

# ---------------------------------------------------------------- argumentos
CMD=up; MODE=build; GHCR_TAG=""; WEB_DIR=""; RESET=0; YES=0; DRY=0; SAFARI=0
while [[ $# -gt 0 ]]; do
  case "$1" in
    up|down|status) CMD="$1" ;;
    --build) MODE=build ;;
    --images)
      [[ $# -ge 2 ]] || die "--images necesita ghcr:<tag>"
      [[ "$2" == ghcr:* ]] || die "--images solo acepta ghcr:<tag> (p. ej. ghcr:v0.3.0)"
      MODE=ghcr; GHCR_TAG="${2#ghcr:}"; shift ;;
    --images=ghcr:*) MODE=ghcr; GHCR_TAG="${1#--images=ghcr:}" ;;
    --with-web) [[ $# -ge 2 ]] || die "--with-web necesita la ruta del repo del frontend"; WEB_DIR="$2"; shift ;;
    --reset-data) RESET=1 ;;
    --safari-hosts) SAFARI=1 ;;
    --yes) YES=1 ;;
    --dry-run) DRY=1 ;;
    -h|--help) sed -n '2,30p' "$0" | sed 's/^# \{0,1\}//'; exit 0 ;;
    *) die "opción desconocida: $1 (ver --help)" ;;
  esac
  shift
done
if [[ "$MODE" == ghcr ]]; then
  [[ "$GHCR_TAG" =~ ^(v[0-9]+\.[0-9]+\.[0-9]+(-rc[0-9]+)?|sha-[0-9a-f]{7})$ ]] \
    || die "tag de GHCR inválido: '$GHCR_TAG' (esperado vX.Y.Z, vX.Y.Z-rcN o sha-<7>)"
fi
[[ "$PROJECT_NAME" =~ ^[a-z0-9][a-z0-9_-]*$ ]] || die "PROJECT_NAME inválido: '$PROJECT_NAME'"
[[ "$PROJECT_NAME" != condos ]] || die "PROJECT_NAME=condos es el nombre del stack de PRODUCCIÓN; usa otro"
[[ "${SPRING_PROFILES_ACTIVE:-}" != prod ]] || die "SPRING_PROFILES_ACTIVE=prod en tu shell: este script es solo para local"

# ---------------------------------------------------------------- 1. requisitos
check_requirements() {
  info "Requisitos"
  local missing=0
  if ! command -v "$ENGINE" >/dev/null 2>&1; then
    if [[ "$ENGINE" == podman ]]; then
      warn "falta Podman. Instala:  brew install podman && podman machine init --cpus 4 --memory 6144 && podman machine start"
    else warn "falta $ENGINE"; fi
    missing=1
  fi
  if ! command -v openssl >/dev/null 2>&1; then warn "falta openssl (viene con macOS; en Linux: apt install openssl)"; missing=1; fi
  if ! command -v mkcert >/dev/null 2>&1; then warn "falta mkcert. Instala:  brew install mkcert nss"; missing=1; fi
  if ! command -v curl >/dev/null 2>&1; then warn "falta curl"; missing=1; fi
  (( missing == 0 )) || die "instala lo que falta y vuelve a correr deploy/local/up.sh"

  if [[ "$ENGINE" == podman && "$(uname -s)" == Darwin ]]; then
    local st mem
    if ! st="$(podman machine inspect --format '{{.State}}|{{.Resources.Memory}}' 2>/dev/null | head -n1)" || [[ -z "$st" ]]; then
      die "no hay máquina de Podman. Ejecuta:  podman machine init --cpus 4 --memory 6144 && podman machine start"
    fi
    mem="${st#*|}"; st="${st%%|*}"
    [[ "$st" == running || "$st" == Running ]] || die "la máquina de Podman no está iniciada. Ejecuta:  podman machine start"
    [[ "$mem" =~ ^[0-9]+$ ]] || mem=0
    (( mem >= 6144 )) || die "la máquina de Podman tiene ${mem} MB y hacen falta 6144. Ejecuta:  podman machine stop && podman machine set --memory 6144 && podman machine start"
  fi

  # docker-compose ≥ 2.24 (como proveedor de `podman compose`): lo exige `!override` del overlay local,
  # `secrets:` y `depends_on: service_completed_successfully`. podman-compose (Python) no sirve.
  local v
  v="$("$ENGINE" compose version 2>/dev/null | head -n1 || true)"
  local ok_v=0
  if [[ "$v" =~ [Cc]ompose\ version\ v?([0-9]+)\.([0-9]+) ]]; then
    if (( BASH_REMATCH[1] > 2 )) || (( BASH_REMATCH[1] == 2 && BASH_REMATCH[2] >= 24 )); then ok_v=1; fi
  fi
  if (( ok_v == 0 )); then
    die "hace falta docker-compose ≥ 2.24 para '$ENGINE compose' (detectado: '${v:-nada}'). Instala:  brew install docker-compose  (podman compose lo usa solo; si ves podman-compose, desinstálalo: brew uninstall podman-compose)"
  fi
  note "$ENGINE, $(printf '%s' "$v" | sed 's/^.*[Cc]ompose version /compose /'), mkcert, openssl: OK"
}

# ---------------------------------------------------------------- 2. .env local
env_get() {  # env_get <archivo> <CLAVE> -> valor (sin imprimir nada más)
  local line
  line="$(grep -E "^$2=" "$1" 2>/dev/null | tail -n1)" || true
  printf '%s' "${line#*=}"
}
LOCAL_EXTRA_KEYS="MINIO_IMAGE MINIO_MC_IMAGE MINIO_ROOT_USER MINIO_ROOT_PASSWORD"
OPTIONAL_EMPTY_KEYS=" BOOTSTRAP_SUPERADMIN_EMAIL BOOTSTRAP_SUPERADMIN_PASSWORD "
env_keys() {  # claves de la plantilla de prod + las de MinIO local, en orden
  grep -E '^[A-Z0-9_]+=' "$DEPLOY/env.prod.example" | cut -d= -f1
  local k; for k in $LOCAL_EXTRA_KEYS; do echo "$k"; done
}
gen_value() {  # gen_value <CLAVE> <archivo-env> -> valor local nuevo (nunca de prod)
  local f="$2"
  case "$1" in
    IMAGE_PREFIX) echo "ghcr.io/tokko-api/condos" ;;
    WEB_IMAGE) echo "ghcr.io/jolvera70/condos-web" ;;
    MC_IMAGE|MINIO_MC_IMAGE) echo "$DEF_MC_IMAGE" ;;
    MINIO_IMAGE) echo "$DEF_MINIO_IMAGE" ;;
    ACME_EMAIL) echo "local@condomina.localhost" ;;
    APP_CORS_ALLOWED_ORIGINS) echo "https://$APP_HOST:$HTTPS_PORT,http://localhost:8081" ;;
    MONGO_KEYFILE) echo "$KEYFILE" ;;
    MONGO_INITDB_ROOT_USERNAME) echo "root$(rand_hex 4)" ;;
    MONGO_BACKUP_USER) echo "backup$(rand_hex 4)" ;;
    # S5-04 (ARQ-26): un usuario de Mongo por servicio (el compose arma cada URI).
    MONGO_AUTH_API_USER) echo "auth$(rand_hex 4)" ;;
    MONGO_USER_API_USER) echo "user$(rand_hex 4)" ;;
    MONGO_TENANT_API_USER) echo "tenant$(rand_hex 4)" ;;
    MONGO_BOARD_API_USER) echo "board$(rand_hex 4)" ;;
    MONGO_BILLING_API_USER) echo "billing$(rand_hex 4)" ;;
    MONGO_INITDB_ROOT_PASSWORD|MONGO_BACKUP_PASSWORD|MINIO_ROOT_PASSWORD) rand_hex 32 ;;
    MONGO_AUTH_API_PASSWORD|MONGO_USER_API_PASSWORD|MONGO_TENANT_API_PASSWORD|MONGO_BOARD_API_PASSWORD|MONGO_BILLING_API_PASSWORD) rand_hex 32 ;;
    JWT_SECRET) openssl rand -base64 48 | tr -d '\n'; echo ;;
    INTERNAL_AUTH_USER_SECRET|INTERNAL_BOARD_SECRET|INTERNAL_USER_BOARD_SECRET|INTERNAL_BILLING_BOARD_SECRET|INTERNAL_AUTH_TENANT_SECRET|INTERNAL_AUTH_BOARD_SECRET|INTERNAL_AUTH_BILLING_SECRET) rand_hex 32 ;;
    OBJECT_STORAGE) echo minio ;;
    S3_ENDPOINT) echo "http://minio:9000" ;;
    S3_REGION) echo us-east-1 ;;
    S3_BUCKET) echo condos-attachments ;;
    S3_ACCESS_KEY) echo "svc$(rand_hex 8)" ;;
    S3_SECRET_KEY) rand_hex 24 ;;
    S3_PATH_STYLE) echo true ;;
    MINIO_ROOT_USER) echo "root$(rand_hex 8)" ;;
    MAILGUN_API_KEY) echo "local-not-a-key" ;;
    MAILGUN_DOMAIN) echo "local.invalid" ;;
    MAIL_FROM) echo "condomina <no-responder@condomina.localhost>" ;;
    # S12-01: base de los enlaces de los correos (en local no se envían: MAIL_DELIVERY=log del overlay).
    APP_URL) echo "https://$APP_HOST:$HTTPS_PORT" ;;
    # Local usa la cuenta sembrada por el perfil `local`; el bootstrap queda vacío (no hace nada).
    BOOTSTRAP_SUPERADMIN_EMAIL|BOOTSTRAP_SUPERADMIN_PASSWORD) echo "" ;;
    *) return 1 ;;
  esac
}
# Razón por la que un valor existente es inválido para local (vacío = válido).
invalid_reason() {  # invalid_reason <CLAVE> <valor> <archivo>
  local k="$1" v="$2" f="$3"
  if [[ -z "$v" && "$OPTIONAL_EMPTY_KEYS" != *" $k "* ]]; then echo "está vacía"; return; fi
  case "$k" in
    MONGO_KEYFILE) [[ "$v" == "$KEYFILE" ]] || echo "no apunta al keyfile local de este repo" ;;
    MONGO_*_API_USER) [[ "$v" =~ ^[A-Za-z0-9]{4,64}$ ]] || echo "debe ser alfanumérico (4-64)" ;;
    MONGO_*_API_PASSWORD) [[ "$v" =~ ^[A-Za-z0-9]{24,128}$ ]] || echo "debe ser alfanumérica de 24 a 128" ;;
    OBJECT_STORAGE) [[ "$v" == minio ]] || echo "en local debe ser minio" ;;
    S3_ENDPOINT) [[ "$v" == "http://minio:9000" ]] || echo "en local debe ser http://minio:9000" ;;
    MINIO_IMAGE|MINIO_MC_IMAGE) [[ "$v" == *@sha256:* ]] || echo "debe ir fijada por digest" ;;
  esac
}
replace_line() {  # replace_line <archivo> <CLAVE> <valor-nuevo>  (solo esa línea; el resto byte a byte)
  local tmp; tmp="$(mktemp "$1.XXXXXX")"
  K="$2" V="$3" awk 'BEGIN{k=ENVIRON["K"]; v=ENVIRON["V"]} index($0, k "=")==1 {print k "=" v; next} {print}' "$1" > "$tmp"
  chmod 600 "$tmp"; mv "$tmp" "$1"
}
# Devuelve 0 si el .env parece de producción o trae valores comprometidos (y explica cuál, sin valores).
refuse_env() {
  local f="$1" k
  if grep -qE "^[A-Z0-9_]+=.*($COMPROMISED_RE)" "$f"; then
    k="$(grep -E "^[A-Z0-9_]+=.*($COMPROMISED_RE)" "$f" | cut -d= -f1 | tr '\n' ' ')"
    echo "trae valores comprometidos (GO-LIVE §4.1) en: $k"; return 0
  fi
  if grep -qE '^(APP_CORS_ALLOWED_ORIGINS|S3_ENDPOINT|MAILGUN_DOMAIN|ACME_EMAIL)=.*(condosadmin\.site|digitaloceanspaces\.com)' "$f" \
     || grep -qE '^MONGO_KEYFILE=/opt/condos' "$f" || grep -qE '^SPRING_PROFILES_ACTIVE=prod' "$f"; then
    echo "parece un .env de PRODUCCIÓN (condosadmin.site, Spaces o /opt/condos): nunca se reutilizan secretos de prod"; return 0
  fi
  return 1
}
ensure_env() {  # ensure_env <archivo>  (en --dry-run se llama con una copia temporal)
  local f="$1" k v why added="" stamp
  info ".env local ($( [[ "$f" == "$ENV_FILE" ]] && echo "${ENV_FILE#"$ROOT"/}" || echo "copia temporal: --dry-run"))"
  if [[ -e "$f" ]]; then
    [[ "$(file_owner "$f")" == "$(id -u)" ]] || die "$f es de otro usuario (uid $(file_owner "$f")): no se usa"
    if [[ "$(file_mode "$f")" != 600 ]]; then warn "$f tenía permisos $(file_mode "$f"); se corrigen a 600"; chmod 600 "$f"; fi
  else
    printf '# Condomina — .env LOCAL (S3-11). Lo genera deploy/local/up.sh. Fuera de git, chmod 600.\n# Nunca copies aquí valores de producción.\n' > "$f"
    chmod 600 "$f"
  fi
  local why_refuse
  if why_refuse="$(refuse_env "$f")"; then die "el .env $why_refuse. Corrígelo a mano o bórralo para generar uno nuevo."; fi

  stamp="# agregado por up.sh $(date +%Y-%m-%dT%H:%M:%S%z)"
  for k in $(env_keys); do
    grep -qE "^$k=" "$f" && continue
    gen_value "$k" "$f" >/dev/null || die "up.sh no sabe generar $k (nueva en deploy/env.prod.example): agrégala a gen_value"
    [[ -n "$added" ]] || printf '%s\n' "$stamp" >> "$f"
    v="$(gen_value "$k" "$f")"
    printf '%s=%s\n' "$k" "$v" >> "$f"
    added="$added $k"
  done
  if [[ -n "$added" ]]; then note "claves agregadas (solo nombres):$added"; else note "completo; no se agregó nada"; fi

  # Valores existentes inválidos para local: se reemplazan SOLO con permiso explícito.
  for k in $(env_keys); do
    v="$(env_get "$f" "$k")"
    why="$(invalid_reason "$k" "$v" "$f")"
    [[ -n "$why" ]] || continue
    if [[ "$DRY" == 1 ]]; then warn "$k $why (se preguntaría si reemplazarla)"; continue; fi
    is_tty || die "$k $why. Sin terminal no se cambia un valor existente: corrígelo en $f o corre up.sh en una terminal."
    if confirm "$k $why. ¿Reemplazarla por un valor local nuevo?"; then
      replace_line "$f" "$k" "$(gen_value "$k" "$f")"; note "reemplazada: $k"
    else die "$k $why: no se puede seguir"; fi
  done
}

# ---------------------------------------------------------------- 3. keyfile y certificados
ensure_keyfile() {
  mkdir -p "$SECRETS"; chmod 700 "$SECRETS"
  if [[ ! -f "$KEYFILE" ]]; then
    openssl rand -base64 756 > "$KEYFILE"; note "keyfile de Mongo generado (deploy/local/secrets/mongo-keyfile, 400)"
  fi
  # 400 = lo que exige mongod; el contenedor lo copia a /tmp con dueño 999 (ver docker-compose.prod.yml),
  # así funciona igual en Podman rootless (uid mapeados) y en Docker.
  [[ "$(file_mode "$KEYFILE")" == 400 ]] || chmod 400 "$KEYFILE"
}
CERT="$CERTS/condomina.localhost.pem"; CERT_KEY="$CERTS/condomina.localhost-key.pem"
# ¿La CA de mkcert ya está instalada? Sin ejecutar `mkcert -install` (que la instalaría sin aviso).
ca_trusted() {
  local ca="$1/rootCA.pem" fp
  [[ -f "$ca" ]] || return 1
  if [[ "$(uname -s)" == Darwin ]]; then
    fp="$(openssl x509 -noout -fingerprint -sha1 -in "$ca" | cut -d= -f2 | tr -d ':')"
    security find-certificate -a -Z /Library/Keychains/System.keychain 2>/dev/null | grep -qi "SHA-1 hash: $fp"
  else
    # Linux: mkcert la copia a la carpeta de CAs del sistema con este prefijo.
    ls /usr/local/share/ca-certificates/mkcert_development_CA_*.crt /etc/pki/ca-trust/source/anchors/mkcert_development_CA_*.pem >/dev/null 2>&1
  fi
}
ensure_certs() {
  local caroot; caroot="$(mkcert -CAROOT)"
  mkdir -p "$CERTS"; chmod 700 "$CERTS"
  if [[ -f "$CERT" && -f "$CERT_KEY" && -f "$caroot/rootCA.pem" ]] \
     && openssl verify -CAfile "$caroot/rootCA.pem" "$CERT" >/dev/null 2>&1; then
    note "certificado local vigente ($API_HOST, $APP_HOST)"
  else
    if ! ca_trusted "$caroot"; then
      warn "mkcert va a instalar su CA local en el almacén de confianza de este equipo (Llavero en macOS; puede pedir tu contraseña)."
      warn "La llave de la CA ($caroot/rootCA-key.pem) NUNCA debe salir de este equipo ni compartirse."
      confirm "¿Instalar la CA local de mkcert?" || die "sin la CA de mkcert el navegador mostrará ERR_CERT_AUTHORITY_INVALID. Corre de nuevo y acepta (o usa --yes)."
      mkcert -install
    fi
    # SOLO nombres *.condomina.localhost: nunca un dominio real (la CA podría interceptarlo en este equipo).
    mkcert -cert-file "$CERT" -key-file "$CERT_KEY" "$API_HOST" "$APP_HOST" '*.condomina.localhost' >/dev/null 2>&1 \
      || die "mkcert no pudo generar el certificado"
    note "certificado generado para $API_HOST y $APP_HOST"
  fi
  chmod 600 "$CERT_KEY"; chmod 644 "$CERT"
}

# ---------------------------------------------------------------- compose
COMPOSE_FILES=(-f "$DEPLOY/docker-compose.prod.yml" -f "$DEPLOY/docker-compose.minio.yml" -f "$HERE/docker-compose.local.yml")
PROFILE_ARGS=()
DC_ENV_FILE="$ENV_FILE"
dc() { "$ENGINE" compose --project-name "$PROJECT_NAME" --env-file "$DC_ENV_FILE" "${COMPOSE_FILES[@]}" ${PROFILE_ARGS[@]+"${PROFILE_ARGS[@]}"} "$@"; }
export PROJECT_NAME
set_images() {
  if [[ "$MODE" == ghcr ]]; then
    export IMAGE_PREFIX="ghcr.io/tokko-api/condos" API_TAG="$GHCR_TAG"
  else
    export IMAGE_PREFIX="localhost/condos" API_TAG="local"
    COMPOSE_FILES+=(-f "$HERE/docker-compose.build.yml")
  fi
  if [[ -n "$WEB_DIR" ]]; then
    export WEB_IMAGE="localhost/condos-web" WEB_TAG="local"
    PROFILE_ARGS=(--profile web)
  else
    # La web no se levanta sin --with-web (perfil `web`); estos valores solo satisfacen la interpolación.
    export WEB_IMAGE="${WEB_IMAGE_LOCAL:-docker.io/library/nginx}" WEB_TAG="${WEB_TAG_LOCAL:-1.27-alpine}"
  fi
}

ghcr_login() {
  if "$ENGINE" login --get-login ghcr.io >/dev/null 2>&1; then note "sesión de GHCR ya iniciada"; return 0; fi
  if ! command -v security >/dev/null 2>&1; then
    warn "sin Llavero (no es macOS): si los paquetes de GHCR son privados, inicia sesión tú:  $ENGINE login ghcr.io --password-stdin"
    return 0
  fi
  local user
  user="${GHCR_USER:-$(security find-generic-password -s condomina-ghcr 2>/dev/null | sed -n 's/^ *"acct"<blob>="\(.*\)"$/\1/p')}"
  if [[ -z "$user" ]]; then
    warn "no hay token de GHCR en el Llavero (servicio condomina-ghcr). Si los paquetes son privados, ver README §GHCR."
    return 0
  fi
  # El token va del Llavero a podman por una tubería: nunca en argv, en una variable ni en disco.
  set +x
  security find-generic-password -s condomina-ghcr -w | "$ENGINE" login ghcr.io -u "$user" --password-stdin >/dev/null \
    || die "falló el login en GHCR con el token del Llavero (¿venció? ver README §GHCR)"
  note "sesión de GHCR iniciada como $user (se guarda en el auth.json de $ENGINE; 'podman logout ghcr.io' la borra)"
}

# ---------------------------------------------------------------- 4. Mongo vs. volumen
mongo_fingerprint() {  # sha256(sal + usuario + contraseña) sin pasar secretos por argv
  local salt="$1"
  { printf '%s\n' "$salt"; env_get "$ENV_FILE" MONGO_INITDB_ROOT_USERNAME; printf '\n'; env_get "$ENV_FILE" MONGO_INITDB_ROOT_PASSWORD; } \
    | openssl dgst -sha256 -r | cut -d' ' -f1
}
MONGO_MSG="El volumen de Mongo se creó con otra contraseña. Opciones: restaurar el .env anterior o \`up.sh --reset-data\` (borra los datos locales)"
mongo_preflight() {
  info "Mongo: credenciales del .env contra el volumen (antes de crear las APIs)"
  local vol="${PROJECT_NAME}_mongo_data" existed=0 salt want out i cid
  "$ENGINE" volume inspect "$vol" >/dev/null 2>&1 && existed=1
  if (( existed )) && [[ -f "$FINGERPRINT" ]]; then
    salt="$(cut -d: -f1 "$FINGERPRINT")"; want="$(cut -d: -f2 "$FINGERPRINT")"
    [[ "$(mongo_fingerprint "$salt")" == "$want" ]] || die "$MONGO_MSG"
  fi
  hub_guard dc up -d --no-deps mongo >/dev/null
  for i in $(seq 1 60); do
    # `compose exec` se cuelga con Podman + docker-compose (S3-21): se usa el exec del motor directo, sin stdin.
    cid="$("$ENGINE" ps -q --filter "label=com.docker.compose.project=${PROJECT_NAME}" --filter "label=com.docker.compose.service=mongo" | head -n1)"
    out="$( [[ -n "$cid" ]] && "$ENGINE" exec "$cid" sh -c 'mongosh --quiet --norc -u "$MONGO_INITDB_ROOT_USERNAME" -p "$MONGO_INITDB_ROOT_PASSWORD" --authenticationDatabase admin --eval "db.adminCommand({ping:1}).ok"' </dev/null 2>&1 || true)"
    if [[ "$out" == *"Authentication failed"* ]] && (( existed )); then
      dc stop mongo >/dev/null 2>&1 || true
      die "$MONGO_MSG"
    fi
    [[ "$(printf '%s' "$out" | tail -n1 | tr -d '\r ')" == 1 ]] && break
    (( i < 60 )) || { "$ENGINE" logs --tail 40 "$(dc ps -q mongo)" >&2 || true; die "Mongo no respondió en 180 s"; }
    sleep 3
  done
  if [[ ! -f "$FINGERPRINT" ]] || (( ! existed )); then
    salt="$(rand_hex 16)"; printf '%s:%s\n' "$salt" "$(mongo_fingerprint "$salt")" > "$FINGERPRINT"; chmod 600 "$FINGERPRINT"
  fi
  note "credenciales de Mongo OK (volumen $( (( existed )) && echo existente || echo nuevo))"
}

# ---------------------------------------------------------------- --reset-data
reset_data() {
  info "--reset-data: borrar los datos LOCALES de $PROJECT_NAME"
  [[ -n "$PROJECT_NAME" && "$PROJECT_NAME" != condos ]] || die "PROJECT_NAME vacío o de producción: no se borra nada"
  [[ ! -e /opt/condos/.env ]] || die "este equipo tiene /opt/condos/.env (producción): --reset-data se niega a correr aquí"
  if [[ -f "$ENV_FILE" ]] && refuse_env "$ENV_FILE" >/dev/null; then die "el .env parece de producción: --reset-data se niega"; fi
  local vols
  vols="$("$ENGINE" volume ls --format '{{.Name}}' | grep -E "^${PROJECT_NAME}_" || true)"
  if [[ -z "$vols" ]]; then note "no hay volúmenes de $PROJECT_NAME"; rm -f "$FINGERPRINT"; return 0; fi
  note "se borrarán SOLO estos volúmenes:"; printf '      %s\n' $vols
  is_tty || die "--reset-data necesita una terminal para confirmar (no se borró nada)"
  local a; printf 'Escribe BORRAR para confirmar: '; IFS= read -r a || a=""
  [[ "$a" == BORRAR ]] || die "confirmación distinta de BORRAR: no se borró nada"
  dc --profile web down --remove-orphans >/dev/null 2>&1 || true
  local v; for v in $vols; do "$ENGINE" volume rm "$v" >/dev/null; note "borrado $v"; done
  rm -f "$FINGERPRINT"
}

# ---------------------------------------------------------------- 5. arranque y espera
wait_healthy() {
  info "Esperando healthchecks (hasta ${WAIT_TIMEOUT} s)"
  local deadline=$((SECONDS + WAIT_TIMEOUT)) line name state health code pending failed
  while :; do
    pending=0; failed=""
    while IFS='|' read -r name state health code; do
      [[ -n "$name" ]] || continue
      case "$state|$health" in
        running\|healthy|running\|) ;;
        exited\|*) if [[ "$name" == *minio-init* && "$code" == 0 ]]; then :; else failed="$name"; fi ;;
        dead\|*) failed="$name" ;;
        *) pending=1 ;;
      esac
    done < <(dc ps -a --format '{{.Name}}|{{.State}}|{{.Health}}|{{.ExitCode}}' 2>/dev/null)
    if [[ -n "$failed" ]]; then
      warn "el contenedor $failed falló. Últimas 40 líneas:"; "$ENGINE" logs --tail 40 "$failed" >&2 || true
      die "arranque fallido ($failed)"
    fi
    (( pending == 0 )) && break
    if (( SECONDS >= deadline )); then
      dc ps -a >&2 || true
      line="$(dc ps -a --format '{{.Name}}|{{.Health}}' | grep -v '|healthy$' | grep -v minio-init | head -n1 | cut -d'|' -f1)"
      [[ -z "$line" ]] || { warn "últimas 40 líneas de $line:"; "$ENGINE" logs --tail 40 "$line" >&2 || true; }
      die "timeout esperando los healthchecks"
    fi
    sleep 5
  done
  note "todos los servicios sanos"
}
smoke_https() {
  local ca code; ca="$(mkcert -CAROOT)/rootCA.pem"
  code="$(curl -sS -o /dev/null -w '%{http_code}' --cacert "$ca" --resolve "$API_HOST:$HTTPS_PORT:127.0.0.1" \
    -H 'Content-Type: application/json' --data '{"email":"superadmin@system.local","password":"changeme"}' \
    "https://$API_HOST:$HTTPS_PORT/condos/api/auth/login" 2>/dev/null || true)"
  if [[ "$code" == 200 ]]; then note "HTTPS con el certificado de mkcert y login del perfil local: 200"
  else warn "login por HTTPS respondió '$code' (esperado 200): revisa 'up.sh status' y los logs de auth-api"; fi
  if curl -sS -I --cacert "$ca" --resolve "$API_HOST:$HTTPS_PORT:127.0.0.1" "https://$API_HOST:$HTTPS_PORT/condos/api/auth/ping" 2>/dev/null \
     | grep -qi '^strict-transport-security'; then warn "el gateway local está enviando HSTS (no debería)"; fi
}
summary() {
  cat <<EOF

Listo. Entorno local "$PROJECT_NAME" ($([[ "$MODE" == ghcr ]] && echo "imágenes ghcr:$GHCR_TAG" || echo "build local")):
  API    https://$API_HOST:$HTTPS_PORT/condos/api        (solo 127.0.0.1)
EOF
  if [[ -n "$WEB_DIR" ]]; then echo "  Web    https://$APP_HOST:$HTTPS_PORT"
  else cat <<EOF
  Web    no se levantó. Opción rápida (Expo en modo dev, CORS ya permitido para http://localhost:8081):
           cd <repo-frontend> && EXPO_PUBLIC_API_BASE=https://$API_HOST:$HTTPS_PORT/condos/api npx expo start --web
         o la web empaquetada:  deploy/local/up.sh --with-web <repo-frontend>
EOF
  fi
  cat <<EOF
  MinIO  sin consola (MINIO_BROWSER=off, igual que prod); solo en la red interna.
  Cuenta del perfil local: superadmin@system.local / changeme  (solo en este equipo; nunca en prod)
  Estado: deploy/local/up.sh status   ·   Detener: deploy/local/up.sh down  (no borra datos)
EOF
}

safari_hosts() {
  if grep -qE "^127\.0\.0\.1[[:space:]].*$API_HOST" /etc/hosts && grep -qE "^127\.0\.0\.1[[:space:]].*$APP_HOST" /etc/hosts; then
    note "/etc/hosts ya tiene $API_HOST y $APP_HOST"; return 0
  fi
  confirm "Safari no resuelve *.localhost solo. ¿Agregar '127.0.0.1 $API_HOST $APP_HOST' a /etc/hosts (pide sudo)?" || { note "omitido"; return 0; }
  printf '127.0.0.1 %s %s   # condomina local (up.sh)\n' "$API_HOST" "$APP_HOST" | sudo tee -a /etc/hosts >/dev/null
  note "agregado a /etc/hosts"
}

# ================================================================ main
case "$CMD" in
  status)
    DC_ENV_FILE="$ENV_FILE"; [[ -f "$ENV_FILE" ]] || die "no hay $ENV_FILE: corre primero deploy/local/up.sh"
    set_images; dc --profile web ps -a; exit 0 ;;
  down)
    [[ -f "$ENV_FILE" ]] || die "no hay $ENV_FILE: no hay nada que detener"
    set_images; info "Deteniendo $PROJECT_NAME (los volúmenes se conservan)"
    dc --profile web down --remove-orphans; exit 0 ;;
esac

check_requirements
set_images

if [[ "$DRY" == 1 ]]; then
  tmp="$(mktemp -d "${TMPDIR:-/tmp}/condomina-dry.XXXXXX")"; trap 'rm -rf "$tmp"' EXIT
  if [[ -f "$ENV_FILE" ]]; then cp -p "$ENV_FILE" "$tmp/.env"; fi
  ensure_env "$tmp/.env"
  DC_ENV_FILE="$tmp/.env"
  info "Validando compose (prod + MinIO + overlay local$([[ "$MODE" == build ]] && echo " + build"))"
  dc config -q
  info "Plan (--dry-run; no se cambió nada)"
  note "proyecto: $PROJECT_NAME · imágenes: $IMAGE_PREFIX-*:$API_TAG · web: $([[ -n "$WEB_DIR" ]] && echo "$WEB_DIR" || echo no)"
  note "keyfile: $([[ -f "$KEYFILE" ]] && echo existe || echo 'se generaría') · certificado: $([[ -f "$CERT" ]] && echo existe || echo 'se generaría con mkcert')"
  note "reset-data: $([[ "$RESET" == 1 ]] && echo 'sí (pediría BORRAR)' || echo no) · GHCR login: $([[ "$MODE" == ghcr ]] && echo 'sí, si hace falta' || echo no)"
  note "pasos: [build] -> mongo solo + prueba de contraseña -> up -d -> healthchecks -> login por HTTPS"
  exit 0
fi

[[ "$RESET" == 0 ]] || reset_data
ensure_env "$ENV_FILE"
ensure_keyfile
info "Certificado local (mkcert)"
ensure_certs
[[ "$SAFARI" == 0 ]] || safari_hosts
dc config -q

if [[ "$MODE" == ghcr ]]; then
  info "Imágenes de GHCR ($GHCR_TAG)"; ghcr_login
  hub_guard dc pull --quiet auth-api user-api tenant-api board-api billing-api
else
  info "Compilando las APIs (Dockerfile común; la caché de Maven acelera la 2.ª vez)"
  hub_guard dc build auth-api user-api tenant-api board-api billing-api
fi
if [[ -n "$WEB_DIR" ]]; then
  [[ -f "$WEB_DIR/Dockerfile" && -f "$WEB_DIR/package.json" ]] || die "--with-web: $WEB_DIR no parece el repo del frontend"
  info "Construyendo la web contra la API local"
  hub_guard "$ENGINE" build --build-arg "EXPO_PUBLIC_API_BASE=https://$API_HOST:$HTTPS_PORT/condos/api" -t "$WEB_IMAGE:$WEB_TAG" "$WEB_DIR"
fi

mongo_preflight
# S5-04 (ARQ-26): usuarios de Mongo por servicio también en un volumen EXISTENTE (idempotente; sin argv).
info "Mongo: usuarios por servicio (deploy/mongo/migrate-users.sh)"
# shellcheck source=../mongo/migrate-users.sh
source "$DEPLOY/mongo/migrate-users.sh"
mongo_migrate_users dc | sed 's/^/    /' || die "no se pudieron crear/actualizar los usuarios de Mongo por servicio"
info "Levantando $PROJECT_NAME"
hub_guard dc up -d --no-build --remove-orphans
wait_healthy
smoke_https
summary
