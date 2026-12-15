#!/usr/bin/env bash
# Copia EXTERNA de los backups de producción (S2-13, decisión D6, cierra S2-SEC-01).
# Corre en la Mac mini M2 de Jorge (macOS, Apple Silicon) desde launchd
# (com.condomina.pull-backups.plist). Descarga de DO Spaces con una llave de SOLO LECTURA
# los `condos-*.tar.age` que sube deploy/backup.sh, con retención local propia.
#
# Garantías:
# - `rclone copy --immutable`: nunca borra ni sobrescribe lo local por lo remoto. Si alguien
#   borra o reemplaza los objetos en Spaces (droplet comprometido), la copia local no cambia.
# - Verifica el SHA-256 de cada archivo contra su `.sha256` (además del MD5/tamaño de rclone).
#   Un archivo que no cuadra va a `quarantine/` y se alerta.
# - Retención local independiente (RETENTION_DAYS, 30 por defecto) que SOLO se aplica si el
#   backup más reciente está al día y hay al menos MIN_KEEP copias verificadas: si el droplet
#   deja de subir, la Mac no borra nada.
# - Alerta (notificación de macOS + código de salida != 0) si el backup más reciente tiene
#   más de MAX_AGE_HOURS (26) horas, si falla la descarga o si una suma no coincide.
# - Prueba de descifrado OPCIONAL (AGE_VERIFY=1): `age -d` del más reciente leyendo la llave
#   privada del Llavero o de un archivo, en streaming (nada descifrado toca el disco).
#
# Configuración: ~/.config/condomina/offsite.conf (chmod 600, fuera del repo), formato CLAVE=valor:
#   SPACES_ENDPOINT=nyc3.digitaloceanspaces.com
#   SPACES_BUCKET=condos-backups-prod
#   SPACES_PREFIX=prod
#   SPACES_KEY_ID=<id de la llave Read-only del bucket de backups>
#   # El secreto va en el Llavero (recomendado):
#   #   security add-generic-password -U -s condomina-spaces-ro -a "<SPACES_KEY_ID>" -w
#   # o, si no se usa el Llavero, en este mismo archivo: SPACES_SECRET=<secreto>
#   LOCAL_DIR=$HOME/CondominaBackups          (opcional)
#   RETENTION_DAYS=30  MIN_KEEP=7  MAX_AGE_HOURS=26   (opcionales)
#   AGE_VERIFY=0                               (1 = prueba de descifrado del más reciente)
#   AGE_IDENTITY_KEYCHAIN=condomina-age        (servicio del Llavero con la llave privada age)
#   AGE_IDENTITY_FILE=                         (alternativa: ruta a la llave, p. ej. un volumen cifrado)
#
# Uso manual:  deploy/offsite/pull-backups.sh [--check-only]
#   --check-only  no descarga; solo verifica sumas, frescura y retención (útil para probar alertas).
set -euo pipefail
umask 077

