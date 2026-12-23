#!/usr/bin/env bash
# Spike A1 (Sprint 2, día 1): Mongo 7 como replica set de 1 nodo con keyFile + auth,
# con el MISMO servicio `mongo` de deploy/docker-compose.prod.yml. Sirve para Docker
# (CI, droplet) y para Podman en la Mac de Jorge:
#
#   ENGINE=podman deploy/spike/mongo-rs-spike.sh     # Mac: podman machine + podman compose
#   ENGINE=docker deploy/spike/mongo-rs-spike.sh     # Linux / droplet / CI
#
# Verifica:
#   1. initdb (deploy/mongo/initdb/03-service-users.js, S5-04) corre con --replSet + --keyFile
#      (docker-entrypoint.sh los quita en el arranque temporal de initdb).
#   2. El healthcheck inicia rs0 y queda healthy solo como PRIMARY.
#   3. El usuario de app (readWrite en condos) autentica con ?replicaSet=rs0&authSource=condos.
#   4. Una TRANSACCIÓN multi-documento hace commit y otra hace abort (lo que usará billing).
#   5. El usuario de app NO puede leer la base admin.
#   6. Reinicio del contenedor: rs0 sigue, PRIMARY de nuevo, datos intactos, init idempotente.
# Al terminar baja el stack y borra el volumen (KEEP=1 para conservarlo).
# Comillas simples a propósito: las variables se expanden DENTRO del contenedor.
# shellcheck disable=SC2016,SC2015
set -euo pipefail

ENGINE="${ENGINE:-docker}"
ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
WORK="$(mktemp -d "${TMPDIR:-/tmp}/condos-rs-spike.XXXXXX")"
PROJECT="condos-rs-spike"
pass=0; fail=0
ok()  { echo "  OK    $*"; pass=$((pass + 1)); }
bad() { echo "  FALLA $*"; fail=$((fail + 1)); }

cp -R "$ROOT/deploy/." "$WORK/"
openssl rand -base64 756 > "$WORK/mongo-keyfile"; chmod 400 "$WORK/mongo-keyfile"
r() { openssl rand -hex "$1"; }
ROOT_U="root$(r 3)"; ROOT_P="$(r 16)"; APP_U="billing$(r 3)"; APP_P="$(r 16)"  # S5-04: usuario de billing-api
# El compose de prod interpola todas las variables: valores ficticios para los demás servicios.
cat > "$WORK/.env" <<EOF
MONGO_KEYFILE=$WORK/mongo-keyfile
MONGO_INITDB_ROOT_USERNAME=$ROOT_U
MONGO_INITDB_ROOT_PASSWORD=$ROOT_P
MONGO_BILLING_API_USER=$APP_U
MONGO_BILLING_API_PASSWORD=$APP_P
MONGO_AUTH_API_USER=auth$(r 3)
MONGO_AUTH_API_PASSWORD=$(r 16)
MONGO_USER_API_USER=user$(r 3)
MONGO_USER_API_PASSWORD=$(r 16)
MONGO_TENANT_API_USER=tenant$(r 3)
MONGO_TENANT_API_PASSWORD=$(r 16)
MONGO_BOARD_API_USER=board$(r 3)
MONGO_BOARD_API_PASSWORD=$(r 16)
MONGO_BACKUP_USER=backup$(r 3)
MONGO_BACKUP_PASSWORD=$(r 16)
ACME_EMAIL=spike@example.invalid
JWT_SECRET=unused
INTERNAL_AUTH_USER_SECRET=unused
INTERNAL_BOARD_SECRET=unused
INTERNAL_USER_BOARD_SECRET=unused
INTERNAL_BILLING_BOARD_SECRET=unused
INTERNAL_AUTH_TENANT_SECRET=unused
INTERNAL_AUTH_BOARD_SECRET=unused
INTERNAL_AUTH_BILLING_SECRET=unused
S3_ENDPOINT=unused
S3_REGION=unused
S3_BUCKET=unused
S3_ACCESS_KEY=unused
S3_SECRET_KEY=unused
MAILGUN_API_KEY=unused
MAILGUN_DOMAIN=unused
API_TAG=v0.0.0
WEB_TAG=v0.0.0
EOF

