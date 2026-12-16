#!/usr/bin/env bash
# Comando forzado de SSH para el usuario `deploy` (S2-07, Seguridad §2).
# authorized_keys de /home/deploy/.ssh:
#   restrict,command="/opt/condos/deploy/dispatch.sh" ssh-ed25519 AAAA... deploy-condos
#
# Solo acepta (en SSH_ORIGINAL_COMMAND):
#   deploy <api_tag> <web_tag>
#   rollback
#   status
# Nada se evalúa con el shell: se separa por espacios y se valida cada parte.
# Ejecuta los scripts como root con sudo (regla NOPASSWD limitada en
# /etc/sudoers.d/condos-deploy). Los scripts son de root y `deploy` no puede editarlos.
set -euo pipefail

DEPLOY_DIR="/opt/condos/deploy"
TAG_RE='^v[0-9]+\.[0-9]+\.[0-9]+(-rc[0-9]+)?$'

cmd="${SSH_ORIGINAL_COMMAND:-status}"
[[ "${#cmd}" -le 80 && "$cmd" =~ ^[a-z0-9.\ -]+$ ]] || { echo "comando rechazado" >&2; exit 64; }
read -r -a argv <<<"$cmd"

logger -t condos-dispatch -- "user=${USER:-?} from=${SSH_CLIENT:-local} cmd=${cmd}" 2>/dev/null || true

case "${argv[0]:-}" in
  deploy)
    [[ ${#argv[@]} -eq 3 && "${argv[1]}" =~ $TAG_RE && "${argv[2]}" =~ $TAG_RE ]] \
      || { echo "uso: deploy <vX.Y.Z[-rcN]> <vX.Y.Z[-rcN]>" >&2; exit 64; }
    exec sudo -n "$DEPLOY_DIR/deploy.sh" --api "${argv[1]}" --web "${argv[2]}"
    ;;
  rollback)
    [[ ${#argv[@]} -eq 1 ]] || { echo "uso: rollback" >&2; exit 64; }
    exec sudo -n "$DEPLOY_DIR/rollback.sh"
    ;;
  status)
    [[ ${#argv[@]} -eq 1 ]] || { echo "uso: status" >&2; exit 64; }
    exec sudo -n "$DEPLOY_DIR/deploy.sh" --status
    ;;
  *)
    echo "comandos permitidos: deploy <api> <web> | rollback | status" >&2
    exit 64
    ;;
esac
