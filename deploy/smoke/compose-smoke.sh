#!/usr/bin/env bash
# compose-smoke (S2-07, QA-S2-02g/i/k/l/m, S2-04n, S2-06n, superficie de S2-08;
# S3-09/S3-12 límite de login 429; S3-10 sin root, PID 1 java, memoria y apagado ordenado).
# S6-03: 403 entre dos orgs sembradas; S6-04: límite de /auth/me/password persistente tras reiniciar auth-api.
# Levanta el compose de PRODUCCIÓN (deploy/docker-compose.prod.yml + overlay MinIO) con
# imágenes construidas localmente, un .env generado al vuelo (openssl rand) y un certificado
# autofirmado, y verifica con curl lo que debe ver internet.
#
# Uso (CI o local con Docker; con Podman: alias docker=podman y `podman compose`):
#   IMAGE_PREFIX=local/condos API_TAG=v0.0.0 deploy/smoke/compose-smoke.sh
# Las imágenes se construyen antes con el Dockerfile común (S3-10), p. ej. con los jars de Maven:
#   mvn -B -ntp -DskipTests package && for m in auth-api user-api tenant-api board-api billing-api; do
#     mkdir -p ci-jars/$m && cp $m/target/$m-*.jar ci-jars/$m/app.jar
#     docker buildx build --load --build-arg MODULE=$m --build-context build=./ci-jars/$m -t local/condos-$m:v0.0.0 .; done
# Variables opcionales: MINIO_IMAGE / MINIO_MC_IMAGE (si no, resuelve el digest de :latest /
# :latest-dev de Chainguard), WEB_IMAGE/WEB_TAG (default nginx:1.27-alpine), KEEP=1 (no baja
# el stack al terminar), STRICT_CORS=1 (la verificación de CORS localhost pasa a ser error).
# Comillas simples a propósito: las variables se expanden DENTRO del contenedor.
# shellcheck disable=SC2016,SC2015
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
STACK="$(mktemp -d "${RUNNER_TEMP:-/tmp}/condos-smoke.XXXXXX")"
API_HOST=api.condosadmin.site
# Puertos del host para Traefik en el smoke: en los runners de GitHub el 443 puede estar ocupado.
HTTP_PORT="${SMOKE_HTTP_PORT:-18080}"
HTTPS_PORT="${SMOKE_HTTPS_PORT:-18443}"
FAILS=0
ok()   { printf '  OK    %s\n' "$*"; }
bad()  { printf '  FALLA %s\n' "$*"; FAILS=$((FAILS + 1)); }
warn() { printf '  AVISO %s\n' "$*"; [[ -n "${GITHUB_ACTIONS:-}" ]] && echo "::warning::$*"; return 0; }

export IMAGE_PREFIX="${IMAGE_PREFIX:-local/condos}"
export API_TAG="${API_TAG:-v0.0.0}"
export WEB_IMAGE="${WEB_IMAGE:-nginx}"
export WEB_TAG="${WEB_TAG:-1.27-alpine}"

resolve_digest() {  # repo:tag -> repo@sha256:...
  local ref="$1" d
  d="$(docker buildx imagetools inspect "$ref" --format '{{.Manifest.Digest}}')"
  echo "${ref%:*}@${d}"
}
MINIO_IMAGE="${MINIO_IMAGE:-$(resolve_digest cgr.dev/chainguard/minio:latest)}"
MINIO_MC_IMAGE="${MINIO_MC_IMAGE:-$(resolve_digest cgr.dev/chainguard/minio-client:latest-dev)}"

echo "== Preparando stack en $STACK"
cp -R "$ROOT/deploy/." "$STACK/"
mkdir -p "$STACK/secrets"
openssl rand -base64 756 > "$STACK/secrets/mongo-keyfile"
chmod 400 "$STACK/secrets/mongo-keyfile"
# Certificado autofirmado para los dos hosts (en prod lo emite Let's Encrypt).
openssl req -x509 -newkey rsa:2048 -nodes -days 1 -subj "/CN=$API_HOST" \
  -addext "subjectAltName=DNS:$API_HOST,DNS:condosadmin.site" \
  -keyout "$STACK/traefik/ci.key" -out "$STACK/traefik/ci.crt" 2>/dev/null
cat > "$STACK/traefik/ci-tls.yml" <<'EOF'
tls:
  certificates:
    - certFile: /etc/traefik/dynamic/ci.crt
      keyFile: /etc/traefik/dynamic/ci.key
EOF

r() { openssl rand -hex "$1"; }
BOOT_EMAIL="root-$(r 3)@ci.condosadmin.site"; BOOT_PWD="Ci-$(r 12)"
cat > "$STACK/.env" <<EOF
ACME_EMAIL=ci@condosadmin.site
APP_CORS_ALLOWED_ORIGINS=https://condosadmin.site
MONGO_KEYFILE=$STACK/secrets/mongo-keyfile
MONGO_INITDB_ROOT_USERNAME=root$(r 4)
MONGO_INITDB_ROOT_PASSWORD=$(r 24)
MONGO_BACKUP_USER=backup$(r 4)
MONGO_BACKUP_PASSWORD=$(r 24)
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
OBJECT_STORAGE=minio
S3_ENDPOINT=http://minio:9000
S3_REGION=us-east-1
S3_BUCKET=condos-attachments
S3_ACCESS_KEY=svc$(r 8)
S3_SECRET_KEY=$(r 24)
MINIO_IMAGE=$MINIO_IMAGE
MINIO_MC_IMAGE=$MINIO_MC_IMAGE
MINIO_ROOT_USER=root$(r 8)
MINIO_ROOT_PASSWORD=$(r 24)
MAILGUN_API_KEY=ci-not-a-key
MAILGUN_DOMAIN=ci.invalid
MAIL_FROM=condomina <no-responder@ci.condosadmin.site>
APP_URL=https://condosadmin.site
BOOTSTRAP_SUPERADMIN_EMAIL=$BOOT_EMAIL
BOOTSTRAP_SUPERADMIN_PASSWORD=$BOOT_PWD
EOF
chmod 600 "$STACK/.env"
envv() { grep -E "^$1=" "$STACK/.env" | cut -d= -f2-; }

# Overlay solo del smoke: Traefik publica en puertos altos de loopback (prod sigue en 80/443).
# S12-01: el smoke nunca envía correos (MAIL_DELIVERY=log, como el entorno local).
cat > "$STACK/docker-compose.smoke-ports.yml" <<EOF2
services:
  traefik:
    ports: !override
      - "127.0.0.1:${HTTP_PORT}:80"
      - "127.0.0.1:${HTTPS_PORT}:443"
  auth-api:
    environment:
      MAIL_DELIVERY: log
  billing-api:
    environment:
      MAIL_DELIVERY: log
EOF2
dc() { docker compose --project-name condos --env-file "$STACK/.env" \
         -f "$STACK/docker-compose.prod.yml" -f "$STACK/docker-compose.minio.yml" \
         -f "$STACK/docker-compose.smoke-ports.yml" "$@"; }
cleanup() {
  local rc=$?
  if (( rc != 0 || FAILS > 0 )); then
    echo "== Logs (últimas 200 líneas por servicio)"
    dc logs --no-color --tail 200 || true
  fi
  [[ -n "${KEEP:-}" ]] || dc down -v --remove-orphans >/dev/null 2>&1 || true
  rm -rf "$STACK"
}
trap cleanup EXIT

echo "== QA-S2-07c: sin API_TAG el compose de prod NO valida"
if API_TAG='' dc config -q 2>/dev/null; then bad "compose config sin API_TAG debió fallar"; else ok "config sin API_TAG -> error"; fi
if grep -nE '^\s+build:' "$STACK/docker-compose.prod.yml" "$STACK/docker-compose.minio.yml"; then bad "hay build: en el compose de prod"; else ok "sin build: en prod"; fi
dc config -q

echo "== Levantando (timeout 480 s)"
dc up -d --pull missing
deadline=$((SECONDS + 480))
while :; do
  pending=0
  for c in $(dc ps -a -q); do
    name="$(docker inspect -f '{{.Name}}' "$c")"
    st="$(docker inspect -f '{{.State.Status}}|{{if .State.Health}}{{.State.Health.Status}}{{end}}|{{.State.ExitCode}}' "$c")"
    case "$st" in
      running\|healthy\|*|running\|\|*) ;;                       # sano o sin healthcheck
      exited\|\|0) [[ "$name" == *minio-init* ]] || pending=1 ;;  # one-shot OK
      exited*|dead*) echo "contenedor caído: $name ($st)"; exit 1 ;;
      *) pending=1 ;;
    esac
  done
  (( pending == 0 )) && break
  (( SECONDS < deadline )) || { echo "timeout esperando healthchecks"; dc ps -a; exit 1; }
  sleep 5
done
ok "todos los servicios sanos; minio-init terminó con 0"
dc ps

code() {  # code <método> <ruta> [args curl...] -> código HTTP vía Traefik (HTTPS_PORT)
  local m="$1" p="$2"; shift 2
  curl -sk -o /dev/null -w '%{http_code}' --path-as-is --resolve "$API_HOST:$HTTPS_PORT:127.0.0.1" \
    -X "$m" "$@" "https://$API_HOST:$HTTPS_PORT$p"
}
expect() {  # expect <código> <método> <ruta> [args]
  local want="$1" got; shift
  got="$(code "$@")"
  if [[ "$got" == "$want" ]]; then ok "$2 $want"; else bad "$2 esperado $want, obtuvo $got"; fi
}

echo "== Superficie desde internet (S2-02 §5, QA-S2-02k, QA-S2-06n, S2-08 §3)"
for p in \
  /internal/users/x /internal/auth/accounts /internal/boards/000000000000000000000000/units \
  /internal/accounts/x/version /condos/api/auth/internal/accounts/x/version \
  /condos/api/auth/internal/accounts/by-email?email=a@b.c /condos/api/user/internal/users/x \
  '/condos/api/auth/internal;x/accounts' /condos/api/auth/INTERNAL/accounts \
  /condos/api/board/internal/boards/x/units /condos/api/billing/internal/x \
  /internal/billing/boards/000000000000000000000000/financial-month /condos/api/billing/internal/billing/boards/x/financial-month \
  /dashboard/ /api/rawdata /api/overview /api/http/routers \
  /condos/api/auth/v3/api-docs /condos/api/auth/swagger-ui/index.html /condos/api/user/v3/api-docs \
  /condos/api/billing/swagger-ui.html /actuator/health /actuator/env /minio/health/live; do
  expect 404 GET "$p"
done
# S2-13: Traefik 3.8 rechaza caracteres codificados que abren "split view" con Spring.
for p in /condos/api/auth/internal%2Faccounts '/condos/api/auth/internal%3Bx/accounts' /condos/api/auth/internal%5Caccounts; do
  expect 400 GET "$p"
done
redir="$(curl -s -o /dev/null -w '%{http_code}' -H "Host: $API_HOST" "http://127.0.0.1:$HTTP_PORT/condos/api/auth/ping")"
[[ "$redir" =~ ^30[178]$ ]] && ok "HTTP -> HTTPS ($redir)" || bad "HTTP no redirige a HTTPS ($redir)"

echo "== Headers de seguridad (S2-08 §3)"
h="$(curl -sk -D - -o /dev/null --resolve "$API_HOST:$HTTPS_PORT:127.0.0.1" "https://$API_HOST:$HTTPS_PORT/condos/api/auth/ping" | tr -d '\r')"
for hdr in 'strict-transport-security: max-age=31536000; includesubdomains' 'x-content-type-options: nosniff' \
           'x-frame-options: deny' 'referrer-policy: strict-origin-when-cross-origin' 'permissions-policy:' \
           "content-security-policy: default-src 'none'"; do
  grep -qiF "$hdr" <<<"$h" && ok "header $hdr" || bad "falta header: $hdr"
done
grep -qi '^server:' <<<"$h" && bad "se expone el header Server" || ok "sin header Server"