dc() { "$ENGINE" compose --project-name "$PROJECT" --env-file "$WORK/.env" -f "$WORK/docker-compose.prod.yml" "$@"; }
cleanup() { [[ -n "${KEEP:-}" ]] || dc down -v >/dev/null 2>&1 || true; rm -rf "$WORK"; }
trap cleanup EXIT

wait_healthy() {
  local cid st i
  cid="$(dc ps -q mongo)"
  for i in $(seq 1 60); do
    st="$("$ENGINE" inspect -f '{{.State.Health.Status}}' "$cid" 2>/dev/null || echo none)"
    [[ "$st" == healthy ]] && { echo "  (healthy en ~$((i * 3)) s)"; return 0; }
    sleep 3
  done
  dc logs --tail 80 mongo; return 1
}
msh() {  # msh <usuario> <pwd> <authdb> <js>
  dc exec -T mongo mongosh --quiet --norc "mongodb://$1:$2@mongo:27017/condos?replicaSet=rs0&authSource=$3" --eval "$4"
}

echo "== $ENGINE: $("$ENGINE" --version)"
echo "== 1-2. Primer arranque (initdb + rs.initiate desde el healthcheck)"
dc up -d mongo
wait_healthy && ok "mongo healthy (PRIMARY)" || { bad "mongo no quedó healthy"; exit 1; }
out="$(msh "$ROOT_U" "$ROOT_P" admin 'print(rs.status().set + " " + rs.status().members[0].stateStr + " " + rs.conf().members[0].host)')"
[[ "$out" == "rs0 PRIMARY mongo:27017" ]] && ok "rs.status: $out" || bad "rs.status inesperado: $out"

echo "== 3. Usuario de servicio (billing-api, S5-04)"
out="$(msh "$APP_U" "$APP_P" condos 'db.charges.insertOne({a:1}); print(db.charges.countDocuments())')"
[[ "$out" == "1" ]] && ok "usuario de billing autentica y escribe en condos.charges" || bad "app user: $out"

echo "== 4. Transacciones"
out="$(msh "$APP_U" "$APP_P" condos '
  const s = db.getMongo().startSession(); const c = s.getDatabase("condos").charges;
  s.startTransaction(); c.insertOne({tx:"commit"}); c.insertOne({tx:"commit"}); s.commitTransaction();
  s.startTransaction(); c.insertOne({tx:"abort"}); s.abortTransaction(); s.endSession();
  print(db.charges.countDocuments({tx:"commit"}) + "/" + db.charges.countDocuments({tx:"abort"}))')"
[[ "$out" == "2/0" ]] && ok "commit=2 abort=0" || bad "transacciones: $out"

echo "== 5. Mínimo privilegio"
if msh "$APP_U" "$APP_P" condos 'db.getSiblingDB("admin").system.users.find().toArray()' >/dev/null 2>&1; then
  bad "el usuario de app puede leer admin.system.users"
else ok "app user sin acceso a admin"; fi
if "$ENGINE" port "$(dc ps -q mongo)" 27017 >/dev/null 2>&1; then bad "27017 publicado en el host"; else ok "27017 no publicado"; fi

echo "== 6. Reinicio"
dc restart mongo >/dev/null
wait_healthy && ok "healthy tras reinicio" || bad "no volvió a healthy"
out="$(msh "$APP_U" "$APP_P" condos 'print(db.charges.countDocuments())')"
[[ "$out" == "3" ]] && ok "datos intactos (3 docs)" || bad "datos tras reinicio: $out"
out="$(dc exec -T mongo sh -c 'mongosh --quiet --norc -u "$MONGO_INITDB_ROOT_USERNAME" -p "$MONGO_INITDB_ROOT_PASSWORD" --authenticationDatabase admin /opt/condos/rs-init.js; echo rc=$?')"
[[ "$out" == *"rc=0"* && "$out" != *initiate* ]] && ok "rs-init idempotente (no re-inicia)" || bad "rs-init: $out"

echo
echo "Spike A1: $pass OK, $fail fallas"
(( fail == 0 ))
