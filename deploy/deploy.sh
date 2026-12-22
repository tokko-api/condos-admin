#!/usr/bin/env bash
# Despliegue por tag inmutable (S2-07). Corre en el servidor como root (vía sudo desde
# el usuario `deploy`, ver dispatch.sh y GO-LIVE §3). Nunca construye imágenes.
#
#   deploy.sh --api v0.2.0 --web v0.2.0     despliega esa release
#   deploy.sh --status                      release activa, RELEASES y estado de contenedores
#
# Pasos: valida tags -> valida .env (lib.sh + check-env.sh) -> compose config -> pull -> up --wait (healthchecks)
#        -> registra en RELEASES (con digests) -> poda imágenes (conserva 3 releases).
# Si los healthchecks no quedan en verde dentro de WAIT_TIMEOUT, hace ROLLBACK AUTOMÁTICO
# a la release activa anterior y sale con código 2 (3 si el rollback también falla).
set -euo pipefail
SCRIPT_NAME=deploy
# shellcheck source=deploy/lib.sh
source "$(dirname "$(readlink -f "$0")")/lib.sh"

usage() { echo "uso: deploy.sh --api vX.Y.Z[-rcN] --web vX.Y.Z[-rcN] | --status" >&2; exit 64; }

status() {
  echo "== Release activa"
  current_release 2>/dev/null | awk -F'\t' '{print "api="$1"  web="$2}' || echo "(sin RELEASES)"
  echo "== Últimos eventos (RELEASES)"
  if [[ -f "$RELEASES_FILE" ]]; then tail -n 10 "$RELEASES_FILE" | cut -f1-4; else echo "(vacío)"; fi
  echo "== Contenedores"
  local api web
  if IFS=$'\t' read -r api web _ < <(current_release 2>/dev/null); then
    API_TAG="$api" WEB_TAG="$web" dc ps --format 'table {{.Service}}\t{{.Image}}\t{{.Status}}'
  else
    docker ps --filter "label=com.docker.compose.project=$PROJECT" --format 'table {{.Names}}\t{{.Image}}\t{{.Status}}'
  fi
  echo "== Último backup"
  cat /var/lib/condos/backup-status 2>/dev/null || echo "(sin estado de backup)"
}

API=""; WEB=""
while (($#)); do
  case "$1" in
    --api) API="${2:-}"; shift 2 || usage ;;
    --web) WEB="${2:-}"; shift 2 || usage ;;
    --status) status; exit 0 ;;
    *) usage ;;
  esac
done
[[ -n "$API" && -n "$WEB" ]] || usage
validate_tag "$API" "tag de API"
validate_tag "$WEB" "tag de web"

[[ "$(id -u)" == "0" ]] || die "debe correr como root (sudo)"
acquire_lock
check_env_file
# S9-04: variables obligatorias, sin valores de ejemplo/dev, longitudes mínimas y sin secretos repetidos.
"$(dirname "$(readlink -f "$0")")/check-env.sh" "$ENV_FILE" || die "el .env no pasó check-env.sh (ver GO-LIVE §2)"

start=$(date +%s)
log "deploy api=$API web=$WEB"

API_TAG="$API" WEB_TAG="$WEB" dc config -q || die "docker compose config falló (variables faltantes en $ENV_FILE)"

log "pull de imágenes"
API_TAG="$API" WEB_TAG="$WEB" dc pull --quiet || die "pull falló (¿tag inexistente o login a GHCR vencido?)"

digests="$(collect_digests "$API" "$WEB")" || die "no se pudieron leer los digests de las imágenes descargadas"

prev=""
if prev="$(current_release 2>/dev/null)"; then
  log "release activa antes del deploy: $(cut -f1,2 <<<"$prev" | tr '\t' ' ')"
else
  prev=""
  log "primer deploy (no hay release previa: no habrá rollback automático)"
fi

if compose_up "$API" "$WEB"; then
  record_release deploy "$API" "$WEB" "$digests"
  prune_images
  log "OK api=$API web=$WEB en $(( $(date +%s) - start ))s"
  exit 0
fi

log "los healthchecks NO quedaron en verde en ${WAIT_TIMEOUT}s"
API_TAG="$API" WEB_TAG="$WEB" dc ps --format 'table {{.Service}}\t{{.Status}}' >&2 || true
record_release failed "$API" "$WEB" "$digests"

if [[ -z "$prev" ]]; then
  die "primer deploy fallido; el stack queda como está. Revisa: docker compose logs" 3
fi

IFS=$'\t' read -r p_api p_web _ <<<"$prev"
log "ROLLBACK AUTOMÁTICO a api=$p_api web=$p_web"
if compose_up "$p_api" "$p_web"; then
  record_release rollback "$p_api" "$p_web" "$(collect_digests "$p_api" "$p_web" || echo -)"
  log "rollback OK en $(( $(date +%s) - start ))s; la release $API/$WEB quedó marcada como failed"
  exit 2
fi
die "el rollback automático también falló: intervención manual (rollback.sh / logs)" 3