echo "== CORS (S2-08 §2: lista exacta, una capa)"
acao() { curl -sk -D - -o /dev/null --resolve "$API_HOST:$HTTPS_PORT:127.0.0.1" -X OPTIONS \
  -H "Origin: $1" -H 'Access-Control-Request-Method: GET' "https://$API_HOST:$HTTPS_PORT/condos/api/auth/me" \
  | tr -d '\r' | grep -i '^access-control-allow-origin:' || true; }
[[ -z "$(acao https://evil.example)" ]] && ok "evil.example sin ACAO" || bad "evil.example recibe ACAO"
[[ -n "$(acao https://condosadmin.site)" ]] && ok "condosadmin.site con ACAO" || bad "condosadmin.site sin ACAO"
if [[ -n "$(acao http://localhost:8081)" ]]; then
  if [[ -n "${STRICT_CORS:-}" ]]; then bad "localhost recibe ACAO en prod"; else warn "localhost recibe ACAO en prod (Spring aún no lee APP_CORS_ALLOWED_ORIGINS, SEC-24)"; fi
else ok "localhost sin ACAO"; fi

echo "== Cuentas (QA-S2-02l / 02b / 02g / 02i)"
login() { code POST /condos/api/auth/login -H 'Content-Type: application/json' \
  --data "{\"email\":\"$1\",\"password\":\"$2\"}"; }
expect_login() { local got; got="$(login "$2" "$3")"; [[ "$got" == "$1" ]] && ok "login $4 -> $1" || bad "login $4 esperado $1, obtuvo $got"; }
expect_login 401 superadmin@system.local changeme "sembrado (changeme)"
expect_login 200 "$BOOT_EMAIL" "$BOOT_PWD" "bootstrap"
dc restart user-api >/dev/null
for _ in $(seq 1 30); do [[ "$(docker inspect -f '{{.State.Health.Status}}' "$(dc ps -q user-api)")" == healthy ]] && break; sleep 4; done
mongo_eval() { dc exec -T mongo sh -c 'mongosh --quiet --norc -u "$MONGO_INITDB_ROOT_USERNAME" -p "$MONGO_INITDB_ROOT_PASSWORD" --authenticationDatabase admin --eval "$0"' "$1"; }
n="$(mongo_eval 'let n=0; db.getSiblingDB("condos").getCollectionNames().forEach(c=>{ n+=db.getSiblingDB("condos").getCollection(c).countDocuments({"orgAssignments.role":"SUPERADMIN"}) }); print(n)' | tail -n1)"
[[ "$n" == "1" ]] && ok "exactamente 1 perfil SUPERADMIN tras reinicio" || bad "perfiles SUPERADMIN = $n (esperado 1)"
leaks="$(dc logs --no-color 2>&1 | grep -cF "$BOOT_PWD" || true)"
[[ "$leaks" == "0" ]] && ok "la contraseña de bootstrap no aparece en logs" || bad "la contraseña de bootstrap aparece $leaks veces en logs"
rs="$(mongo_eval 'print(db.hello().setName)' | tail -n1)"
[[ "$rs" == "rs0" ]] && ok "Mongo en replica set rs0" || bad "Mongo sin replica set ($rs)"

echo "== S5-04 (ARQ-26): un usuario de Mongo por servicio con mínimo privilegio"
# Usuario con el que arrancó cada servicio (de su URI; nunca se imprime la contraseña).
svc_mongo_user() { dc exec -T "$1" printenv SPRING_DATA_MONGODB_URI | tr -d '\r' | sed -E 's#^mongodb://([^:@/]+):.*#\1#'; }
for pair in auth-api:AUTH user-api:USER tenant-api:TENANT board-api:BOARD billing-api:BILLING; do
  svc="${pair%%:*}"; S="${pair#*:}"
  [[ "$(svc_mongo_user "$svc")" == "$(envv "MONGO_${S}_API_USER")" ]] \
    && ok "$svc se conecta con su usuario (MONGO_${S}_API_USER) y está healthy" || bad "$svc no usa MONGO_${S}_API_USER"
done
# mongosh como el usuario del servicio: credenciales desde el entorno del contenedor mongo (sin argv).
as_svc() {  # as_svc <AUTH|USER|TENANT|BOARD|BILLING> <js con `c` = db condos>
  dc exec -T -e "SVC=$1" mongo mongosh --quiet --norc --eval \
    'const c = db.getSiblingDB("condos"); c.auth(process.env["MONGO_" + process.env.SVC + "_API_USER"], process.env["MONGO_" + process.env.SVC + "_API_PASSWORD"]);'"$2" | tail -n1 | tr -d '\r'
}
try_js() { printf 'try { %s; print("PERMITIDO") } catch (e) { print("DENEGADO " + e.code) }' "$1"; }
expect_denied() {  # expect_denied <SVC> <operación js> <descripción>
  local out; out="$(as_svc "$1" "$(try_js "$2")")"
  [[ "$out" == "DENEGADO 13" ]] && ok "$3 -> Unauthorized" || bad "$3 -> $out (esperado DENEGADO 13)"
}
expect_allowed() {
  local out; out="$(as_svc "$1" "$(try_js "$2")")"
  [[ "$out" == "PERMITIDO" ]] && ok "$3 -> permitido" || bad "$3 -> $out (esperado PERMITIDO)"
}
expect_allowed BOARD 'c.payment_info_audit.insertOne({smoke: true, at: new Date()})' "board-api: insert en payment_info_audit"
expect_allowed BOARD 'c.payment_info_audit.countDocuments({})' "board-api: find en payment_info_audit"
expect_denied BOARD 'c.payment_info_audit.deleteMany({})' "board-api: deleteMany en payment_info_audit"
expect_denied BOARD 'c.payment_info_audit.updateMany({}, {$set: {smoke: false}})' "board-api: updateMany en payment_info_audit"
expect_denied BOARD 'c.payment_info_audit.drop()' "board-api: drop de payment_info_audit"
expect_allowed BOARD 'c.task_events.countDocuments({})' "board-api: find en task_events (S8-01)"
expect_denied BOARD 'c.task_events.deleteMany({})' "board-api: deleteMany en task_events (bitácora solo inserción)"
expect_denied BOARD 'c.task_events.updateMany({}, {$set: {smoke: true}})' "board-api: updateMany en task_events (S9-02, ARQ-58)"
expect_denied BOARD 'c.task_events.drop()' "board-api: drop de task_events (S9-02, ARQ-58)"
# S11-06: saldo inicial (find/insert/update, sin remove) y su bitácora (solo inserción).
expect_allowed BOARD 'c.board_opening_balances.insertOne({_id: "smoke-ob", orgId: "smoke", version: 1})' "board-api: insert en board_opening_balances"
expect_allowed BOARD 'c.board_opening_balances.updateOne({_id: "smoke-ob"}, {$set: {version: 2}})' "board-api: update en board_opening_balances"
expect_denied BOARD 'c.board_opening_balances.deleteMany({})' "board-api: deleteMany en board_opening_balances (se corrige, no se borra)"
expect_denied BOARD 'c.board_opening_balances.drop()' "board-api: drop de board_opening_balances"
expect_allowed BOARD 'c.board_opening_balance_audit.insertOne({smoke: true, at: new Date()})' "board-api: insert en board_opening_balance_audit"
expect_denied BOARD 'c.board_opening_balance_audit.updateMany({}, {$set: {smoke: false}})' "board-api: updateMany en board_opening_balance_audit"
expect_denied BOARD 'c.board_opening_balance_audit.deleteMany({})' "board-api: deleteMany en board_opening_balance_audit"
expect_denied BILLING 'c.board_opening_balances.findOne()' "billing-api: leer board_opening_balances (de board)"
expect_denied AUTH 'c.account_audit.deleteMany({})' "auth-api: deleteMany en account_audit"
expect_denied BOARD 'c.charges.findOne()' "board-api: leer charges (de billing)"
expect_denied BILLING 'c.boards.findOne()' "billing-api: leer boards (de board)"
expect_denied USER 'c.auth_account.findOne()' "user-api: leer auth_account (de auth)"
expect_denied TENANT 'c.user_profile.findOne()' "tenant-api: leer user_profile (de user)"
expect_denied BILLING 'c.getSiblingDB("admin").system.users.findOne()' "billing-api: leer admin.system.users"
n="$(mongo_eval 'print(db.getSiblingDB("condos").getUsers().users.length)' | tail -n1)"
[[ "$n" == 5 ]] && ok "condos tiene exactamente 5 usuarios (uno por servicio, sin usuario de app compartido)" || bad "condos tiene $n usuarios (esperado 5)"
den="$(dc logs --no-color auth-api user-api tenant-api board-api billing-api 2>&1 | grep -ciE 'not authorized on condos|Unauthorized.*code=13|error 13 \(Unauthorized\)' || true)"
[[ "$den" == 0 ]] && ok "sin errores de autorización de Mongo en los logs de las APIs" || bad "$den errores de autorización de Mongo en los logs de las APIs"
out="$(dc exec -T mongo mongosh --quiet --norc --file /docker-entrypoint-initdb.d/03-service-users.js 2>&1 | tail -n1 | tr -d '\r')"
[[ "$out" == *"billing-api -> rol condos_billing_api"* ]] && ok "migrate-users idempotente (2.ª corrida sin error)" || bad "2.ª corrida de 03-service-users.js: $out"

echo "== Internos por la red de Docker (A5: filtro de secreto, QA-S2-02j/k, S2-06n)"
in_code() {  # in_code <servicio-origen> <url> [header-var]
  local from="$1" url="$2" var="${3:-}"
  if [[ -n "$var" ]]; then
    dc exec -T "$from" sh -c 'curl -s -o /dev/null -w "%{http_code}" -H "X-Internal-Secret: $(printenv '"$var"')" "$0"' "$url"
  else
    dc exec -T "$from" sh -c 'curl -s -o /dev/null -w "%{http_code}" -H "X-Internal-Secret: wrong-wrong-wrong-wrong" "$0"' "$url"
  fi
}
c="$(in_code auth-api http://user-api:8080/internal/users/by-email?email=x@y.z)"
[[ "$c" == 401 || "$c" == 403 ]] && ok "user-api /internal con secreto incorrecto -> $c" || bad "user-api /internal con secreto incorrecto -> $c"
c="$(in_code auth-api http://user-api:8080/internal/users/by-email?email=x@y.z INTERNAL_AUTH_USER_SECRET)"
[[ "$c" != 401 && "$c" != 403 && "$c" != 000 ]] && ok "user-api /internal con secreto correcto -> $c" || bad "user-api /internal con secreto correcto -> $c"
c="$(in_code billing-api http://board-api:8080/internal/boards/000000000000000000000000/units)"
[[ "$c" == 401 || "$c" == 403 ]] && ok "board-api /internal con secreto incorrecto -> $c" || bad "board-api /internal con secreto incorrecto -> $c"
c="$(in_code billing-api http://board-api:8080/internal/boards/000000000000000000000000/units INTERNAL_BOARD_SECRET)"
[[ "$c" != 401 && "$c" != 403 && "$c" != 000 ]] && ok "board-api /internal con secreto correcto -> $c" || bad "board-api /internal con secreto correcto -> $c"
# S8 (BE-8.7): board-api -> user-api solo /internal/users/names con su secreto; ese secreto no abre el resto.
c="$(in_code board-api "http://user-api:8080/internal/users/names?orgId=000000000000000000000000&ids=x" INTERNAL_USER_BOARD_SECRET)"
[[ "$c" == 200 ]] && ok "board-api -> user-api /internal/users/names con su secreto -> 200" || bad "board-api -> /internal/users/names con su secreto -> $c (esperado 200)"
c="$(in_code board-api "http://user-api:8080/internal/users/by-email?email=x@y.z" INTERNAL_USER_BOARD_SECRET)"
[[ "$c" == 401 || "$c" == 403 ]] && ok "el secreto de board-api no abre otras rutas internas de user-api -> $c" || bad "secreto de board-api en /internal/users/by-email -> $c (esperado 401/403)"
# S11-06: board-api -> billing-api solo GET /internal/billing/boards/*/financial-month con su secreto (tiempo constante).
FM="http://billing-api:8080/internal/billing/boards/000000000000000000000000/financial-month?orgId=000000000000000000000000&period=$(TZ=America/Mexico_City date +%Y-%m)"
c="$(in_code board-api "$FM" INTERNAL_BILLING_BOARD_SECRET)"
[[ "$c" == 200 ]] && ok "board-api -> billing-api financial-month con su secreto -> 200" || bad "board-api -> billing-api financial-month con su secreto -> $c (esperado 200)"
c="$(in_code board-api "$FM")"
[[ "$c" == 401 ]] && ok "billing-api /internal con secreto incorrecto -> 401" || bad "billing-api /internal con secreto incorrecto -> $c (esperado 401)"
c="$(in_code board-api "$FM" INTERNAL_USER_BOARD_SECRET)"
[[ "$c" == 401 ]] && ok "otro secreto de board-api no abre billing-api /internal -> 401" || bad "INTERNAL_USER_BOARD_SECRET en billing /internal -> $c (esperado 401)"
OTRA="${FM%/boards/*}/otra"
c="$(in_code board-api "$OTRA" INTERNAL_BILLING_BOARD_SECRET)"
[[ "$c" == 403 || "$c" == 404 ]] && ok "el secreto del reporte no abre otras rutas /internal de billing -> $c" || bad "secreto del reporte en otra ruta /internal de billing -> $c (esperado 403/404)"
# S4-02: versión de cuenta en auth-api, un secreto por par; los pares no usan el resto de /internal/auth/**.
for pair in tenant-api:INTERNAL_AUTH_TENANT_SECRET board-api:INTERNAL_AUTH_BOARD_SECRET billing-api:INTERNAL_AUTH_BILLING_SECRET user-api:INTERNAL_AUTH_USER_SECRET; do
  from="${pair%%:*}"; var="${pair#*:}"
  c="$(in_code "$from" http://auth-api:8080/internal/accounts/no-existe/version "$var")"
  [[ "$c" == 404 ]] && ok "$from -> auth-api /internal/accounts/{sub}/version con su secreto -> 404 (cuenta inexistente)" || bad "$from -> versión de cuenta con su secreto -> $c (esperado 404)"
