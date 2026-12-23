#!/usr/bin/env bash
# S9-04: pruebas de deploy/check-env.sh (Linux y macOS, bash 3.2). Valores generados al vuelo: nada fijo en git.
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
CHECK="$HERE/../check-env.sh"
TMP="$(mktemp -d)"; trap 'rm -rf "$TMP"' EXIT
FAILS=0
ok()  { printf '  OK    %s\n' "$*"; }
bad() { printf '  FALLA %s\n' "$*"; FAILS=$((FAILS + 1)); }
r()   { openssl rand -hex "$1"; }

touch "$TMP/mongo-keyfile"
good_env() {
  cat <<EOV
IMAGE_PREFIX=ghcr.io/tokko-api/condos
WEB_IMAGE=ghcr.io/jolvera70/condos-web
MC_IMAGE=cgr.dev/chainguard/minio-client@sha256:$(r 32)
ACME_EMAIL=ops@condosadmin.site
APP_CORS_ALLOWED_ORIGINS=https://condosadmin.site,https://www.condosadmin.site
MONGO_KEYFILE=$TMP/mongo-keyfile
MONGO_INITDB_ROOT_USERNAME=root$(r 4)
MONGO_INITDB_ROOT_PASSWORD=$(r 32)
MONGO_BACKUP_USER=backup$(r 4)
MONGO_BACKUP_PASSWORD=$(r 32)
MONGO_AUTH_API_USER=auth$(r 4)
MONGO_AUTH_API_PASSWORD=$(r 32)
MONGO_USER_API_USER=user$(r 4)
MONGO_USER_API_PASSWORD=$(r 32)
MONGO_TENANT_API_USER=tenant$(r 4)
MONGO_TENANT_API_PASSWORD=$(r 32)
MONGO_BOARD_API_USER=board$(r 4)
MONGO_BOARD_API_PASSWORD=$(r 32)
MONGO_BILLING_API_USER=billing$(r 4)
MONGO_BILLING_API_PASSWORD=$(r 32)
JWT_SECRET=$(openssl rand -base64 48 | tr -d '\n')
INTERNAL_AUTH_USER_SECRET=$(r 32)
INTERNAL_BOARD_SECRET=$(r 32)
INTERNAL_USER_BOARD_SECRET=$(r 32)
INTERNAL_BILLING_BOARD_SECRET=$(r 32)
INTERNAL_AUTH_TENANT_SECRET=$(r 32)
INTERNAL_AUTH_BOARD_SECRET=$(r 32)
INTERNAL_AUTH_BILLING_SECRET=$(r 32)
OBJECT_STORAGE=spaces
S3_ENDPOINT=https://nyc3.digitaloceanspaces.com
S3_REGION=nyc3
S3_BUCKET=condos-attachments-prod
S3_ACCESS_KEY=DO$(r 10)
S3_SECRET_KEY=$(r 20)
S3_PATH_STYLE=false
MAILGUN_API_KEY=$(r 24)
MAILGUN_DOMAIN=mg.condosadmin.site
MAIL_FROM=condomina <no-responder@condosadmin.site>
APP_URL=https://condosadmin.site
EOV
}
set_var() {  # set_var <archivo> <KEY> <valor>: reemplaza o agrega
  grep -vE "^$2=" "$1" >"$1.tmp" || true
  printf '%s=%s\n' "$2" "$3" >>"$1.tmp"; mv "$1.tmp" "$1"
}
del_var() { grep -vE "^$2=" "$1" >"$1.tmp" || true; mv "$1.tmp" "$1"; }
val_of() { grep -E "^$2=" "$1" | tail -n1 | cut -d= -f2-; }

