#!/usr/bin/env bash
# S9-04: valida un .env de PRODUCCIÓN antes de levantar el stack (lo llama deploy.sh; también a mano).
#
#   deploy/check-env.sh [ruta/.env]        (por omisión: $ENV_FILE o /opt/condos/.env)
#
# Comprueba, SIN imprimir ningún valor (solo nombres de variables):
#   1. que estén todas las variables obligatorias (las de docker-compose.prod.yml + MC_IMAGE/OBJECT_STORAGE,
#      y las de MinIO si OBJECT_STORAGE=minio);
#   2. que ninguna sea un valor de ejemplo o de desarrollo (placeholders <...> de env.prod.example, "changeme",
#      "example", "minioadmin", relleno de baja entropía, CORS con localhost/http, etc.);
#   3. longitudes mínimas de cada secreto;
#   4. que ningún secreto se repita entre servicios (cada par usa el suyo).
# Sale con 0 si todo está bien y con 1 si hay algún error (lista todos los errores, no solo el primero).
# No ejecuta el .env (no hace `source`): lo lee línea por línea. Compatible con bash 3.2 (pruebas en macOS).
set -uo pipefail

ENV_PATH="${1:-${ENV_FILE:-/opt/condos/.env}}"
ERRORS=0
err()  { printf '  ERROR %s\n' "$*" >&2; ERRORS=$((ERRORS + 1)); }
note() { printf '  AVISO %s\n' "$*" >&2; }

if [[ ! -f "$ENV_PATH" ]]; then
  printf 'check-env: no existe %s\n' "$ENV_PATH" >&2
  exit 1
fi

# Último valor de KEY en el .env (como docker compose); sin comillas envolventes.
val() {
  local v
  v="$(grep -E "^$1=" "$ENV_PATH" | tail -n1 | cut -d= -f2-)"
  v="${v%$'\r'}"
  if [[ "$v" == \"*\" || "$v" == \'*\' ]]; then v="${v:1:${#v}-2}"; fi
  printf '%s' "$v"
}
lower() { printf '%s' "$1" | tr '[:upper:]' '[:lower:]'; }
distinct_chars() { printf '%s' "$1" | fold -w1 | sort -u | wc -l | tr -d ' '; }

# ---------------------------------------------------------------- 1. obligatorias
# Secretos: NOMBRE:longitud mínima. Todos deben ser distintos entre sí (punto 4).
SECRETS="JWT_SECRET:44
INTERNAL_AUTH_USER_SECRET:32
INTERNAL_BOARD_SECRET:32
INTERNAL_USER_BOARD_SECRET:32
INTERNAL_BILLING_BOARD_SECRET:32
INTERNAL_AUTH_TENANT_SECRET:32
INTERNAL_AUTH_BOARD_SECRET:32
INTERNAL_AUTH_BILLING_SECRET:32
MONGO_INITDB_ROOT_PASSWORD:24
MONGO_BACKUP_PASSWORD:24
MONGO_AUTH_API_PASSWORD:24
MONGO_USER_API_PASSWORD:24
MONGO_TENANT_API_PASSWORD:24
MONGO_BOARD_API_PASSWORD:24
MONGO_BILLING_API_PASSWORD:24
S3_SECRET_KEY:20
MAILGUN_API_KEY:20"
OTHERS="IMAGE_PREFIX WEB_IMAGE MC_IMAGE ACME_EMAIL APP_CORS_ALLOWED_ORIGINS MONGO_KEYFILE
MONGO_INITDB_ROOT_USERNAME MONGO_BACKUP_USER MONGO_AUTH_API_USER MONGO_USER_API_USER MONGO_TENANT_API_USER
MONGO_BOARD_API_USER MONGO_BILLING_API_USER OBJECT_STORAGE S3_ENDPOINT S3_REGION S3_BUCKET S3_ACCESS_KEY
MAILGUN_DOMAIN MAIL_FROM APP_URL"

STORAGE="$(val OBJECT_STORAGE)"
case "$STORAGE" in
  spaces) ;;
  minio)
    SECRETS="$SECRETS
MINIO_ROOT_PASSWORD:24"
    OTHERS="$OTHERS MINIO_IMAGE MINIO_MC_IMAGE MINIO_ROOT_USER" ;;
  *) err "OBJECT_STORAGE debe ser 'spaces' o 'minio'" ;;
esac
# Opcional: si está, es un secreto más (se borra tras el primer login del superadmin, GO-LIVE).
if [[ -n "$(val BOOTSTRAP_SUPERADMIN_PASSWORD)" ]]; then
  SECRETS="$SECRETS
BOOTSTRAP_SUPERADMIN_PASSWORD:12"
  note "BOOTSTRAP_SUPERADMIN_PASSWORD sigue en el .env: bórralo tras el primer login del superadmin"
fi

for k in $OTHERS; do
  [[ -n "$(val "$k")" ]] || err "$k falta o está vacía"
done

# ---------------------------------------------------------------- 2. valores de ejemplo / dev
# Placeholders de env.prod.example y valores típicos de desarrollo o de prueba.
BAD_WORDS="changeme change-me changeit example placeholder minioadmin password secret dev-only devsecret
not-a-key notakey todo xxxx 123456 qwerty localhost ci.invalid"
is_example() {  # is_example <valor> -> 0 si parece de ejemplo/dev
  local v lv w
  v="$1"; lv="$(lower "$v")"
  [[ "$v" == *"<"* || "$v" == *">"* ]] && return 0
  for w in $BAD_WORDS; do [[ "$lv" == *"$w"* ]] && return 0; done
  return 1
}
for k in $OTHERS; do
  v="$(val "$k")"
  [[ -n "$v" ]] || continue
  case "$k" in
    MAIL_FROM) ;;  # S12-01: admite "Nombre <correo>"; se valida abajo
    ACME_EMAIL|MONGO_KEYFILE|S3_ENDPOINT|APP_CORS_ALLOWED_ORIGINS|APP_URL) [[ "$v" == *"<"* || "$v" == *">"* ]] && err "$k es un placeholder de ejemplo" ;;
    *) is_example "$v" && err "$k tiene un valor de ejemplo o de desarrollo" ;;
  esac