done
c="$(in_code tenant-api http://auth-api:8080/internal/accounts/no-existe/version)"
[[ "$c" == 401 ]] && ok "versión de cuenta con secreto incorrecto -> 401" || bad "versión de cuenta con secreto incorrecto -> $c"
c="$(in_code billing-api 'http://auth-api:8080/internal/auth/accounts/by-email?email=x@y.z' INTERNAL_AUTH_BILLING_SECRET)"
# 403 en el filtro; el despacho de error de Spring puede convertirlo en 401. Lo que importa: nunca llega al controller.
[[ "$c" == 401 || "$c" == 403 ]] && ok "secreto billing->auth en /internal/auth/** -> $c (solo user-api)" || bad "secreto billing->auth en /internal/auth/** -> $c (esperado 401/403)"

echo "== MinIO: usuario de servicio acotado (QA-S2-02m)"
svc_env="$STACK/.svc.env"
printf 'MC_HOST_svc=http://%s:%s@minio:9000\n' "$(envv S3_ACCESS_KEY)" "$(envv S3_SECRET_KEY)" > "$svc_env"
mc_svc() { docker run --rm --network condos_backend --env-file "$svc_env" --entrypoint mc "$MINIO_MC_IMAGE" "$@"; }
# MinIO responde ListBuckets solo con los buckets a los que el usuario tiene acceso (no lo niega).
# Lo que importa: no ve ni puede leer buckets ajenos. Se crea uno ajeno con root y se comprueba.
mc_root() { docker run --rm --network condos_backend \
  -e "MC_HOST_root=http://$(dc exec -T minio printenv MINIO_ROOT_USER | tr -d '\r'):$(dc exec -T minio printenv MINIO_ROOT_PASSWORD | tr -d '\r')@minio:9000" \
  --entrypoint mc "$MINIO_MC_IMAGE" "$@"; }
mc_root mb --ignore-existing root/smoke-ajeno >/dev/null 2>&1 || bad "no se pudo crear el bucket ajeno de prueba"
vis="$(mc_svc ls svc/ 2>/dev/null || true)"
[[ "$vis" == *smoke-ajeno* ]] && bad "el usuario de servicio ve buckets ajenos" || ok "ListBuckets no muestra buckets ajenos"
mc_svc ls svc/smoke-ajeno >/dev/null 2>&1 && bad "el usuario de servicio puede listar un bucket ajeno" || ok "listar bucket ajeno denegado"
mc_svc mb svc/otro-bucket >/dev/null 2>&1 && bad "el usuario de servicio puede crear buckets" || ok "crear bucket denegado"
echo hola | mc_svc pipe svc/condos-attachments/ci/probe.txt >/dev/null 2>&1 && ok "PutObject en su bucket permitido" || bad "PutObject en su bucket denegado"

echo "== S4-02 / SEC-12: un token con ver viejo -> 401 en los 5 servicios"
OIDV=000000000000000000000002
SVC_PATHS="/condos/api/auth/me /condos/api/user/users/$OIDV /condos/api/tenant/$OIDV /condos/api/board/amenities/$OIDV /condos/api/billing/schedules/$OIDV"
tok="$(curl -sk --resolve "$API_HOST:$HTTPS_PORT:127.0.0.1" -H 'Content-Type: application/json' \
  --data "{\"email\":\"$BOOT_EMAIL\",\"password\":\"$BOOT_PWD\"}" "https://$API_HOST:$HTTPS_PORT/condos/api/auth/login" \
  | sed -n 's/.*"token":"\([^"]*\)".*/\1/p')"
if [[ -z "$tok" ]]; then bad "no se obtuvo token del bootstrap"; else
  # Antes de revocar: el token sirve en auth-api y billing (billing guarda la versión en caché, 30 s).
  for p in /condos/api/auth/me /condos/api/billing/schedules/$OIDV; do
    c="$(code GET "$p" -H "Authorization: Bearer $tok")"
    [[ "$c" != 401 && "$c" != 000 ]] && ok "token vigente: GET $p -> $c" || bad "token vigente: GET $p -> $c"
  done
  NEW_PWD="Ci2-$(r 12)"
  c="$(code PATCH /condos/api/auth/me/password -H "Authorization: Bearer $tok" -H 'Content-Type: application/json' \
        --data "{\"currentPassword\":\"$BOOT_PWD\",\"newPassword\":\"$NEW_PWD\"}")"
  [[ "$c" =~ ^20[04]$ ]] && ok "cambio de contraseña propia -> $c (sube accountVersion)" || bad "cambio de contraseña propia -> $c"
  # Sin caché previa (auth local; user, tenant y board nunca vieron el token): 401 inmediato.
  for p in /condos/api/auth/me /condos/api/user/users/$OIDV /condos/api/tenant/$OIDV /condos/api/board/amenities/$OIDV; do
    expect 401 GET "$p" -H "Authorization: Bearer $tok"
  done
  # Con la versión en caché (billing): 401 en <= 30 s (TTL), se sondea hasta 40 s.
  t0=$SECONDS; c=""
  while (( SECONDS - t0 <= 40 )); do
    c="$(code GET /condos/api/billing/schedules/$OIDV -H "Authorization: Bearer $tok")"
    [[ "$c" == 401 ]] && break; sleep 2
  done
  [[ "$c" == 401 ]] && ok "billing (versión en caché) -> 401 a los $((SECONDS - t0)) s (<= 30 s + sondeo)" || bad "billing sigue aceptando el token viejo tras 40 s ($c)"
  # El token nuevo (tras volver a entrar) sí sirve en todos.
  tok2="$(curl -sk --resolve "$API_HOST:$HTTPS_PORT:127.0.0.1" -H 'Content-Type: application/json' \
    --data "{\"email\":\"$BOOT_EMAIL\",\"password\":\"$NEW_PWD\"}" "https://$API_HOST:$HTTPS_PORT/condos/api/auth/login" \
    | sed -n 's/.*"token":"\([^"]*\)".*/\1/p')"
  for p in $SVC_PATHS; do
    c="$(code GET "$p" -H "Authorization: Bearer $tok2")"
    [[ -n "$tok2" && "$c" != 401 && "$c" != 000 ]] && ok "token nuevo: GET $p -> $c" || bad "token nuevo: GET $p -> $c"
  done
fi
echo "== S6-03 (ARQ-31): aislamiento entre orgs de punta a punta (2 orgs, usuarios y tokens reales)"
# El SUPERADMIN (tok2) crea las orgs A y B y sus usuarios por los endpoints públicos; cada usuario entra con
# POST /login. Contraseñas generadas al vuelo (nada fijo en el repo). Se usan 3 logins: ver el margen de abajo.
api() {  # api <método> <ruta> <token> [json] -> cuerpo de la respuesta
  local m="$1" p="$2" t="$3" extra=()
  [[ -n "${4:-}" ]] && extra=(-H 'Content-Type: application/json' --data "$4")
  curl -sk --resolve "$API_HOST:$HTTPS_PORT:127.0.0.1" -X "$m" -H "Authorization: Bearer $t" \
    "${extra[@]}" "https://$API_HOST:$HTTPS_PORT$p"
}
jid() { jq -r '.id // empty' 2>/dev/null; }
login_tok_raw() { curl -sk --resolve "$API_HOST:$HTTPS_PORT:127.0.0.1" -H 'Content-Type: application/json' \
  --data "{\"email\":\"$1\",\"password\":\"$2\"}" "https://$API_HOST:$HTTPS_PORT/condos/api/auth/login" | jq -r '.token // empty'; }
