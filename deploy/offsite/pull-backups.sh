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
# - S3-09 (ARQ-16): un archivo cuya época (en el nombre) es mayor que now + 1 h, o cuyo nombre no
#   trae una época válida, va a `quarantine/` (NUNCA se borra), escribe ALERT en el archivo de estado
#   y no cuenta para la frescura. Lo ya puesto en cuarentena no se vuelve a descargar. El estado
#   sigue en ALERT (y la retención no poda) hasta que alguien revise y renombre `X.reason` a
#   `X.reason.reviewed`.
# - S3-09 (ARQ-16): copia MENSUAL fuera de la retención: el primer backup verificado de cada mes se
#   enlaza (hard link) en `monthly/AAAA-MM/` y se conserva 12 meses (a los 13 se poda el mes más viejo).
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
#   RETENTION_DAYS=30  MIN_KEEP=7  MAX_AGE_HOURS=26  MONTHLY_KEEP=12   (opcionales)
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
  local state=OK; (( rc == 0 )) || state=ALERT
  printf '%s %s rc=%s %s\n' "$(date -u +%FT%TZ)" "$state" "$rc" "$msg" > "$STATUS_FILE"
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
MONTHLY_KEEP="$(conf MONTHLY_KEEP 12)"
AGE_VERIFY="$(conf AGE_VERIFY 0)"
for n in RETENTION_DAYS MIN_KEEP MAX_AGE_HOURS MONTHLY_KEEP; do [[ "${!n}" =~ ^[0-9]+$ ]] || finish 78 "$n debe ser numérico"; done
[[ "$BUCKET" =~ ^[a-z0-9.-]+$ && "$PREFIX" =~ ^[A-Za-z0-9._/-]+$ ]] || finish 78 "SPACES_BUCKET/SPACES_PREFIX inválidos"

FILES="$LOCAL_DIR/files"; QUAR="$LOCAL_DIR/quarantine"; MONTHLY="$LOCAL_DIR/monthly"
mkdir -p "$FILES" "$QUAR" "$MONTHLY"
chmod 700 "$LOCAL_DIR" "$FILES" "$QUAR" "$MONTHLY"

LOCK="$LOCAL_DIR/.lock"
mkdir "$LOCK" 2>/dev/null || finish 75 "otra ejecución en curso ($LOCK)"
trap 'rmdir "$LOCK" 2>/dev/null || true' EXIT

sha256_of() { if command -v shasum >/dev/null; then shasum -a 256 "$1" | cut -d' ' -f1; else sha256sum "$1" | cut -d' ' -f1; fi; }

# condos-YYYYmmddTHHMMSSZ.tar.age -> epoch (macOS `date -j` o GNU `date -d`).
# Falla con fechas imposibles (mes 13, 30 de febrero...): en macOS `date -j` las "normaliza",
# así que se compara el resultado formateado de vuelta con la entrada.
epoch_of() {
  local name="$1" ts ep back
  [[ "$name" =~ ^condos-[0-9]{8}T[0-9]{6}Z\.tar\.age$ ]] || return 1
  ts="${name#condos-}"; ts="${ts%.tar.age}"
  if [[ "$(uname -s)" == Darwin ]]; then
    ep="$(date -j -u -f '%Y%m%dT%H%M%SZ' "$ts" +%s 2>/dev/null)" || return 1
    back="$(date -j -u -r "$ep" +%Y%m%dT%H%M%SZ)"
  else
    ep="$(date -u -d "${ts:0:8} ${ts:9:2}:${ts:11:2}:${ts:13:2}" +%s 2>/dev/null)" || return 1
    back="$(date -u -d "@$ep" +%Y%m%dT%H%M%SZ)"
  fi
  [[ "$back" == "$ts" ]] || return 1
  printf '%s\n' "$ep"
}

# Hora actual. CONDOMINA_NOW_EPOCH solo para pruebas (deploy/offsite/tests): simula el reloj.
now_epoch() {
  if [[ -n "${CONDOMINA_NOW_EPOCH:-}" ]]; then
    [[ "$CONDOMINA_NOW_EPOCH" =~ ^[0-9]+$ ]] || finish 78 "CONDOMINA_NOW_EPOCH inválido"
    printf '%s\n' "$CONDOMINA_NOW_EPOCH"
  else date -u +%s; fi
}
NOW="$(now_epoch)"
FUTURE_SLACK=3600   # S3-09: ep > now + 1 h => cuarentena

# Mueve a quarantine/ SIN sobrescribir ni borrar nunca: si ya existe un archivo con ese nombre,
# el nuevo recibe un sufijo .dupN. Mueve también el .sha256 y descarta solo la marca .verified
# (es un archivo nuestro, no un backup).
quarantine() {  # quarantine <ruta> <motivo>
  local f="$1" why="$2" name dst n=1
  name="$(basename "$f")"; dst="$QUAR/$name"
  while [[ -e "$dst" || -e "$dst.sha256" ]]; do dst="$QUAR/$name.dup$n"; n=$((n + 1)); done
  mv "$f" "$dst"
  [[ -f "$f.sha256" ]] && mv "$f.sha256" "$dst.sha256"
  [[ -f "$f.verified" ]] && mv "$f.verified" "$dst.verified-before-quarantine"
  printf '%s %s\n' "$(date -u +%FT%TZ)" "$why" > "$dst.reason"
  log "CUARENTENA: $name -> quarantine/ ($why)"
}

