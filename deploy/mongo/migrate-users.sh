#!/usr/bin/env bash
# S5-04 (ARQ-26): crea o actualiza los usuarios de Mongo por servicio en un volumen EXISTENTE (prod o la Mac).
# En un volumen nuevo ya los crea initdb (deploy/mongo/initdb/03-service-users.js); este script corre el MISMO
# archivo con `mongosh --file` dentro del contenedor mongo. Es idempotente.
#
# Sin contraseñas en argv: el .js se autentica como root con process.env del contenedor (MONGO_INITDB_ROOT_*)
# y lee las credenciales de cada servicio de MONGO_<SERVICIO>_API_USER / _PASSWORD (también del entorno).
# El contenedor mongo debe estar arriba con el compose y el .env ACTUALES (`up -d mongo` lo recrea si cambiaron).
# Hay que correrlo en cada versión que agrega colecciones a un rol (p. ej. S11-06: board_opening_balances y
# board_opening_balance_audit para board-api; S12-02/03: auth_tokens y auth_rate_limits para auth-api); sin eso,
# la operación nueva falla con Unauthorized (código 13).
#
# Uso:
#   sudo deploy/mongo/migrate-users.sh            # servidor: /opt/condos/.env + compose de prod (lib.sh)
#   source deploy/mongo/migrate-users.sh && mongo_migrate_users <comando compose...>   # desde otro script
#     p. ej. up.sh:  mongo_migrate_users dc     (dc = función que arma `podman compose ...`)
# shellcheck shell=bash

MONGO_USERS_JS=/docker-entrypoint-initdb.d/03-service-users.js

mongo_migrate_users() {  # mongo_migrate_users <compose...>  (función o comando que acepte "exec -T mongo ...")
  "$@" exec -T mongo mongosh --quiet --norc --file "$MONGO_USERS_JS"
}

if [[ "${BASH_SOURCE[0]}" == "$0" ]]; then
  set -euo pipefail
  # shellcheck disable=SC2034 # lo usa log() de lib.sh
  SCRIPT_NAME=migrate-users
  # shellcheck source=../lib.sh
  source "$(cd "$(dirname "$0")/.." && pwd)/lib.sh"
  check_env_file
  # `exec` no necesita API_TAG/WEB_TAG reales, pero compose interpola todo el archivo (igual que backup.sh).
  export API_TAG="${API_TAG:-v0.0.0}" WEB_TAG="${WEB_TAG:-v0.0.0}"
  log "usuarios de Mongo por servicio (idempotente)"
  mongo_migrate_users dc
  log "listo"
fi