# S12-06 (S12-REV-02): las APIs de negocio exigen el aviso de privacidad vigente (claim pv). Los usuarios sembrados lo
# aceptan con la versión que publica /auth/me y siguen con el token renovado; la sección S12 prueba el 403.
accept_pv() {  # accept_pv <token> -> token renovado (vacío si falla)
  local v; v="$(api GET /condos/api/auth/me "$1" | jq -r '.privacy.currentVersion // empty' 2>/dev/null)"
  [[ -n "$v" ]] && api POST /condos/api/auth/me/privacy-acceptance "$1" "{\"version\":\"$v\"}" | jq -r '.token // empty' 2>/dev/null
}
login_tok() { local t; t="$(login_tok_raw "$1" "$2")"; [[ -n "$t" ]] && accept_pv "$t"; }
SU="${tok2:-}"
ORG_A="$( [[ -n "$SU" ]] && api POST /condos/api/tenant "$SU" "{\"name\":\"Smoke A\",\"slug\":\"smoke-a-$(r 3)\"}" | jid)"
ORG_B="$( [[ -n "$SU" ]] && api POST /condos/api/tenant "$SU" "{\"name\":\"Smoke B\",\"slug\":\"smoke-b-$(r 3)\"}" | jid)"
if [[ -z "$ORG_A" || -z "$ORG_B" ]]; then bad "no se pudieron crear las orgs A y B (SUPERADMIN ${SU:+con}${SU:-sin} token)"; else
  ok "orgs A y B creadas por el SUPERADMIN"
  PWD_A="Ci-$(r 12)"; PWD_B="Ci-$(r 12)"; PWD_C="Ci-$(r 12)"
  ADM_A="adm-a-$(r 3)@ci.condosadmin.site"; ADM_B="adm-b-$(r 3)@ci.condosadmin.site"; CON_A="con-a-$(r 3)@ci.condosadmin.site"
  mk_user() {  # mk_user <email> <org> <rol> <pwd>
    api POST /condos/api/user/users "$SU" "{\"email\":\"$1\",\"fullName\":\"Smoke $3\",\"orgId\":\"$2\",\"role\":\"$3\",\"provisionAccount\":true,\"tempPassword\":\"$4\"}" >/dev/null
  }
  mk_user "$ADM_A" "$ORG_A" ADMINISTRADOR "$PWD_A"; mk_user "$ADM_B" "$ORG_B" ADMINISTRADOR "$PWD_B"; mk_user "$CON_A" "$ORG_A" CONDOMINO "$PWD_C"
  TA="$(login_tok "$ADM_A" "$PWD_A")"; TB="$(login_tok "$ADM_B" "$PWD_B")"; TC="$(login_tok "$CON_A" "$PWD_C")"
  if [[ -z "$TA" || -z "$TB" || -z "$TC" ]]; then bad "login de los usuarios sembrados (A:${TA:+ok} B:${TB:+ok} condómino A:${TC:+ok})"; else
    ok "admin A, admin B y condómino A entran con POST /login"
    BOARD_A="$(api POST /condos/api/board/boards "$TA" "{\"orgId\":\"$ORG_A\",\"name\":\"Smoke A1\"}" | jid)"
    BOARD_B="$(api POST /condos/api/board/boards "$TB" "{\"orgId\":\"$ORG_B\",\"name\":\"Smoke B1\"}" | jid)"
    UNIT_B="$( [[ -n "$BOARD_B" ]] && api POST "/condos/api/board/boards/$BOARD_B/units" "$TB" '{"identifier":"B-101"}' | jid)"
    if [[ -z "$BOARD_A" || -z "$BOARD_B" || -z "$UNIT_B" ]]; then bad "no se sembraron boards/unidad (A:$BOARD_A B:$BOARD_B unidad B:$UNIT_B)"; else
      HA=(-H "Authorization: Bearer $TA"); HB=(-H "Authorization: Bearer $TB"); HC=(-H "Authorization: Bearer $TC")
      JS=(-H 'Content-Type: application/json' --data '{}')
      # Recursos de B; cada uno se pide con el token de A (403) y con el de B (control: no 401/403).
      B_RES=(
        "GET /condos/api/board/reports?orgId=$ORG_B&from=2026-01-01&to=2026-01-31"
        "GET /condos/api/board/tasks/stats/open-count?orgId=$ORG_B"
        "GET /condos/api/board/boards/$BOARD_B/payment-info"
        "GET /condos/api/board/payment-info/recent-changes?orgId=$ORG_B"
        "GET /condos/api/billing/stats/summary?orgId=$ORG_B"
        "GET /condos/api/billing/account-statement?orgId=$ORG_B&unitId=$UNIT_B"
        "GET /condos/api/board/boards/$BOARD_B/financial-report?period=$(TZ=America/Mexico_City date +%Y-%m)"
        "GET /condos/api/board/boards/$BOARD_B/financial-report/pdf?period=$(TZ=America/Mexico_City date +%Y-%m)"
      )
      for rq in "${B_RES[@]}"; do
        expect 403 ${rq%% *} "${rq#* }" "${HA[@]}"
        c="$(code ${rq%% *} "${rq#* }" "${HB[@]}")"
        [[ "$c" =~ ^2 ]] && ok "control: el admin de B -> $c en ${rq#* }" || bad "control: el admin de B -> $c en ${rq#* } (esperado 2xx)"
      done
      expect 403 PUT "/condos/api/board/boards/$BOARD_B/payment-info" "${HA[@]}" "${JS[@]}"
      # S6-05 (S6-REV-02): control, el admin de B sí pasa la autorización (400 por el cuerpo vacío es válido).
      c="$(code PUT "/condos/api/board/boards/$BOARD_B/payment-info" "${HB[@]}" "${JS[@]}")"
      [[ "$c" != 401 && "$c" != 403 && "$c" != 000 ]] && ok "control: el admin de B -> $c en PUT payment-info de B" || bad "control: el admin de B -> $c en PUT payment-info de B (esperado no 401/403)"
      # S11-06: el saldo inicial de B no lo toca el admin de A; el admin de B sí.
      OB="{\"amount\":\"1500.50\",\"asOf\":\"$(TZ=America/Mexico_City date +%Y-%m)-01\"}"
      expect 403 PUT "/condos/api/board/boards/$BOARD_B/opening-balance" "${HA[@]}" -H 'Content-Type: application/json' --data "$OB"
      expect 200 PUT "/condos/api/board/boards/$BOARD_B/opening-balance" "${HB[@]}" -H 'Content-Type: application/json' --data "$OB"
      m="$(api GET "/condos/api/board/boards/$BOARD_B/financial-report?period=$(TZ=America/Mexico_City date +%Y-%m)" "$TB" | jq -r '.balance.mode + " " + (.balance.monthOpening|tostring)' 2>/dev/null)"
      [[ "$m" == "OPENING 1500.5" || "$m" == "OPENING 1500.50" ]] && ok "reporte financiero de B con saldo inicial -> $m" || bad "reporte financiero de B: balance [$m] (esperado OPENING 1500.50)"
      # S11-02 (ARQ-44): IDOR "mi org en el parámetro, recurso de otra org": el orgId del query es el de A (pasa el
      # filtro de rol) pero el recurso es de B -> 403; control con el recurso de A -> 2xx.
      IDOR=(
        "/condos/api/billing/account-statement?orgId=$ORG_A&unitId=@U"
        "/condos/api/billing/charges?orgId=$ORG_A&boardId=@B"
        "/condos/api/billing/boards/@B/expenses?orgId=$ORG_A"
        "/condos/api/board/boards/@B/units?orgId=$ORG_A"
      )
      UNIT_A="$(api POST "/condos/api/board/boards/$BOARD_A/units" "$TA" '{"identifier":"A-IDOR"}' | jid)"
      for p in "${IDOR[@]}"; do
        q="${p//@B/$BOARD_B}"; expect 403 GET "${q//@U/$UNIT_B}" "${HA[@]}"
        q="${p//@B/$BOARD_A}"; q="${q//@U/$UNIT_A}"
        c="$(code GET "$q" "${HA[@]}")"
        [[ "$c" =~ ^2 ]] && ok "control IDOR: el admin de A -> $c en $q" || bad "control IDOR: el admin de A -> $c en $q (esperado 2xx)"
      done
      # Mismo org, rol sin permiso: el CONDOMINO de A no puede cambiar los datos de pago de su org.
      expect 403 PUT "/condos/api/board/boards/$BOARD_A/payment-info" "${HC[@]}" "${JS[@]}"
      c="$(code PUT "/condos/api/board/boards/$BOARD_A/payment-info" "${HA[@]}" "${JS[@]}")"
      [[ "$c" != 401 && "$c" != 403 && "$c" != 000 ]] && ok "control: el admin de A -> $c en PUT payment-info de A" || bad "control: el admin de A -> $c en PUT payment-info de A (esperado no 401/403)"
    fi
  fi
fi

echo "== S7-01 (ARQ-39b): el SUPERVISOR solo alcanza los condominios que tiene asignados"
# Un SUPERVISOR de la org A con UN board asignado (Smoke A2). El otro board de su misma org (Smoke A1) -> 403 en
# cada familia; el suyo -> 2xx; GET /boards solo lo trae a él. 1 login más (ver el margen de abajo).
if [[ -z "${TA:-}" || -z "${BOARD_A:-}" || -z "${SU:-}" ]]; then bad "sin admin A / board A (S6-03) para probar el alcance del supervisor"; else
  PWD_S="Ci-$(r 12)"; SUP_A="sup-a-$(r 3)@ci.condosadmin.site"
  SUP_ID="$(api POST /condos/api/user/users "$SU" "{\"email\":\"$SUP_A\",\"fullName\":\"Smoke SUPERVISOR\",\"orgId\":\"$ORG_A\",\"role\":\"SUPERVISOR\",\"provisionAccount\":true,\"tempPassword\":\"$PWD_S\"}" | jid)"
  BOARD_S="$( [[ -n "$SUP_ID" ]] && api POST /condos/api/board/boards "$TA" "{\"orgId\":\"$ORG_A\",\"name\":\"Smoke A2\",\"supervisorUserId\":\"$SUP_ID\",\"supervisorName\":\"Smoke SUPERVISOR\"}" | jid)"
  TS="$(login_tok "$SUP_A" "$PWD_S")"
  if [[ -z "$SUP_ID" || -z "$BOARD_S" || -z "$TS" ]]; then bad "no se sembró el supervisor (id:${SUP_ID:+ok} board:${BOARD_S:+ok} login:${TS:+ok})"; else
    HS=(-H "Authorization: Bearer $TS")
    S_RES=(
      "/condos/api/board/boards/@B"
      "/condos/api/board/boards/@B/tasks"
      "/condos/api/board/boards/@B/units"
      "/condos/api/board/boards/@B/payment-info"
      "/condos/api/billing/charges?orgId=$ORG_A&boardId=@B"
      "/condos/api/billing/boards/@B/expenses?orgId=$ORG_A"
      "/condos/api/board/boards/@B/financial-report?period=$(TZ=America/Mexico_City date +%Y-%m)"
    )
    for p in "${S_RES[@]}"; do
      expect 403 GET "${p//@B/$BOARD_A}" "${HS[@]}"
      c="$(code GET "${p//@B/$BOARD_S}" "${HS[@]}")"
      [[ "$c" =~ ^2 ]] && ok "control: el supervisor -> $c en su board (${p//@B/…})" || bad "control: el supervisor -> $c en su board (${p//@B/…}) (esperado 2xx)"
    done
    # S11-06: el supervisor ve el reporte financiero de su condominio, pero el saldo inicial solo lo registra el ADMINISTRADOR.
    expect 403 PUT "/condos/api/board/boards/$BOARD_S/opening-balance" "${HS[@]}" -H 'Content-Type: application/json' --data '{"amount":"10","asOf":"2026-01-01"}'
    ids="$(api GET "/condos/api/board/boards?orgId=$ORG_A&size=100" "$TS" | jq -r '[.content[].id] | join(",")' 2>/dev/null)"
    [[ "$ids" == "$BOARD_S" ]] && ok "GET /boards del supervisor solo trae su condominio" || bad "GET /boards del supervisor trae [$ids] (esperado solo $BOARD_S)"
    ida="$(api GET "/condos/api/board/boards?orgId=$ORG_A&size=100" "$TA" | jq -r '.content | length' 2>/dev/null)"
    [[ "$ida" == 2 ]] && ok "control: el admin A ve los 2 condominios" || bad "el admin A ve $ida condominios (esperado 2)"

    echo "== S7-05 (S7-REV-01): el SUPERVISOR no crea condominios ni cambia quién lo supervisa"
    expect 403 POST /condos/api/board/boards "${HS[@]}" -H 'Content-Type: application/json' --data "{\"orgId\":\"$ORG_A\",\"name\":\"Smoke S\"}"
    expect 403 PUT "/condos/api/board/boards/$BOARD_S" "${HS[@]}" -H 'Content-Type: application/json' --data '{"name":"Smoke A2","supervisorUserId":""}'
    c="$(code PUT "/condos/api/board/boards/$BOARD_S" "${HS[@]}" -H 'Content-Type: application/json' --data "{\"name\":\"Smoke A2\",\"supervisorUserId\":\"$SUP_ID\",\"supervisorName\":\"Smoke SUPERVISOR\"}")"
    [[ "$c" =~ ^2 ]] && ok "control: el supervisor edita su condominio reenviando su propio supervisor -> $c" || bad "el supervisor -> $c al editar su condominio (esperado 2xx)"
    sid="$(api GET "/condos/api/board/boards/$BOARD_S" "$TS" | jq -r '.supervisorUserId // empty' 2>/dev/null)"
    [[ "$sid" == "$SUP_ID" ]] && ok "el condominio sigue supervisado por él" || bad "supervisorUserId quedó en [$sid] (esperado $SUP_ID)"

    echo "== S7-05 (S7-REV-03): GET /user/users del SUPERVISOR solo trae condóminos de sus condominios"
    C_MINE="$(api POST /condos/api/user/users "$TA" "{\"email\":\"c-mine-$(r 3)@ci.condosadmin.site\",\"fullName\":\"Smoke C mine\",\"orgId\":\"$ORG_A\",\"role\":\"CONDOMINO\",\"provisionAccount\":true,\"tempPassword\":\"Ci-$(r 12)\"}" | jid)"
    C_OTHER="$(api POST /condos/api/user/users "$TA" "{\"email\":\"c-other-$(r 3)@ci.condosadmin.site\",\"fullName\":\"Smoke C other\",\"orgId\":\"$ORG_A\",\"role\":\"CONDOMINO\",\"provisionAccount\":true,\"tempPassword\":\"Ci-$(r 12)\"}" | jid)"
    U1="$( [[ -n "$C_MINE" ]] && api POST "/condos/api/board/boards/$BOARD_S/units" "$TA" "{\"identifier\":\"S-1\",\"residentUserId\":\"$C_MINE\"}" | jid)"
    U2="$( [[ -n "$C_OTHER" ]] && api POST "/condos/api/board/boards/$BOARD_A/units" "$TA" "{\"identifier\":\"A-99\",\"residentUserId\":\"$C_OTHER\"}" | jid)"
    if [[ -z "$C_MINE" || -z "$C_OTHER" || -z "$U1" || -z "$U2" ]]; then bad "no se sembraron los condóminos (mine:${C_MINE:+ok} other:${C_OTHER:+ok} u1:${U1:+ok} u2:${U2:+ok})"; else
      ul="$(api GET "/condos/api/user/users?orgId=$ORG_A" "$TS")"
      has() { jq -e --arg i "$2" 'map(.id) | index($i) != null' <<<"$1" >/dev/null 2>&1; }
      has "$ul" "$C_MINE" && ok "el supervisor ve al condómino de su condominio" || bad "el supervisor NO ve al condómino de su condominio"
      if has "$ul" "$C_OTHER"; then bad "el supervisor ve al condómino de OTRO condominio"; else ok "el supervisor no ve al condómino de otro condominio"; fi
      has "$ul" "$SUP_ID" && ok "el supervisor sigue viendo al staff de la org" || bad "el supervisor no ve al staff de la org"
      expect 403 GET "/condos/api/user/users/$C_OTHER" "${HS[@]}"
      c="$(code GET "/condos/api/user/users/$C_MINE" "${HS[@]}")"
      [[ "$c" == 200 ]] && ok "control: GET del condómino de su condominio -> 200" || bad "GET del condómino de su condominio -> $c (esperado 200)"
      ua="$(api GET "/condos/api/user/users?orgId=$ORG_A" "$TA")"
      has "$ua" "$C_MINE" && has "$ua" "$C_OTHER" && ok "control: el admin A ve a ambos condóminos" || bad "el admin A no ve a ambos condóminos"

      echo "== S10-01 (ARQ-63): el SUPERVISOR no cambia correo/contraseña de condóminos de otro condominio"
      PWD_M="Ci-$(r 12)"; EM_M="c-mine2-$(r 3)@ci.condosadmin.site"; NEWPWD="{\"newPassword\":\"$PWD_M\"}"
      expect 403 PATCH "/condos/api/auth/users/$C_OTHER/password" "${HS[@]}" -H 'Content-Type: application/json' --data "$NEWPWD"
      expect 403 PATCH "/condos/api/auth/users/$C_OTHER/email" "${HS[@]}" -H 'Content-Type: application/json' --data "{\"newEmail\":\"c-x-$(r 3)@ci.condosadmin.site\"}"
      expect 204 PATCH "/condos/api/auth/users/$C_MINE/password" "${HS[@]}" -H 'Content-Type: application/json' --data "$NEWPWD"
      expect 204 PATCH "/condos/api/auth/users/$C_MINE/email" "${HS[@]}" -H 'Content-Type: application/json' --data "{\"newEmail\":\"$EM_M\"}"
      expect 204 PATCH "/condos/api/auth/users/$C_OTHER/password" -H "Authorization: Bearer $TA" -H 'Content-Type: application/json' --data "$NEWPWD"

      echo "== S10-03 (ARQ-68): hasta 4 personas con acceso por unidad (el supervisor da y quita acceso en su condominio)"
      PWD_T="Ci-$(r 12)"; EM_T="c-two-$(r 3)@ci.condosadmin.site"
      mk_con() { api POST /condos/api/user/users "$TA" "{\"email\":\"$1\",\"fullName\":\"Smoke C $2\",\"orgId\":\"$ORG_A\",\"role\":\"CONDOMINO\",\"provisionAccount\":true,\"tempPassword\":\"$3\"}" | jid; }
      C_TWO="$(mk_con "$EM_T" two "$PWD_T")"
      C_X1="$(mk_con "c-x1-$(r 3)@ci.condosadmin.site" x1 "Ci-$(r 12)")"; C_X2="$(mk_con "c-x2-$(r 3)@ci.condosadmin.site" x2 "Ci-$(r 12)")"
      RES="/condos/api/board/units/$U1/residents"
      add_res() { code POST "$RES" -H "Authorization: Bearer $1" -H 'Content-Type: application/json' --data "{\"userId\":\"$2\"}"; }
      c="$(add_res "$TS" "$C_TWO")"; [[ "$c" == 200 ]] && ok "el supervisor da acceso a una 2.ª persona en su condominio -> 200" || bad "POST residents (2.ª persona) -> $c (esperado 200)"
      n="$(api GET "/condos/api/board/units/$U1" "$TA" | jq -r '.residentUserIds | length' 2>/dev/null)"
      [[ "$n" == 2 ]] && ok "la unidad tiene 2 personas con acceso" || bad "residentUserIds tiene [$n] (esperado 2)"
      c="$(add_res "$TC" "$C_X1")"; [[ "$c" == 403 ]] && ok "un CONDOMINO no da acceso -> 403" || bad "POST residents por un condómino -> $c (esperado 403)"
      c="$(add_res "$TS" "$SUP_ID")"; [[ "$c" == 400 ]] && ok "una cuenta que no es CONDOMINO -> 400" || bad "POST residents con un supervisor -> $c (esperado 400)"
      add_res "$TA" "$C_X1" >/dev/null; add_res "$TA" "$C_X2" >/dev/null
      c="$(add_res "$TA" "$C_OTHER")"; [[ "$c" == 409 ]] && ok "la 5.ª persona -> 409" || bad "POST residents (5.ª persona) -> $c (esperado 409)"
      TT="$(login_tok "$EM_T" "$PWD_T")"; TM="$(login_tok "$EM_M" "$PWD_M")"
      if [[ -z "$TT" || -z "$TM" ]]; then bad "login de las personas de la unidad (2.ª:${TT:+ok} 1.ª:${TM:+ok})"; else
        for t in "$TM" "$TT"; do
          c="$(code GET "/condos/api/board/units/$U1" -H "Authorization: Bearer $t")"; [[ "$c" == 200 ]] && ok "persona de la unidad: GET unidad -> 200" || bad "persona de la unidad: GET unidad -> $c"
          c="$(code GET "/condos/api/billing/account-statement?orgId=$ORG_A&unitId=$U1" -H "Authorization: Bearer $t")"; [[ "$c" == 200 ]] && ok "persona de la unidad: estado de cuenta -> 200" || bad "persona de la unidad: estado de cuenta -> $c"
        done
        expect 403 GET "/condos/api/board/units/$U2" -H "Authorization: Bearer $TT"
        expect 403 GET "/condos/api/billing/account-statement?orgId=$ORG_A&unitId=$U2" -H "Authorization: Bearer $TT"
        mine="$(api GET /condos/api/board/units/mine "$TT" | jq -r '[.[].id] | join(",")' 2>/dev/null)"
        [[ "$mine" == "$U1" ]] && ok "GET /units/mine de la 2.ª persona trae la unidad" || bad "GET /units/mine de la 2.ª persona -> [$mine]"
        c="$(code GET "/condos/api/user/users/$C_TWO" "${HS[@]}")"; [[ "$c" == 200 ]] && ok "el supervisor ve a la 2.ª persona (alcance con la lista)" || bad "GET de la 2.ª persona por el supervisor -> $c"
        # S10-05 (S10-REV-01/02): lo que la 2.ª persona reservó o reportó deja de ser suyo al quitarle el acceso
        AM="$(api POST "/condos/api/board/boards/$BOARD_S/amenities" "$TS" '{"name":"Smoke Palapa"}' | jid)"
        D1="$(TZ=America/Mexico_City date -d tomorrow +%Y-%m-%d)"
        RV="$( [[ -n "$AM" ]] && api POST "/condos/api/board/amenities/$AM/reservations" "$TT" "{\"unitId\":\"$U1\",\"date\":\"$D1\"}" | jid)"
        INC="$(api POST "/condos/api/board/boards/$BOARD_S/tasks" "$TT" "{\"title\":\"Smoke fuga 2.a persona\",\"unitId\":\"$U1\"}" | jid)"
        # S11-03 (ARQ-70): no se reporta desde una unidad ajena
        expect 403 POST "/condos/api/board/boards/$BOARD_S/tasks" -H "Authorization: Bearer $TT" -H 'Content-Type: application/json' --data "{\"title\":\"Smoke ajena\",\"unitId\":\"$U2\"}"
        [[ -n "$RV" && -n "$INC" ]] && ok "la 2.ª persona reserva y reporta en su unidad" || bad "no se sembró la reserva/incidencia de la 2.ª persona (amenidad:${AM:+ok} reserva:${RV:+ok} incidencia:${INC:+ok})"
        # S11-07 (ARQ-72): el rango del administrador es inclusivo: from = to = día de la reservación la trae
        if [[ -n "$RV" ]]; then
          n="$(api GET "/condos/api/board/boards/$BOARD_S/reservations?from=$D1&to=$D1" "$TA" | jq -r --arg id "$RV" '[(if type == "array" then . else .content end)[] | select(.id == $id)] | length' 2>/dev/null)"
          [[ "$n" == 1 ]] && ok "ARQ-72: reservas del condominio con from = to = el día de la reservación la incluyen" || bad "ARQ-72: from = to = día de la reservación -> $n (esperado 1)"
        fi
        # S11-02 (ARQ-66, CO-REV-04): la unidad de la reserva y de availability debe ser del condominio del área
        if [[ -n "$AM" ]]; then
          expect 200 GET "/condos/api/board/amenities/$AM/availability?date=$D1&unitId=$U1" -H "Authorization: Bearer $TT"
          expect 403 GET "/condos/api/board/amenities/$AM/availability?date=$D1&unitId=$U2" -H "Authorization: Bearer $TT"
          expect 403 POST "/condos/api/board/amenities/$AM/reservations" -H "Authorization: Bearer $TT" -H 'Content-Type: application/json' --data "{\"unitId\":\"$U2\",\"date\":\"$D1\"}"
        fi
        # S11-06 (BE-11.6-4): la 2.ª persona de la unidad ve la versión para residentes de SU condominio, sin detalle por
        # unidad, proveedor ni archivos aunque pida audience=admin; otro condominio -> 403; un condómino sin unidad -> 403.
        PER="$(TZ=America/Mexico_City date +%Y-%m)"; TODAY="$(TZ=America/Mexico_City date +%Y-%m-%d)"
        api POST "/condos/api/billing/boards/$BOARD_S/expenses?orgId=$ORG_A" "$TA" "{\"concept\":\"Smoke luz\",\"category\":\"SERVICES\",\"providerName\":\"Proveedor Smoke\",\"amount\":\"120.00\",\"method\":\"TRANSFER\",\"expenseDate\":\"$TODAY\",\"receiptFileId\":\"orgs/$ORG_A/boards/$BOARD_S/expense-receipt/00000000-0000-4000-8000-000000000000.pdf\",\"receiptFileName\":\"smoke.pdf\"}" >/dev/null
        FR="$(api GET "/condos/api/board/boards/$BOARD_S/financial-report?period=$PER&audience=admin" "$TT")"
        v="$(jq -r '[.audience, (.expenses.items|length), (.delinquency|has("byUnit")), ([.expenses.items[]|has("providerName") or has("receiptFileId") or has("receiptFileName")]|any), (.expenses.items[0].hasReceipt)] | map(tostring) | join(" ")' <<<"$FR" 2>/dev/null)"
        [[ "$v" == "residents 1 false false true" ]] && ok "residente: versión para residentes sin detalle por unidad ni proveedor ni archivos" || bad "residente: financial-report -> [$v] (esperado 'residents 1 false false true')"
        grep -q "Proveedor Smoke\|smoke.pdf" <<<"$FR" && bad "residente: el JSON trae el proveedor o el archivo" || ok "residente: el JSON no trae el proveedor ni el archivo"
        c="$(code GET "/condos/api/board/boards/$BOARD_S/financial-report/pdf?period=$PER" -H "Authorization: Bearer $TT")"; [[ "$c" == 200 ]] && ok "residente: PDF para residentes -> 200" || bad "residente: PDF -> $c (esperado 200)"
        expect 403 GET "/condos/api/board/boards/$BOARD_A/financial-report?period=$PER" -H "Authorization: Bearer $TT"
        expect 403 GET "/condos/api/board/boards/$BOARD_S/financial-report?period=$PER" -H "Authorization: Bearer $TC"
        expect 403 PUT "/condos/api/board/boards/$BOARD_S/opening-balance" -H "Authorization: Bearer $TT" -H 'Content-Type: application/json' --data '{"amount":"10","asOf":"2026-01-01"}'
        v="$(api GET "/condos/api/board/boards/$BOARD_S/financial-report?period=$PER" "$TA" | jq -r '[.audience, (.expenses.items[0].providerName // "")] | join(" ")' 2>/dev/null)"
        [[ "$v" == "admin Proveedor Smoke" ]] && ok "control: el admin ve la versión de administración con el proveedor" || bad "admin: financial-report -> [$v]"
        c="$(code DELETE "$RES/$C_TWO" "${HS[@]}")"; [[ "$c" == 200 ]] && ok "el supervisor quita el acceso -> 200" || bad "DELETE residents -> $c (esperado 200)"
        expect 403 GET "/condos/api/board/units/$U1" -H "Authorization: Bearer $TT"
        expect 403 GET "/condos/api/billing/account-statement?orgId=$ORG_A&unitId=$U1" -H "Authorization: Bearer $TT"
        expect 403 GET "/condos/api/board/boards/$BOARD_S/financial-report?period=$PER" -H "Authorization: Bearer $TT"
        expect 404 DELETE "$RES/$C_TWO" "${HS[@]}"
        if [[ -n "$RV" && -n "$INC" ]]; then
          expect 403 PATCH "/condos/api/board/reservations/$RV" -H "Authorization: Bearer $TT" -H 'Content-Type: application/json' --data "{\"date\":\"$D1\",\"peopleCount\":1}"
          expect 403 PATCH "/condos/api/board/reservations/$RV/cancel" -H "Authorization: Bearer $TT"
          n="$(api GET /condos/api/board/reservations/mine "$TT" | jq -r --arg id "$RV" '[.[] | select(.id == $id)] | length' 2>/dev/null)"
          [[ "$n" == 0 ]] && ok "sin acceso: su reservación ya no sale en /reservations/mine" || bad "sin acceso: /reservations/mine trae su reservación ($n)"
          expect 403 PUT "/condos/api/board/tasks/$INC" -H "Authorization: Bearer $TT" -H 'Content-Type: application/json' --data '{"title":"Smoke cambio"}'
          n="$(api GET "/condos/api/board/tasks?orgId=$ORG_A&reportedBy=me" "$TT" | jq -r --arg id "$INC" '[.content[] | select(.id == $id)] | length' 2>/dev/null)"
          [[ "$n" == 0 ]] && ok "sin acceso: su incidencia ya no sale en reportedBy=me" || bad "sin acceso: reportedBy=me trae su incidencia ($n)"
          expect 200 GET "/condos/api/board/tasks/$INC" "${HS[@]}"   # el supervisor del condominio la sigue atendiendo
          # S11-03 (ARQ-70): quien sigue en la unidad la sigue viendo (por la unidad de la incidencia), también con boardId
          n="$(api GET "/condos/api/board/tasks?orgId=$ORG_A&reportedBy=me&boardId=$BOARD_S" "$TM" | jq -r --arg id "$INC" '[.content[] | select(.id == $id)] | length' 2>/dev/null)"
          [[ "$n" == 1 ]] && ok "la 1.ª persona sigue viendo la incidencia de la unidad" || bad "la 1.ª persona no ve la incidencia de la unidad ($n)"
          n="$(api GET "/condos/api/board/tasks?orgId=$ORG_A&reportedBy=me&boardId=$BOARD_A" "$TM" | jq -r '.content | length' 2>/dev/null)"
          [[ "$n" == 0 ]] && ok "boardId de otro condominio: lista vacía" || bad "boardId de otro condominio trae $n"
          expect 200 GET "/condos/api/board/$BOARD_S/tasks/$INC/attachments" -H "Authorization: Bearer $TM"
          expect 200 PATCH "/condos/api/board/reservations/$RV/cancel" -H "Authorization: Bearer $TM"
        fi
      fi
    fi
  fi
fi

echo "== S8-02 (ARQ-50): los archivos se autorizan por condominio (SUPERVISOR con la key de un board ajeno -> 403)"
if [[ -z "${TS:-}" || -z "${BOARD_S:-}" || -z "${BOARD_A:-}" ]]; then bad "sin supervisor / boards (S7-01) para probar los archivos por condominio"; else
  PDF_F="$STACK/s8-02.pdf"; printf '%%PDF-1.4\n%%%%EOF\n' >"$PDF_F"
  up() {  # up <token> <purpose> [boardId] -> "código key"
    local args=(--form-string "orgId=$ORG_A" --form-string "purpose=$2" -F "file=@$PDF_F;type=application/pdf")
    [[ -n "${3:-}" ]] && args+=(--form-string "boardId=$3")
    curl -sk --resolve "$API_HOST:$HTTPS_PORT:127.0.0.1" -o "$STACK/up.json" -w '%{http_code}' -X POST \
      -H "Authorization: Bearer $1" "${args[@]}" "https://$API_HOST:$HTTPS_PORT/condos/api/files"
    printf ' %s' "$(jq -r '.key // empty' "$STACK/up.json" 2>/dev/null)"
  }
  read -r c KEY_A <<<"$(up "$TA" expense-receipt "$BOARD_A")"
  if [[ "$c" != 201 || "$KEY_A" != "orgs/$ORG_A/boards/$BOARD_A/expense-receipt/"* ]]; then bad "el admin A no subió el comprobante con el prefijo del board ($c $KEY_A)"; else
    ok "el admin A sube un comprobante con key orgs/{org}/boards/{board}/..."
    expect 403 GET "/condos/api/files/$KEY_A" "${HS[@]}"
    expect 200 GET "/condos/api/files/$KEY_A" "${HA[@]}"
  fi
  read -r c KEY_S <<<"$(up "$TS" task-attachment "$BOARD_S")"
  [[ "$c" == 201 ]] && expect 200 GET "/condos/api/files/$KEY_S" "${HS[@]}" || bad "el supervisor no subió evidencia a su board ($c)"
  read -r c _ <<<"$(up "$TS" task-attachment "$BOARD_A")"
  [[ "$c" == 403 ]] && ok "el supervisor no sube archivos al board ajeno -> 403" || bad "el supervisor sube al board ajeno -> $c (esperado 403)"
  read -r c _ <<<"$(up "$TA" announcement)"
  [[ "$c" == 400 ]] && ok "subir un archivo de condominio sin boardId -> 400" || bad "subir sin boardId -> $c (esperado 400)"

  echo "== S8-01 (ARQ-53): el autor quita su evidencia; queda en la bitácora con su nombre (BE-8.7, user-api)"
  T_S="$(api POST "/condos/api/board/boards/$BOARD_S/tasks" "$TS" '{"title":"Smoke evidencia"}' | jid)"
  ATT="$( [[ -n "$T_S" && -n "${KEY_S:-}" ]] && api POST "/condos/api/board/$BOARD_S/tasks/$T_S/attachments/complete" "$TS" "{\"key\":\"$KEY_S\",\"phase\":\"BEFORE\"}" | jid)"
  if [[ -z "$T_S" || -z "$ATT" ]]; then bad "no se sembró la evidencia (tarea:${T_S:+ok} adjunto:${ATT:+ok})"; else
    perm="$(api GET "/condos/api/board/$BOARD_S/tasks/$T_S/attachments" "$TS" | jq -r '.[0].permissions | "\(.remove)/\(.reasonRequired)"' 2>/dev/null)"
    [[ "$perm" == "true/false" ]] && ok "permissions del autor: quitar sin motivo" || bad "permissions del autor = $perm (esperado true/false)"
    expect 204 POST "/condos/api/board/$BOARD_S/tasks/$T_S/attachments/$ATT/remove" "${HS[@]}" -H 'Content-Type: application/json' --data '{}'
    n="$(api GET "/condos/api/board/$BOARD_S/tasks/$T_S/attachments" "$TS" | jq -r 'length' 2>/dev/null)"
    [[ "$n" == 0 ]] && ok "la evidencia retirada ya no se lista" || bad "el listado trae $n evidencias (esperado 0)"
    who="$(api GET "/condos/api/board/$BOARD_S/tasks/$T_S/events" "$TS" | jq -r '.[0] | "\(.type)/\(.actorName)"' 2>/dev/null)"
    [[ "$who" == "EVIDENCE_REMOVED/Smoke SUPERVISOR" ]] && ok "bitácora: EVIDENCE_REMOVED por Smoke SUPERVISOR" || bad "bitácora = $who (esperado EVIDENCE_REMOVED/Smoke SUPERVISOR)"
    expect 404 POST "/condos/api/board/$BOARD_S/tasks/$T_S/attachments/$ATT/remove" "${HS[@]}" -H 'Content-Type: application/json' --data '{}'
  fi

  echo "== S8-03: reporte de trabajo para el comité (JSON y PDF) con el alcance del supervisor"
  M_FROM="$(TZ=America/Mexico_City date +%Y-%m-01)"; M_TO="$(TZ=America/Mexico_City date +%Y-%m-%d)"
  expect 200 GET "/condos/api/board/boards/$BOARD_S/work-report?from=$M_FROM&to=$M_TO" "${HS[@]}"
  expect 403 GET "/condos/api/board/boards/$BOARD_A/work-report?from=$M_FROM&to=$M_TO" "${HS[@]}"
  expect 403 GET "/condos/api/board/boards/$BOARD_A/work-report/pdf?from=$M_FROM&to=$M_TO" "${HS[@]}"
  expect 400 GET "/condos/api/board/boards/$BOARD_S/work-report?from=2026-12-10&to=2026-12-01" "${HS[@]}"
  hdr="$(curl -sk --resolve "$API_HOST:$HTTPS_PORT:127.0.0.1" -D - -o "$STACK/report.pdf" -H "Authorization: Bearer $TS" \
    "https://$API_HOST:$HTTPS_PORT/condos/api/board/boards/$BOARD_S/work-report/pdf?from=$M_FROM&to=$M_TO" | tr -d '\r')"
  if grep -qi '^content-type: application/pdf' <<<"$hdr" && [[ "$(head -c 5 "$STACK/report.pdf")" == "%PDF-" ]] \
     && grep -qi '^content-disposition: attachment; filename=.*reporte-trabajo-smoke-a2-' <<<"$hdr" && grep -qi '^cache-control: no-store' <<<"$hdr"; then
    ok "PDF del reporte: application/pdf, attachment reporte-trabajo-smoke-a2-…, no-store"
  else bad "PDF del reporte con cabeceras inesperadas: $(grep -iE '^(content-type|content-disposition|cache-control):' <<<"$hdr" | tr '\n' ' ')"; fi

  echo "== TAREAS-ORG: GET /board/tasks/org (todas las tareas de la org; SUPERVISOR solo sus condominios)"
  T_A="$(api POST "/condos/api/board/boards/$BOARD_A/tasks" "$TA" '{"title":"Smoke tarea A1"}' | jid)"
  [[ -n "$T_A" ]] || bad "no se sembró la tarea del board A1"
  bs="$(api GET "/condos/api/board/tasks/org?orgId=$ORG_A&size=200" "$TA" | jq -r '[.content[].boardId] | unique | length' 2>/dev/null)"
  [[ "$bs" == 2 ]] && ok "el admin A ve tareas de sus 2 condominios" || bad "el admin A ve tareas de $bs condominios (esperado 2)"
  bs="$(api GET "/condos/api/board/tasks/org?orgId=$ORG_A&size=200" "$TS" | jq -r '[.content[].boardId] | unique | join(",")' 2>/dev/null)"
  [[ "$bs" == "$BOARD_S" ]] && ok "el supervisor solo recibe tareas de su condominio" || bad "el supervisor recibe tareas de [$bs] (esperado solo $BOARD_S)"
  expect 403 GET "/condos/api/board/tasks/org?orgId=$ORG_A&boardId=$BOARD_A" "${HS[@]}"
  expect 403 GET "/condos/api/board/tasks/org?orgId=$ORG_A" "${HC[@]}"
  expect 403 GET "/condos/api/board/tasks/org?orgId=$ORG_A" "${HB[@]}"

  echo "== S9-01 (ARQ-56/ARQ-55): el OPERATIVO solo lee archivos de condominios con tareas suyas; evidencia retirada -> 404"
  PWD_O="Ci-$(r 12)"; OP_A="op-a-$(r 3)@ci.condosadmin.site"
  OP_ID="$(api POST /condos/api/user/users "$SU" "{\"email\":\"$OP_A\",\"fullName\":\"Smoke OPERATIVO\",\"orgId\":\"$ORG_A\",\"role\":\"OPERATIVO\",\"provisionAccount\":true,\"tempPassword\":\"$PWD_O\"}" | jid)"
  T_O="$( [[ -n "$OP_ID" ]] && api POST "/condos/api/board/boards/$BOARD_S/tasks" "$TA" "{\"title\":\"Smoke tarea del operativo\",\"assigneeId\":\"$OP_ID\"}" | jid)"
  TO="$(login_tok "$OP_A" "$PWD_O")"
  if [[ -z "$OP_ID" || -z "$T_O" || -z "$TO" ]]; then bad "no se sembró el operativo (id:${OP_ID:+ok} tarea:${T_O:+ok} login:${TO:+ok})"; else
    HO=(-H "Authorization: Bearer $TO")
    read -r c KEY_OS <<<"$(up "$TA" expense-receipt "$BOARD_S")"
    [[ "$c" == 201 ]] && expect 200 GET "/condos/api/files/$KEY_OS" "${HO[@]}" || bad "el admin A no subió al board del operativo ($c)"
    [[ -n "${KEY_A:-}" ]] && expect 403 GET "/condos/api/files/$KEY_A" "${HO[@]}"
    [[ -n "${T_A:-}" ]] && expect 403 GET "/condos/api/board/$BOARD_A/tasks/$T_A/attachments" "${HO[@]}"
    expect 200 GET "/condos/api/board/$BOARD_S/tasks/$T_O/attachments" "${HO[@]}"
    # S10-04 (ARQ-49): el operativo asignado no edita campos de la tarea (solo cambia estado); el supervisor sí
    expect 403 PUT "/condos/api/board/tasks/$T_O" "${HO[@]}" -H 'Content-Type: application/json' --data '{"title":"Cambio del operativo"}'
    expect 200 PUT "/condos/api/board/tasks/$T_O" "${HS[@]}" -H 'Content-Type: application/json' --data "{\"title\":\"Smoke tarea del operativo\",\"assigneeId\":\"$OP_ID\"}"
    # S9-06 (decisión de Jorge): tampoco SUBE a un condominio sin tareas suyas; en el suyo sí.
    read -r c _ <<<"$(up "$TO" expense-receipt "$BOARD_A")"
    if [[ "$c" == 403 ]]; then ok "el operativo no sube a un condominio sin tareas suyas -> 403"
    else bad "el operativo sube a un condominio sin tareas -> $c (esperado 403)"; fi
    read -r c KEY_OWN <<<"$(up "$TO" expense-receipt "$BOARD_S")"
    if [[ "$c" == 201 ]]; then
      ok "el operativo sube a su condominio con tareas -> 201"
      expect 200 GET "/condos/api/files/$KEY_OWN" "${HO[@]}"
    else bad "el operativo no pudo subir a su condominio con tareas -> $c (esperado 201)"; fi
    if [[ -n "${KEY_S:-}" && -n "${ATT:-}" ]]; then
      expect 404 GET "/condos/api/files/$KEY_S" "${HO[@]}"
      expect 404 GET "/condos/api/files/$KEY_S" "${HS[@]}"
      expect 200 GET "/condos/api/files/$KEY_S" "${HA[@]}"
    else bad "sin la evidencia retirada de S8-01 para probar ARQ-55"; fi
  fi
fi

echo "== S6-04 (ARQ-32): el límite de PATCH /auth/me/password sobrevive a un reinicio de auth-api"
if [[ -z "${TA:-}" ]]; then bad "sin token del admin A (S6-03) para probar el límite persistente"; else
  wrong='{"currentPassword":"no-es-la-actual","newPassword":"gato verde en la azotea"}'
  codes=()
  for _ in 1 2 3 4 5; do
    codes+=("$(code PATCH /condos/api/auth/me/password -H "Authorization: Bearer $TA" -H 'Content-Type: application/json' --data "$wrong")")
  done
  [[ "${codes[*]}" == "401 401 401 401 401" ]] && ok "5 fallos de la contraseña actual -> 401" || bad "5 fallos -> ${codes[*]} (esperado 401 x5)"
  dc restart auth-api >/dev/null
  for _ in $(seq 1 45); do [[ "$(docker inspect -f '{{.State.Health.Status}}' "$(dc ps -q auth-api)")" == healthy ]] && break; sleep 2; done
  c="$(code PATCH /condos/api/auth/me/password -H "Authorization: Bearer $TA" -H 'Content-Type: application/json' --data "$wrong")"
  [[ "$c" == 429 ]] && ok "tras reiniciar auth-api, el 6.º intento -> 429 (contador en Mongo)" || bad "tras reiniciar auth-api, el 6.º intento -> $c (esperado 429)"
  n="$(mongo_eval 'const c = db.getSiblingDB("condos").password_change_attempts; print(c.getIndexes().filter(i => i.name === "ttl_at" && i.expireAfterSeconds === 900).length)' | tail -n1 | tr -d '\r')"
  [[ "$n" == 1 ]] && ok "password_change_attempts con índice TTL de 900 s" || bad "falta el índice TTL de 900 s en password_change_attempts ($n)"

  echo "== S6-05 (S6-REV-01): 15 PATCH /auth/me/password en paralelo -> como máximo 5 llegan a verificar"
  mongo_eval 'db.getSiblingDB("condos").password_change_attempts.deleteMany({})' >/dev/null
  PAR="$STACK/par-pwd"; mkdir -p "$PAR"
  for i in $(seq 1 15); do
    code PATCH /condos/api/auth/me/password -H "Authorization: Bearer $TA" -H 'Content-Type: application/json' --data "$wrong" >"$PAR/$i" &
  done
  wait
  pcodes="$(cat "$PAR"/* | tr '\n' ' ')"
  n401=0; n429=0; nother=0
  for i in $(seq 1 15); do
    case "$(cat "$PAR/$i")" in 401) n401=$((n401 + 1));; 429) n429=$((n429 + 1));; *) nother=$((nother + 1));; esac
  done
  (( n401 >= 1 && n401 <= 5 && n429 == 15 - n401 && nother == 0 )) \
    && ok "en paralelo: $n401 x 401 y $n429 x 429 (como máximo 5 no-429)" \
    || bad "en paralelo: $n401 x 401, $n429 x 429, $nother otros (esperado <= 5 x 401 y el resto 429): $pcodes"
  n="$(mongo_eval 'print(db.getSiblingDB("condos").password_change_attempts.countDocuments({}))' | tail -n1 | tr -d '\r')"
  [[ "$n" == "$n401" ]] && ok "intentos registrados en Mongo = $n (uno por fallo)" || bad "intentos en Mongo = $n (esperado $n401)"