# Índice de mes (año*12 + mes-1) a partir de AAAAMM.
month_index() { local ym="$1"; echo $(( 10#${ym:0:4} * 12 + 10#${ym:4:2} - 1 )); }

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
  # Lo que ya está en cuarentena no se vuelve a bajar (si no, cada corrida lo pondría otra vez).
  # Filtro de rclone: solo nombres con caracteres seguros (sin comodines de glob).
  FILTER="$LOCAL_DIR/.rclone-filter"
  : > "$FILTER"
  for q in "$QUAR"/condos-*.tar.age; do
    qn="$(basename "$q")"
    [[ "$qn" =~ ^[A-Za-z0-9._-]+$ ]] && printf -- '- %s\n- %s.sha256\n' "$qn" "$qn" >> "$FILTER"
  done
  printf -- '+ condos-*.tar.age\n+ condos-*.tar.age.sha256\n- *\n' >> "$FILTER"
  log "descargando condosro:${BUCKET}/${PREFIX} -> $FILES"
  if ! rclone copy "condosro:${BUCKET}/${PREFIX}" "$FILES" \
        --filter-from "$FILTER" \
        --immutable --max-age "$((RETENTION_DAYS + 1))d" --transfers 2 --retries 3 \
        --log-file "$LOG_FILE" --log-level NOTICE --stats-one-line --stats 0; then
    finish 1 "falló la descarga desde Spaces (credenciales, red o un archivo remoto modificado: --immutable)"
  fi
  unset RCLONE_CONFIG_CONDOSRO_SECRET_ACCESS_KEY
fi

shopt -s nullglob

# ---------- 2a. fechas válidas (S3-09 / ARQ-16) ----------
# Antes de verificar sumas: un archivo con fecha futura o sin fecha parseable no es un backup en
# el que se pueda confiar (reloj del droplet manipulado o nombre fabricado) => cuarentena + ALERT.
future=0
for f in "$FILES"/condos-*.tar.age; do
  name="$(basename "$f")"
  if ! ep="$(epoch_of "$name")"; then
    future=$((future + 1)); quarantine "$f" "nombre sin fecha válida"; continue
  fi
  if (( ep > NOW + FUTURE_SLACK )); then
    future=$((future + 1)); quarantine "$f" "fecha futura (ep=$ep > now+${FUTURE_SLACK}=$((NOW + FUTURE_SLACK)))"
  fi
done

# ---------- 2b. verificación de sumas ----------
bad=0; nosum=0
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
    bad=$((bad + 1)); quarantine "$f" "SUMA INCORRECTA"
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
now="$NOW"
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

# ---------- 5. copia mensual (S3-09 / ARQ-16) ----------
# El primer backup VERIFICADO de cada mes (por la fecha del nombre) se enlaza en monthly/AAAA-MM/.
# Hard link (mismo volumen, sin duplicar espacio): la poda de files/ no lo afecta. Si el mes ya
# tiene su copia, no se toca. Se hace antes de cualquier alerta para no perder el primero del mes.
monthly_new=0
for f in "$FILES"/condos-*.tar.age; do   # el glob ordena por nombre = por fecha
  [[ -f "$f.verified" ]] || continue
  name="$(basename "$f")"; ts="${name#condos-}"
  mdir="$MONTHLY/${ts:0:4}-${ts:4:2}"
  existing=("$mdir"/condos-*.tar.age)
  (( ${#existing[@]} == 0 )) || continue
  mkdir -p "$mdir"; chmod 700 "$mdir"
  ln "$f" "$mdir/$name" 2>/dev/null || cp -p "$f" "$mdir/$name"
  cp -p "$f.sha256" "$mdir/$name.sha256"; cp -p "$f.verified" "$mdir/$name.verified"
  monthly_new=$((monthly_new + 1)); log "copia mensual: $name -> monthly/${ts:0:4}-${ts:4:2}/"
done

(( future == 0 )) || finish 5 "$future archivo(s) con fecha futura o sin fecha en quarantine/ (posible droplet comprometido o reloj adelantado)"
(( bad == 0 )) || finish 4 "$bad archivo(s) con suma incorrecta en quarantine/"
(( newest_ep > 0 )) || finish 2 "no hay ningún backup verificado en $FILES"
(( now - newest_ep <= MAX_AGE_HOURS * 3600 )) || finish 2 "el backup más reciente tiene ${age_h} h (> ${MAX_AGE_HOURS} h): revisar backup.sh en el droplet"
# La alerta de cuarentena no se apaga sola: sigue en ALERT (y sin podar nada) hasta que una persona
# revise cada archivo y marque su motivo como revisado:  mv X.reason X.reason.reviewed  (no se borra nada).
pending=("$QUAR"/*.reason)
(( ${#pending[@]} == 0 )) || finish 6 "${#pending[@]} archivo(s) en quarantine/ sin revisar (ver GO-LIVE §7b)"

# ---------- 6. retención local (solo si todo está al día) ----------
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

# ---------- 7. poda de copias mensuales: se conservan MONTHLY_KEEP meses (solo si todo está al día) ----------
if [[ "$(uname -s)" == Darwin ]]; then cur_ym="$(date -u -r "$now" +%Y%m)"; else cur_ym="$(date -u -d "@$now" +%Y%m)"; fi
cur_mi="$(month_index "$cur_ym")"
monthly_pruned=0
for d in "$MONTHLY"/*; do
  [[ -d "$d" ]] || continue
  m="$(basename "$d")"
  [[ "$m" =~ ^[0-9]{4}-[0-9]{2}$ ]] || continue
  if (( cur_mi - $(month_index "${m:0:4}${m:5:2}") > MONTHLY_KEEP )); then
    rm -rf "$d"; monthly_pruned=$((monthly_pruned + 1)); log "copia mensual podada: monthly/$m"
  fi
done

finish 0 "más reciente $(basename "$newest") (${age_h} h), ${count} verificados, ${pruned} podados, ${nosum} sin suma, ${monthly_new} mensuales nuevas, ${monthly_pruned} mensuales podadas"
