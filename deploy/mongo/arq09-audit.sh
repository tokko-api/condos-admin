#!/usr/bin/env bash
# S11-01 (ARQ-09): auditoría de UNA sola vez de datos legados (billing con orgId ≠ el del board; membresías inyectadas,
# p. ej. SUPERADMIN en orgs de clientes). Ver deploy/mongo/arq09-audit.js y GO-LIVE §5.
#
#   sudo deploy/mongo/arq09-audit.sh            # solo reporte; sale con 3 si hay hallazgos
#   sudo deploy/mongo/arq09-audit.sh --apply    # corrige (antes: backup.sh) y revoca sesiones de los perfiles tocados
#
# Sin contraseñas en argv: el .js llega por stdin al contenedor mongo y se autentica como root con process.env
# (MONGO_INITDB_ROOT_*). Requiere el contenedor mongo arriba con el compose y el .env actuales.
set -euo pipefail
# shellcheck disable=SC2034 # lo usa log() de lib.sh
SCRIPT_NAME=arq09-audit
HERE="$(cd "$(dirname "$0")" && pwd)"
# shellcheck source=../lib.sh
source "$HERE/../lib.sh"

APPLY=0
case "${1:-}" in
  "") ;;
  --apply) APPLY=1 ;;
  *) die "uso: $0 [--apply]" 2 ;;
esac

check_env_file
export API_TAG="${API_TAG:-v0.0.0}" WEB_TAG="${WEB_TAG:-v0.0.0}"   # compose interpola todo el archivo
log "auditoría ARQ-09 ($([[ $APPLY == 1 ]] && echo 'CORRECCIÓN' || echo 'solo reporte'))"
rc=0
dc exec -T -e "ARQ09_APPLY=$APPLY" mongo mongosh --quiet --norc --file /dev/stdin <"$HERE/arq09-audit.js" || rc=$?
case "$rc" in
  0) log "listo" ;;
  3) log "hay hallazgos: revisar el reporte y, tras un backup, correr con --apply" ;;
  *) die "la auditoría falló (código $rc)" "$rc" ;;
esac
exit "$rc"
