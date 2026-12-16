#!/usr/bin/env bash
# Rollback a la release buena anterior (S2-07). Corre como root (sudo desde `deploy`).
#
#   rollback.sh            vuelve a la release previa registrada en RELEASES
#
# - Si RELEASES no existe o no hay release anterior válida: mensaje claro y NO toca el stack
#   (QA-S2-07h).
# - Se salta releases marcadas "failed" (p. ej. si el deploy anterior también falló).
# - Verifica que los digests locales coincidan con los registrados; si la imagen ya no está
#   local, la vuelve a bajar de GHCR y exige el mismo digest.
# - Objetivo: healthchecks en verde en <= 5 min (se imprime el tiempo medido).
set -euo pipefail
SCRIPT_NAME=rollback
# shellcheck source=deploy/lib.sh
source "$(dirname "$(readlink -f "$0")")/lib.sh"

(($# == 0)) || { echo "uso: rollback.sh (sin argumentos)" >&2; exit 64; }
[[ "$(id -u)" == "0" ]] || die "debe correr como root (sudo)"

[[ -f "$RELEASES_FILE" ]] || die "no existe $RELEASES_FILE: no hay historial de releases; no se toca el stack"
cur="$(current_release)" || die "RELEASES no tiene ninguna release activa; no se toca el stack"
target="$(rollback_target)" || die "no hay una release anterior válida a la cual volver (solo existe la activa o las demás están marcadas failed); no se toca el stack"

acquire_lock
check_env_file
start=$(date +%s)

IFS=$'\t' read -r c_api c_web _ <<<"$cur"
IFS=$'\t' read -r t_api t_web t_digests <<<"$target"
validate_tag "$t_api" "tag de API en RELEASES"
validate_tag "$t_web" "tag de web en RELEASES"
log "rollback de api=$c_api web=$c_web  ->  api=$t_api web=$t_web"

verify_digests() {
  local actual
  actual="$(collect_digests "$t_api" "$t_web")" || return 1
  [[ "$t_digests" == "-" || "$actual" == "$t_digests" ]]
}

if ! verify_digests; then
  log "imágenes locales ausentes o con otro digest: pull de GHCR"
  API_TAG="$t_api" WEB_TAG="$t_web" dc pull --quiet || die "pull falló; no se toca el stack"
  verify_digests || die "el digest en GHCR NO coincide con el registrado en RELEASES (¿tag sobrescrito?); no se toca el stack"
fi

if compose_up "$t_api" "$t_web"; then
  record_release failed "$c_api" "$c_web" "-"
  record_release rollback "$t_api" "$t_web" "$t_digests"
  log "ROLLBACK OK en $(( $(date +%s) - start ))s (objetivo <= 300s)"
  exit 0
fi

log "la release destino no quedó sana en ${WAIT_TIMEOUT}s; se intenta restaurar api=$c_api web=$c_web"
if compose_up "$c_api" "$c_web"; then
  die "rollback fallido; se restauró la release que estaba activa ($c_api/$c_web)" 2
fi
die "rollback fallido y la release activa tampoco levanta: intervención manual (docker compose logs)" 3