CONF="${CONDOMINA_OFFSITE_CONF:-$HOME/.config/condomina/offsite.conf}"
LOG_DIR="${CONDOMINA_LOG_DIR:-$HOME/Library/Logs/condomina}"
LOG_FILE="$LOG_DIR/pull-backups.log"
STATUS_FILE="$LOG_DIR/pull-backups.status"
CHECK_ONLY=0
[[ "${1:-}" == "--check-only" ]] && CHECK_ONLY=1
[[ $# -le 1 && ( $# -eq 0 || $CHECK_ONLY -eq 1 ) ]] || { echo "uso: pull-backups.sh [--check-only]" >&2; exit 64; }

mkdir -p "$LOG_DIR"
log() { printf '%s [pull-backups] %s\n' "$(date -u +%FT%TZ)" "$*" | tee -a "$LOG_FILE" >&2; }

notify() {  # notificación de macOS; el texto va por argv (sin interpolar en AppleScript)
  command -v osascript >/dev/null 2>&1 || return 0
  osascript - "$1" >/dev/null 2>&1 <<'APPLESCRIPT' || true
on run argv
  display notification (item 1 of argv) with title "Condomina · backups" sound name "Basso"
end run
APPLESCRIPT
}

finish() {  # finish <código> <mensaje>
  local rc="$1" msg="$2"
  printf '%s rc=%s %s\n' "$(date -u +%FT%TZ)" "$rc" "$msg" > "$STATUS_FILE"
  if (( rc == 0 )); then log "OK: $msg"; else log "ALERTA: $msg"; notify "$msg"; fi
  exit "$rc"
}

# ---------- configuración ----------
[[ -f "$CONF" ]] || finish 78 "no existe $CONF (ver GO-LIVE §7b)"
if [[ "$(uname -s)" == Darwin ]]; then perm="$(stat -f '%Lp' "$CONF")"; else perm="$(stat -c '%a' "$CONF")"; fi
[[ "$perm" == 600 || "$perm" == 400 ]] || finish 78 "$CONF debe tener chmod 600 (tiene $perm)"
conf() {  # lee CLAVE=valor sin ejecutar el archivo
  local v
  v="$(grep -E "^$1=" "$CONF" | tail -n1 | cut -d= -f2-)" || true
  v="${v/#\~/$HOME}"; v="${v//\$HOME/$HOME}"
  printf '%s' "${v:-${2:-}}"
}
ENDPOINT="$(conf SPACES_ENDPOINT)"; BUCKET="$(conf SPACES_BUCKET)"; PREFIX="$(conf SPACES_PREFIX prod)"
KEY_ID="$(conf SPACES_KEY_ID)"
LOCAL_DIR="$(conf LOCAL_DIR "$HOME/CondominaBackups")"
RETENTION_DAYS="$(conf RETENTION_DAYS 30)"; MIN_KEEP="$(conf MIN_KEEP 7)"; MAX_AGE_HOURS="$(conf MAX_AGE_HOURS 26)"
AGE_VERIFY="$(conf AGE_VERIFY 0)"
for n in RETENTION_DAYS MIN_KEEP MAX_AGE_HOURS; do [[ "${!n}" =~ ^[0-9]+$ ]] || finish 78 "$n debe ser numérico"; done
[[ "$BUCKET" =~ ^[a-z0-9.-]+$ && "$PREFIX" =~ ^[A-Za-z0-9._/-]+$ ]] || finish 78 "SPACES_BUCKET/SPACES_PREFIX inválidos"

FILES="$LOCAL_DIR/files"; QUAR="$LOCAL_DIR/quarantine"
mkdir -p "$FILES" "$QUAR"
chmod 700 "$LOCAL_DIR" "$FILES" "$QUAR"

LOCK="$LOCAL_DIR/.lock"
mkdir "$LOCK" 2>/dev/null || finish 75 "otra ejecución en curso ($LOCK)"
trap 'rmdir "$LOCK" 2>/dev/null || true' EXIT

sha256_of() { if command -v shasum >/dev/null; then shasum -a 256 "$1" | cut -d' ' -f1; else sha256sum "$1" | cut -d' ' -f1; fi; }

# condos-YYYYmmddTHHMMSSZ.tar.age -> epoch (macOS `date -j` o GNU `date -d`)
epoch_of() {
  local ts="${1#condos-}"; ts="${ts%%.tar.age*}"
  [[ "$ts" =~ ^[0-9]{8}T[0-9]{6}Z$ ]] || return 1
  if [[ "$(uname -s)" == Darwin ]]; then date -j -u -f '%Y%m%dT%H%M%SZ' "$ts" +%s
  else date -u -d "${ts:0:8} ${ts:9:2}:${ts:11:2}:${ts:13:2}" +%s; fi
}

# ---------- 1. descarga (solo lectura, sin borrar ni sobrescribir) ----------
if (( CHECK_ONLY == 0 )); then
  command -v rclone >/dev/null || finish 69 "rclone no está instalado (brew install rclone)"
  [[ -n "$ENDPOINT" && -n "$KEY_ID" ]] || finish 78 "faltan SPACES_ENDPOINT o SPACES_KEY_ID en $CONF"
  SECRET="$(security find-generic-password -s "$(conf KEYCHAIN_SERVICE condomina-spaces-ro)" -a "$KEY_ID" -w 2>/dev/null || true)"
  [[ -n "$SECRET" ]] || SECRET="$(conf SPACES_SECRET)"
  [[ -n "$SECRET" ]] || finish 78 "no hay secreto de Spaces en el Llavero ni en $CONF"
  # Remoto definido por variables de entorno: el secreto no va en argv ni en un rclone.conf.
  export RCLONE_CONFIG_CONDOSRO_TYPE=s3 RCLONE_CONFIG_CONDOSRO_PROVIDER=DigitalOcean \
         RCLONE_CONFIG_CONDOSRO_ENDPOINT="$ENDPOINT" RCLONE_CONFIG_CONDOSRO_ACCESS_KEY_ID="$KEY_ID" \
         RCLONE_CONFIG_CONDOSRO_SECRET_ACCESS_KEY="$SECRET" RCLONE_CONFIG_CONDOSRO_NO_CHECK_BUCKET=true \
         RCLONE_CONFIG_CONDOSRO_ACL=private
  unset SECRET
  log "descargando condosro:${BUCKET}/${PREFIX} -> $FILES"
  if ! rclone copy "condosro:${BUCKET}/${PREFIX}" "$FILES" \
        --include 'condos-*.tar.age' --include 'condos-*.tar.age.sha256' \
        --immutable --max-age "$((RETENTION_DAYS + 1))d" --transfers 2 --retries 3 \
        --log-file "$LOG_FILE" --log-level NOTICE --stats-one-line --stats 0; then
    finish 1 "falló la descarga desde Spaces (credenciales, red o un archivo remoto modificado: --immutable)"
  fi
  unset RCLONE_CONFIG_CONDOSRO_SECRET_ACCESS_KEY
fi

# ---------- 2. verificación de sumas ----------
bad=0; nosum=0
shopt -s nullglob
for f in "$FILES"/condos-*.tar.age; do
  name="$(basename "$f")"
  [[ -f "$f.verified" ]] && continue
  if [[ ! -f "$f.sha256" ]]; then
    nosum=$((nosum + 1)); log "AVISO: $name sin .sha256 (backup anterior a S2-13); se conserva sin marcar"
    continue
  fi
  want="$(awk '{print $1; exit}' "$f.sha256")"
  got="$(sha256_of "$f")"
  if [[ "$want" =~ ^[0-9a-f]{64}$ && "$want" == "$got" ]]; then
    printf '%s  %s\n' "$got" "$name" > "$f.verified"
    log "verificado $name"
  else
    bad=$((bad + 1)); mv -f "$f" "$f.sha256" "$QUAR/" 2>/dev/null || true
    log "SUMA INCORRECTA: $name -> quarantine/"
  fi
done

# ---------- 3. frescura ----------
newest=""; newest_ep=0; count=0
for f in "$FILES"/condos-*.tar.age; do
  [[ -f "$f.verified" ]] || continue
  ep="$(epoch_of "$(basename "$f")")" || continue
  count=$((count + 1))
  (( ep > newest_ep )) && { newest_ep=$ep; newest="$f"; }
done
now="$(date -u +%s)"
age_h=$(( newest_ep > 0 ? (now - newest_ep) / 3600 : 99999 ))

# ---------- 4. prueba de descifrado opcional (streaming, sin escribir texto claro) ----------
if [[ "$AGE_VERIFY" == 1 && -n "$newest" ]]; then
  command -v age >/dev/null || finish 69 "AGE_VERIFY=1 pero age no está instalado (brew install age)"
  idfile="$(conf AGE_IDENTITY_FILE)"
  if [[ -n "$idfile" ]]; then
    listing="$(age -d -i "$idfile" "$newest" | tar -tf - 2>/dev/null || true)"
  else
    listing="$(security find-generic-password -s "$(conf AGE_IDENTITY_KEYCHAIN condomina-age)" -a age -w 2>/dev/null \
               | age -d -i - "$newest" | tar -tf - 2>/dev/null || true)"
  fi
  # age autentica el cifrado (AEAD): descifrar completo prueba la integridad del contenido.
  if grep -qx 'counts.json' <<<"$listing" && grep -qx 'mongo.archive.gz' <<<"$listing"; then
    log "descifrado de prueba OK: $(basename "$newest")"
  else
    finish 3 "no se pudo descifrar $(basename "$newest") (¿llave age correcta?)"
  fi
fi

(( bad == 0 )) || finish 4 "$bad archivo(s) con suma incorrecta en quarantine/"
(( newest_ep > 0 )) || finish 2 "no hay ningún backup verificado en $FILES"
(( age_h <= MAX_AGE_HOURS )) || finish 2 "el backup más reciente tiene ${age_h} h (> ${MAX_AGE_HOURS} h): revisar backup.sh en el droplet"

# ---------- 5. retención local (solo si todo está al día) ----------
pruned=0
if (( count > MIN_KEEP )); then
  limit=$(( now - RETENTION_DAYS * 86400 ))
  for f in "$FILES"/condos-*.tar.age; do
    [[ -f "$f.verified" ]] || continue
    ep="$(epoch_of "$(basename "$f")")" || continue
    if (( ep < limit && count - pruned > MIN_KEEP )); then
      rm -f "$f" "$f.sha256" "$f.verified"; pruned=$((pruned + 1))
      log "retención: borrado $(basename "$f")"
    fi
  done
fi

finish 0 "más reciente $(basename "$newest") (${age_h} h), ${count} verificados, ${pruned} podados, ${nosum} sin suma"