done

# Formatos que no son secretos
[[ "$(val ACME_EMAIL)" =~ ^[^@[:space:]]+@[^@[:space:]]+\.[A-Za-z]{2,}$ ]] || err "ACME_EMAIL no es un correo válido"
# S12-01: remitente "correo" o "Nombre <correo>"; enlaces de los correos solo a https://host exacto de producción.
mf="$(val MAIL_FROM)"
if [[ -n "$mf" ]]; then
  [[ "$mf" =~ ^[^@[:space:]\<\>]+@[^@[:space:]\<\>]+\.[A-Za-z]{2,}$ || "$mf" =~ ^[^\<\>@]+\ \<[^@[:space:]\<\>]+@[^@[:space:]\<\>]+\.[A-Za-z]{2,}\>$ ]] \
    || err "MAIL_FROM debe ser correo@dominio o \"Nombre <correo@dominio>\""
  is_example "${mf//[<>]/}" && err "MAIL_FROM tiene un valor de ejemplo o de desarrollo"
fi
au="$(val APP_URL)"
if [[ -n "$au" ]]; then
  [[ "$au" =~ ^https://[A-Za-z0-9.-]+$ ]] || err "APP_URL debe ser https://host exacto (sin ruta, puerto ni / final)"
  case "$(lower "$au")" in *localhost*|*127.0.0.1*|*.local|*.invalid) err "APP_URL apunta a un host de desarrollo" ;; esac
fi
cors="$(val APP_CORS_ALLOWED_ORIGINS)"
IFS=',' read -r -a origins <<<"$cors"
for o in "${origins[@]}"; do
  o="${o// /}"
  [[ "$o" =~ ^https://[A-Za-z0-9.-]+$ ]] || err "APP_CORS_ALLOWED_ORIGINS: cada origen debe ser https://host exacto (sin *, http ni puertos)"
  case "$(lower "$o")" in *localhost*|*127.0.0.1*|*.local|*.invalid) err "APP_CORS_ALLOWED_ORIGINS incluye un origen de desarrollo" ;; esac
done
for k in MC_IMAGE MINIO_IMAGE MINIO_MC_IMAGE; do
  v="$(val "$k")"
  [[ -z "$v" ]] && continue
  [[ "$v" == *@sha256:* && "$v" != *"<"* ]] || err "$k debe ir fijada por digest (@sha256:...)"
done
if [[ "$STORAGE" == spaces ]]; then
  [[ "$(val S3_ENDPOINT)" =~ ^https:// ]] || err "S3_ENDPOINT debe ser https:// con OBJECT_STORAGE=spaces"
fi
kf="$(val MONGO_KEYFILE)"
if [[ -n "$kf" && "$kf" != *"<"* ]]; then
  [[ -f "$kf" ]] || err "MONGO_KEYFILE no apunta a un archivo existente"
fi
# Usuarios de Mongo por servicio: alfanuméricos y distintos (misma regla que lib.sh, S5-04).
seen=" "
for s in AUTH USER TENANT BOARD BILLING; do
  u="$(val "MONGO_${s}_API_USER")"
  [[ -z "$u" ]] && continue
  [[ "$u" =~ ^[A-Za-z0-9]{4,64}$ ]] || err "MONGO_${s}_API_USER debe ser alfanumérico de 4 a 64"
  [[ "$seen" == *" $u "* ]] && err "MONGO_${s}_API_USER repite el usuario de otro servicio"
  seen="$seen$u "
done

# ---------------------------------------------------------------- 3. secretos: longitud y entropía
NAMES=""
while IFS=: read -r k min; do
  [[ -n "$k" ]] || continue
  v="$(val "$k")"
  if [[ -z "$v" ]]; then err "$k falta o está vacía"; continue; fi
  NAMES="$NAMES $k"
  if is_example "$v"; then err "$k tiene un valor de ejemplo o de desarrollo"; continue; fi
  (( ${#v} >= min )) || err "$k es demasiado corta (mínimo $min caracteres)"
  (( $(distinct_chars "$v") >= 8 )) || err "$k tiene muy poca variedad de caracteres (¿relleno de prueba?)"
done <<<"$SECRETS"
case "$(val MONGO_INITDB_ROOT_PASSWORD)$(val MONGO_BACKUP_PASSWORD)" in
  *[!A-Za-z0-9]*) err "MONGO_INITDB_ROOT_PASSWORD / MONGO_BACKUP_PASSWORD: solo alfanuméricos (van en URIs; openssl rand -hex)" ;;
esac

# ---------------------------------------------------------------- 4. sin secretos repetidos
# Se comparan huellas SHA-256 (nunca los valores) y se informa solo el par de nombres.
hash_of() { printf '%s' "$1" | { sha256sum 2>/dev/null || shasum -a 256; } | cut -d' ' -f1; }
pairs=""
for k in $NAMES; do pairs="$pairs$(hash_of "$(val "$k")") $k
"; done
dups="$(printf '%s' "$pairs" | sort | awk 'NF==2 { if ($1 == prev) print prevk " = " $2; prev = $1; prevk = $2 }')"
if [[ -n "$dups" ]]; then
  while IFS= read -r d; do err "secreto repetido entre servicios: $d"; done <<<"$dups"
fi

if (( ERRORS > 0 )); then
  printf 'check-env: %s error(es) en %s. Corrige el .env (GO-LIVE ★1 / §4) y vuelve a correr.\n' "$ERRORS" "$ENV_PATH" >&2
  exit 1
fi
printf 'check-env: OK (%s)\n' "$ENV_PATH" >&2
exit 0