fi

echo "== S12-02/04: recuperar contraseña (respuesta neutral, enlace de un solo uso) y aviso de privacidad"
body() {  # body <método> <ruta> [args curl...] -> cuerpo de la respuesta vía Traefik
  local m="$1" p="$2"; shift 2
  curl -sk --path-as-is --resolve "$API_HOST:$HTTPS_PORT:127.0.0.1" -X "$m" "$@" "https://$API_HOST:$HTTPS_PORT$p"
}
pj() { code POST "/condos/api/auth/password/$1" -H 'Content-Type: application/json' --data "$2"; }
c1="$(pj forgot "{\"email\":\"$BOOT_EMAIL\"}")"; c2="$(pj forgot "{\"email\":\"nadie-$(r 4)@ci.condosadmin.site\"}")"
[[ "$c1" == 202 && "$c2" == 202 ]] && ok "forgot: correo existente e inexistente -> 202 (neutral)" || bad "forgot existente $c1 / inexistente $c2 (esperado 202 / 202)"
sent=0; for _ in $(seq 1 15); do
  sent="$(dc logs --no-color auth-api 2>&1 | grep -c 'Correo NO enviado (MAIL_DELIVERY=log): plantilla=password-reset' || true)"
  (( sent >= 1 )) && break; sleep 1