# run <descripción> <exit esperado> <archivo> [texto que debe aparecer]
run() {
  local out rc=0
  out="$(bash "$CHECK" "$3" 2>&1)" || rc=$?
  if [[ "$rc" != "$2" ]]; then bad "$1: exit $rc (esperado $2): $out"; return; fi
  if [[ -n "${4:-}" && "$out" != *"$4"* ]]; then bad "$1: falta \"$4\" en la salida: $out"; return; fi
  # Nunca imprime valores: ningún valor de más de 8 caracteres del .env aparece en la salida.
  local line v
  while IFS= read -r line; do
    v="${line#*=}"
    if [[ ${#v} -gt 8 && "$out" == *"$v"* && "$v" != *condosadmin.site* && "$v" != ghcr.io/* && "$v" != https://* && "$v" != /* ]]; then
      bad "$1: la salida contiene el valor de ${line%%=*}"; return
    fi
  done <"$3"
  ok "$1"
}

E="$TMP/.env"
good_env >"$E"; run "un .env de prod completo y nuevo pasa" 0 "$E" "check-env: OK"

good_env >"$E"; del_var "$E" INTERNAL_USER_BOARD_SECRET
run "falta un secreto obligatorio (S8)" 1 "$E" "INTERNAL_USER_BOARD_SECRET falta"

good_env >"$E"; del_var "$E" INTERNAL_BILLING_BOARD_SECRET
run "falta el secreto board-api -> billing-api (S11-06)" 1 "$E" "INTERNAL_BILLING_BOARD_SECRET falta"

good_env >"$E"; del_var "$E" MC_IMAGE
run "falta MC_IMAGE" 1 "$E" "MC_IMAGE falta"

good_env >"$E"; set_var "$E" INTERNAL_AUTH_BOARD_SECRET "$(val_of "$E" INTERNAL_BOARD_SECRET)"
run "el mismo secreto en dos pares de servicios" 1 "$E" "secreto repetido entre servicios"

good_env >"$E"; set_var "$E" MONGO_BOARD_API_PASSWORD "$(val_of "$E" MONGO_BILLING_API_PASSWORD)"
run "la misma contraseña de Mongo en dos servicios" 1 "$E" "secreto repetido entre servicios"

good_env >"$E"; set_var "$E" JWT_SECRET "$(r 10)"
run "JWT_SECRET corto" 1 "$E" "JWT_SECRET es demasiado corta"

good_env >"$E"; set_var "$E" INTERNAL_BOARD_SECRET "$(printf 't%.0s' $(seq 1 64))"
run "relleno de baja entropía" 1 "$E" "INTERNAL_BOARD_SECRET tiene muy poca variedad"

good_env >"$E"; set_var "$E" MAILGUN_API_KEY "changeme-$(r 12)"
run "valor de desarrollo (changeme)" 1 "$E" "MAILGUN_API_KEY tiene un valor de ejemplo"

good_env >"$E"; del_var "$E" APP_URL
run "falta APP_URL (S12-01)" 1 "$E" "APP_URL falta"

good_env >"$E"; set_var "$E" APP_URL "http://app.condomina.localhost:8443"
run "APP_URL sin https o de desarrollo (S12-01)" 1 "$E" "APP_URL debe ser https://host exacto"

good_env >"$E"; set_var "$E" APP_URL "https://app.condomina.localhost"
run "APP_URL a un host local (S12-01)" 1 "$E" "APP_URL apunta a un host de desarrollo"

good_env >"$E"; set_var "$E" MAIL_FROM "noreply@condosadmin.site"
run "MAIL_FROM solo con correo (S12-01)" 0 "$E" "check-env: OK"

good_env >"$E"; set_var "$E" MAIL_FROM "<remitente>"
run "MAIL_FROM placeholder (S12-01)" 1 "$E" "MAIL_FROM debe ser"

good_env >"$E"; del_var "$E" MAIL_FROM
run "falta MAIL_FROM (S12-01)" 1 "$E" "MAIL_FROM falta"

good_env >"$E"; set_var "$E" S3_ACCESS_KEY "<llave de Spaces acotada al bucket de adjuntos>"
run "placeholder de env.prod.example" 1 "$E" "S3_ACCESS_KEY tiene un valor de ejemplo"

good_env >"$E"; set_var "$E" APP_CORS_ALLOWED_ORIGINS "https://condosadmin.site,http://localhost:8081"
run "CORS con un origen de desarrollo" 1 "$E" "APP_CORS_ALLOWED_ORIGINS"

good_env >"$E"; set_var "$E" OBJECT_STORAGE minio
run "minio sin sus variables" 1 "$E" "MINIO_ROOT_PASSWORD falta"

good_env >"$E"; set_var "$E" MONGO_KEYFILE "$TMP/no-existe"
run "keyfile inexistente" 1 "$E" "MONGO_KEYFILE no apunta"

good_env >"$E"; set_var "$E" BOOTSTRAP_SUPERADMIN_PASSWORD "$(val_of "$E" JWT_SECRET)"
run "bootstrap con un secreto repetido" 1 "$E" "secreto repetido"

run "la plantilla env.prod.example no pasa" 1 "$HERE/../env.prod.example" "valor de ejemplo"

# S11-01 (ARQ-10): ningún compose da un valor por defecto a un secreto (solo `${VAR:?}`; `${VAR:-}` vacío = opcional
# y apagado), y check-env.sh exige TODAS las variables obligatorias de los compose de producción (sin deriva).
REPO="$HERE/../.."
COMPOSES="$REPO/docker-compose.yml $REPO/deploy/docker-compose.prod.yml $REPO/deploy/docker-compose.minio.yml"
for f in "$REPO"/deploy/local/docker-compose.*.yml; do COMPOSES="$COMPOSES $f"; done
# shellcheck disable=SC2086
leaks="$(grep -HnoE '\$\{[A-Z0-9_]*(PASSWORD|SECRET|_KEY|TOKEN|KEYFILE)[A-Z0-9_]*:?-[^}]+\}' $COMPOSES || true)"
if [[ -z "$leaks" ]]; then ok "ningún compose trae un secreto con valor por defecto"
else bad "secretos con valor por defecto en compose:"; printf '        %s\n' "$leaks"; fi
missing=""
for v in $(grep -ohE '\$\{[A-Z0-9_]+:\?' "$REPO/deploy/docker-compose.prod.yml" "$REPO/deploy/docker-compose.minio.yml" \
           | sed -E 's/^\$\{//; s/:\?$//' | sort -u); do
  case "$v" in API_TAG|WEB_TAG|VAR) continue ;; esac   # los pone deploy.sh / ejemplo en un comentario
  grep -qE "(^|[[:space:]\"])$v(:[0-9]+)?([[:space:]\"]|$)" "$CHECK" || missing="$missing $v"
done
if [[ -z "$missing" ]]; then ok "check-env.sh exige todas las variables obligatorias de los compose"
else bad "check-env.sh no exige:$missing"; fi

if (( FAILS > 0 )); then echo "check-env-test: $FAILS falla(s)"; exit 1; fi
echo "check-env-test: todo OK"