done
(( sent == 1 )) && ok "forgot: un solo correo (solo para la cuenta existente), en modo log" || bad "forgot: $sent correos registrados (esperado 1)"
RID="smoke-reset-$(r 4)"; REM="reset-$(r 4)@ci.condosadmin.site"
TOK="$(openssl rand -base64 32 | tr '+/' '-_' | tr -d '=\n')"
TH="$(printf '%s' "$TOK" | sha256sum | cut -d' ' -f1)"
mongo_eval "const d = db.getSiblingDB('condos'); d.auth_account.insertOne({_id:'$RID', email:'$REM', accountVersion:NumberLong(1)}); d.auth_tokens.insertOne({_id:'$TH', accountId:'$RID', purpose:'RESET', createdAt:new Date(), expiresAt:new Date(Date.now()+3600000), usedAt:null})" >/dev/null
chk="$(body POST /condos/api/auth/password/token/check -H 'Content-Type: application/json' --data "{\"token\":\"$TOK\",\"purpose\":\"RESET\"}")"
[[ "$chk" == *'"emailMasked":"r***@ci.condosadmin.site"'* && "$chk" != *"$REM"* ]] && ok "token/check -> correo enmascarado (sin el correo completo)" || bad "token/check inesperado: $chk"
c="$(pj reset "{\"token\":\"$TOK\",\"newPassword\":\"123\"}")"
[[ "$c" == 400 ]] && ok "reset con contraseña débil -> 400 (no consume el enlace)" || bad "reset débil -> $c (esperado 400)"
NEWPWD="Sm0ke-$(r 10)"
c="$(pj reset "{\"token\":\"$TOK\",\"newPassword\":\"$NEWPWD\"}")"
[[ "$c" == 204 ]] && ok "reset con token válido -> 204" || bad "reset con token válido -> $c (esperado 204)"
c="$(pj reset "{\"token\":\"$TOK\",\"newPassword\":\"Otra-$(r 10)\"}")"
[[ "$c" == 410 ]] && ok "token reusado -> 410" || bad "token reusado -> $c (esperado 410)"
c="$(pj token/check "{\"token\":\"$TOK\",\"purpose\":\"RESET\"}")"
[[ "$c" == 410 ]] && ok "token/check de un token usado -> 410" || bad "token/check usado -> $c (esperado 410)"
# La contraseña nueva sirve: 403 (sin organización) en vez de 401 (contraseña incorrecta).
expect_login 403 "$REM" "$NEWPWD" "con la contraseña restablecida (sin org)"
v="$(mongo_eval "print(Number(db.getSiblingDB('condos').auth_account.findOne({_id:'$RID'}).accountVersion))" | tail -n1 | tr -d '\r')"
[[ "$v" == 2 ]] && ok "reset sube accountVersion (1 -> 2: cierra sesiones)" || bad "accountVersion tras reset = $v (esperado 2)"
leaks="$(dc logs --no-color 2>&1 | grep -cF -e "$TOK" -e "$TH" || true)"
[[ "$leaks" == 0 ]] && ok "ni el token ni su hash aparecen en los logs" || bad "el token o su hash aparece $leaks veces en logs"
echo "== S12-06 (S12-REV-02): el servidor exige el aviso de privacidad vigente"
if [[ -z "${ADM_A:-}" || -z "${PWD_A:-}" || -z "${ORG_A:-}" ]]; then bad "sin admin A (S6-03) para probar el aviso de privacidad"; else
  # La cuenta del admin A vuelve a "sin aceptar" y entra de nuevo: su token no lleva pv (1 login más, ver el margen).
  mongo_eval "db.getSiblingDB('condos').auth_account.updateOne({email:'$ADM_A'}, {\$unset:{privacyAcceptedVersion:'', privacyAcceptedAt:''}})" >/dev/null
  TR="$(login_tok_raw "$ADM_A" "$PWD_A")"
  if [[ -z "$TR" ]]; then bad "login del admin A sin aviso aceptado"; else
    me="$(body GET /condos/api/auth/me -H "Authorization: Bearer $TR")"
    PV="$(jq -r '.privacy.currentVersion // empty' <<<"$me" 2>/dev/null)"
    [[ -n "$PV" && "$(jq -r '.privacy.required' <<<"$me" 2>/dev/null)" == true && "$me" == *'"acceptedVersion":null'* ]] \
      && ok "/me: versión vigente del servidor ($PV), required=true, acceptedVersion null" || bad "/me sin privacy esperada: ${me:0:240}"
    HR=(-H "Authorization: Bearer $TR")
    for rq in "GET /condos/api/board/boards?orgId=$ORG_A" "GET /condos/api/billing/stats/summary?orgId=$ORG_A" \
              "GET /condos/api/user/users?orgId=$ORG_A" "GET /condos/api/tenant/$ORG_A" "PATCH /condos/api/auth/users/$OIDV/password"; do
      b="$(body ${rq%% *} "${rq#* }" "${HR[@]}" -H 'Content-Type: application/json' --data '{}' -w ' HTTP%{http_code}')"
      [[ "$b" == *'"code":"PRIVACY_NOT_ACCEPTED"'*' HTTP403' ]] && ok "sin aceptar -> 403 PRIVACY_NOT_ACCEPTED en ${rq}" || bad "sin aceptar en ${rq}: ${b: -160}"
    done
    expect 200 GET /condos/api/auth/me "${HR[@]}"
    expect 401 POST /condos/api/auth/me/privacy-acceptance -H 'Content-Type: application/json' --data "{\"version\":\"$PV\"}"
    expect 409 POST /condos/api/auth/me/privacy-acceptance "${HR[@]}" -H 'Content-Type: application/json' --data '{"version":"smoke-anterior"}'
    acc="$(body POST /condos/api/auth/me/privacy-acceptance "${HR[@]}" -H 'Content-Type: application/json' --data "{\"version\":\"$PV\"}")"
    TN="$(jq -r '.token // empty' <<<"$acc" 2>/dev/null)"
    if [[ -z "$TN" ]]; then bad "aceptar el aviso no devolvió token: ${acc:0:160}"; else
      ok "aceptar la versión vigente -> token renovado"
      c="$(code GET "/condos/api/board/boards?orgId=$ORG_A" -H "Authorization: Bearer $TN")"
      [[ "$c" =~ ^2 ]] && ok "con el token renovado -> $c en board" || bad "con el token renovado -> $c en board (esperado 2xx)"
      c="$(code GET "/condos/api/user/users?orgId=$ORG_A" -H "Authorization: Bearer $TN")"
      [[ "$c" =~ ^2 ]] && ok "con el token renovado -> $c en user" || bad "con el token renovado -> $c en user (esperado 2xx)"
      e1="$(python3 -c 'import sys,json,base64;p=sys.argv[1].split(".")[1];print(json.loads(base64.urlsafe_b64decode(p+"="*(-len(p)%4)))["exp"])' "$TR" 2>/dev/null)"
      e2="$(python3 -c 'import sys,json,base64;p=sys.argv[1].split(".")[1];print(json.loads(base64.urlsafe_b64decode(p+"="*(-len(p)%4)))["exp"])' "$TN" 2>/dev/null)"
      [[ -n "$e1" && "$e1" == "$e2" ]] && ok "el token renovado conserva el vencimiento (exp $e1)" || bad "exp distinto al renovar: $e1 vs $e2"
      me="$(body GET /condos/api/auth/me -H "Authorization: Bearer $TN")"
      [[ "$me" == *"\"acceptedVersion\":\"$PV\""* && "$(jq -r '.privacy.required' <<<"$me" 2>/dev/null)" == false ]] \
        && ok "/me: aceptación guardada (versión vigente, required=false)" || bad "/me tras aceptar: ${me:0:240}"
    fi
  fi
fi

# Margen para que el cubo del límite de login (1 cada 6 s) se reponga antes de su propia verificación
# (+18 s por los 3 logins de S6-03, +6 s por el del supervisor de S7-01, +6 s por el del operativo de S9-01,
# +12 s por los 2 de las personas de la unidad de S10-03, +6 s por el de la contraseña restablecida de S12-02 y +6 s
# por el del admin A sin aviso aceptado de S12-06).
sleep 66

echo "== S3-12 / SEC-12: límite de intentos de login en Traefik (QA-S3-12d)"
# 10/min por IP de la conexión con ráfaga de 10: el 11.º seguido da 429. Las 2 de "Cuentas" ya se
# repusieron (1 cada 6 s). Se usan credenciales inválidas: no importa el resultado, solo el 429.
bad_login='{"email":"nadie@ci.invalid","password":"x"}'
codes=()
for _ in $(seq 1 11); do
  codes+=("$(code POST /condos/api/auth/login -H 'Content-Type: application/json' --data "$bad_login")")
done
n429=0; for c in "${codes[@]}"; do [[ "$c" == 429 ]] && n429=$((n429 + 1)); done
[[ "${codes[0]}" != 429 ]] && ok "1.er intento no limitado (${codes[0]})" || bad "1.er intento ya da 429"
[[ "${codes[10]}" == 429 ]] && ok "11.º intento en el mismo minuto -> 429" || bad "11.º intento esperado 429, obtuvo ${codes[10]} (${codes[*]})"
(( n429 <= 1 )) && ok "solo se limitó lo que excede 10 ($n429 x 429)" || bad "se limitaron $n429 de 11 (${codes[*]})"
# Sin confiar en cabeceras del cliente: cambiar X-Forwarded-For / X-Real-IP no da otra cuota.
c="$(code POST /condos/api/auth/login -H 'Content-Type: application/json' -H 'X-Forwarded-For: 203.0.113.7' \
      -H 'X-Real-IP: 203.0.113.8' --data "$bad_login")"
[[ "$c" == 429 ]] && ok "X-Forwarded-For/X-Real-IP falsos no evitan el límite (429)" || bad "con X-Forwarded-For falso -> $c (esperado 429)"
# Variantes de la ruta que podrían saltarse el router r-auth-login: nunca deben llegar al login sin límite.
for v in /condos/api/auth/login/ '/condos/api/auth/%6Cogin' /condos/api/auth//login /condos/api/auth/./login; do
  c="$(code POST "$v" -H 'Content-Type: application/json' --data "$bad_login")"
  [[ "$c" == 429 || "$c" == 400 || "$c" == 404 || "$c" == 405 ]] && ok "POST $v -> $c (sin login sin límite)" || bad "POST $v -> $c (¿login sin límite?)"
done
c="$(code GET /condos/api/auth/me)"
[[ "$c" != 429 ]] && ok "el resto de /auth no se limita (GET /auth/me -> $c)" || bad "GET /auth/me -> 429"

echo "== Sprint 3: rutas nuevas sin token -> 401 (SEC-25, S3-04, S3-05, S3-12)"
OID=000000000000000000000001
expect 401 GET  /condos/api/auth/me
expect 401 PATCH /condos/api/auth/me/password -H 'Content-Type: application/json' --data '{}'
expect 401 GET  "/condos/api/board/boards/$OID/payment-info"
expect 401 PUT  "/condos/api/board/boards/$OID/payment-info" -H 'Content-Type: application/json' --data '{}'
expect 401 GET  "/condos/api/billing/account-statement/summary?orgId=$OID&unitId=$OID"
expect 401 GET  "/condos/api/board/reports?orgId=$OID&from=2026-01-01&to=2026-01-31"
expect 401 GET  "/condos/api/board/tasks/stats/open-count?orgId=$OID"
# PUT /internal/users/{id}/email (S3-12) es interno: por Traefik nunca se enruta.
expect 404 PUT  "/internal/users/$OID/email" -H 'Content-Type: application/json' --data '{}'
# 403 cruzado entre orgs y CONDOMINO PUT 403: ver la sección S6-03.

echo "== S3-10: imágenes sin root, java PID 1, memoria y apagado ordenado (QA-S3-10e/f/g/i/l)"
APIS="auth-api user-api tenant-api board-api billing-api"
for svc in $APIS; do
  cid="$(dc ps -q "$svc")"
  img="$(docker inspect -f '{{.Config.Image}}' "$cid")"
  u="$(docker run --rm --entrypoint id "$img" -u)"
  [[ "$u" == 10001 ]] && ok "$svc: id -u = $u (no root, fijo)" || bad "$svc: id -u = $u (esperado 10001)"
  cu="$(docker inspect -f '{{.Config.User}}' "$img")"
  [[ -n "$cu" && "$cu" != 0* && "$cu" != root* ]] && ok "$svc: Config.User=$cu" || bad "$svc: Config.User vacío o root ($cu)"
  pid1="$(dc exec -T "$svc" cat /proc/1/cmdline | tr '\0' ' ')"
  [[ "$pid1" == java\ * ]] && ok "$svc: PID 1 es java" || bad "$svc: PID 1 no es java ($pid1)"
  [[ "$(docker inspect -f '{{.HostConfig.ReadonlyRootfs}}' "$cid")" == true ]] && ok "$svc: rootfs de solo lectura" || bad "$svc: rootfs escribible"
  [[ "$(docker inspect -f '{{.State.Health.Status}}' "$cid")" == healthy ]] && ok "$svc: healthy" || bad "$svc: no healthy"
  lim="$(docker inspect -f '{{.HostConfig.Memory}}' "$cid")"
  heap="$(dc exec -T "$svc" java -XX:+PrintFlagsFinal -version 2>/dev/null | awk '$2=="MaxHeapSize"{print $4}')"
  if (( lim > 0 )) && [[ "$heap" =~ ^[0-9]+$ ]] && (( heap * 100 / lim >= 70 && heap * 100 / lim <= 76 )); then
    ok "$svc: MaxHeapSize $((heap / 1048576)) MiB = $((heap * 100 / lim)) % de mem_limit $((lim / 1048576)) MiB"
  else bad "$svc: MaxHeapSize ${heap:-?} vs mem_limit $lim (esperado ~75 %)"; fi
done
# Escritura sin root: Tomcat/multipart y hsperfdata usan /tmp (tmpfs); nada de AccessDenied en los logs.
den="$(dc logs --no-color $APIS 2>&1 | grep -ciE 'AccessDeniedException|Read-only file system|Permission denied' || true)"
[[ "$den" == 0 ]] && ok "sin errores de permisos de archivos en los logs" || bad "$den errores de permisos de archivos en los logs"
# Apagado: SIGTERM -> Spring "Graceful shutdown" y salida 143 (no 137 = SIGKILL) en menos de 10 s.
for svc in billing-api board-api tenant-api user-api auth-api; do
  cid="$(dc ps -q "$svc")"
  t0="$(date +%s%N)"; docker stop -t 10 "$cid" >/dev/null; t1="$(date +%s%N)"
  ms=$(( (t1 - t0) / 1000000 ))
  rc="$(docker inspect -f '{{.State.ExitCode}}' "$cid")"
  g="$(docker logs "$cid" 2>&1 | grep -c 'Graceful shutdown complete' || true)"
  if [[ "$rc" == 143 ]] && (( ms < 10000 )) && (( g > 0 )); then ok "$svc: docker stop en ${ms} ms, exit 143, graceful"
  else bad "$svc: docker stop ${ms} ms, exit $rc, 'Graceful shutdown complete' x$g"; fi
done

echo "== Puertos publicados: solo Traefik 80/443"
pub="$(docker ps --filter label=com.docker.compose.project=condos --format '{{.Names}} {{.Ports}}' | grep -- '->' | grep -v traefik || true)"
[[ -z "$pub" ]] && ok "ningún otro contenedor publica puertos" || bad "puertos publicados fuera de Traefik: $pub"

echo
if (( FAILS > 0 )); then echo "compose-smoke: $FAILS verificaciones fallidas"; exit 1; fi
echo "compose-smoke: todo OK"
