#!/usr/bin/env bash
# Pruebas de deploy/offsite/pull-backups.sh (S3-09: QA-S3-09a/b/d/e/f/g) con reloj simulado
# (CONDOMINA_NOW_EPOCH) y --check-only (sin rclone ni red). Corre con bash 3.2 de macOS y con GNU.
#   bash deploy/offsite/tests/pull-backups-test.sh
# Las verificaciones se evalúan con eval (check): shellcheck no ve el uso de esas variables.
# shellcheck disable=SC2034
set -euo pipefail
SCRIPT="$(cd "$(dirname "$0")/.." && pwd)/pull-backups.sh"
FAILS=0; PASS=0
ok()  { PASS=$((PASS + 1)); printf '  OK    %s\n' "$*"; }
bad() { FAILS=$((FAILS + 1)); printf '  FALLA %s\n' "$*"; }
check() { if eval "$2"; then ok "$1"; else bad "$1"; fi; }

name_at() {  # name_at <epoch> -> condos-YYYYmmddTHHMMSSZ.tar.age
  if [[ "$(uname -s)" == Darwin ]]; then date -u -r "$1" +condos-%Y%m%dT%H%M%SZ.tar.age
  else date -u -d "@$1" +condos-%Y%m%dT%H%M%SZ.tar.age; fi
}
sha() { if command -v shasum >/dev/null; then shasum -a 256 "$1" | cut -d' ' -f1; else sha256sum "$1" | cut -d' ' -f1; fi; }

T=""
setup() {
  T="$(mktemp -d "${TMPDIR:-/tmp}/pbt.XXXXXX")"
  mkdir -p "$T/conf" "$T/logs" "$T/bk/files"
  printf 'LOCAL_DIR=%s\nSPACES_BUCKET=b\nSPACES_PREFIX=prod\n' "$T/bk" > "$T/conf/offsite.conf"
  chmod 600 "$T/conf/offsite.conf"
}
add() {  # add <epoch> [bad-sum] -> crea el backup con su .sha256
  local f; f="$T/bk/files/$(name_at "$1")"
  printf 'backup %s\n' "$1" > "$f"
  if [[ "${2:-}" == bad-sum ]]; then printf '%064d  x\n' 0 > "$f.sha256"; else printf '%s  x\n' "$(sha "$f")" > "$f.sha256"; fi
  echo "$f"
}
run() {  # run <now-epoch> -> rc en $RC
  set +e
  CONDOMINA_OFFSITE_CONF="$T/conf/offsite.conf" CONDOMINA_LOG_DIR="$T/logs" CONDOMINA_NOW_EPOCH="$1" \
    bash "$SCRIPT" --check-only >/dev/null 2>&1
  RC=$?
  set -e
}
status() { cat "$T/logs/pull-backups.status"; }
teardown() { rm -rf "$T"; }

NOW=1797000000   # 2026-12-12T...Z aprox.; fijo para que la prueba sea determinista

echo "== QA-S3-09d: bordes de fecha (now+3600 válido, now+3601 cuarentena, sin fecha => cuarentena)"
setup
add $((NOW - 3600)) >/dev/null
ok_edge="$(add $((NOW + 3600)))"
fut="$(add $((NOW + 3601)))"
printf 'x\n' > "$T/bk/files/condos-garbage.tar.age"
printf 'x\n' > "$T/bk/files/condos-20261399T000000Z.tar.age"   # mes 13: fecha imposible
run "$NOW"
check "rc=5 por fecha futura" '[[ $RC == 5 ]]'
check "status con ALERT" 'status | grep -q " ALERT rc=5 "'
check "now+3600 sigue en files/" '[[ -f "$ok_edge" ]]'
check "now+3601 en quarantine/ (no borrado)" '[[ -f "$T/bk/quarantine/$(basename "$fut")" && ! -e "$fut" ]]'
check "su .sha256 también en quarantine/" '[[ -f "$T/bk/quarantine/$(basename "$fut").sha256" ]]'
check "sin fecha parseable => quarantine/" '[[ -f "$T/bk/quarantine/condos-garbage.tar.age" ]]'
check "fecha imposible => quarantine/" '[[ -f "$T/bk/quarantine/condos-20261399T000000Z.tar.age" ]]'
# Segunda corrida: nada nuevo, pero la alerta persiste hasta revisar.
run "$NOW"
check "2.ª corrida: sigue en ALERT (rc=6) mientras no se revise" '[[ $RC == 6 ]]'
for r in "$T"/bk/quarantine/*.reason; do mv "$r" "$r.reviewed"; done
run "$NOW"
check "revisada la cuarentena: rc=0" '[[ $RC == 0 ]]'
check "quarantine/ conserva los 3 archivos" '[[ $(ls "$T"/bk/quarantine/condos-*.tar.age | wc -l) -eq 3 ]]'
# Un archivo con el mismo nombre que uno ya en cuarentena no lo pisa.
printf 'otro\n' > "$fut"; printf '%s  x\n' "$(sha "$fut")" > "$fut.sha256"
run "$NOW"
check "mismo nombre otra vez => .dup1, el original intacto" '[[ -f "$T/bk/quarantine/$(basename "$fut").dup1" ]] && grep -q "^backup" "$T/bk/quarantine/$(basename "$fut")"'
teardown

echo "== QA-S3-09e: frescura (25h59m OK, 26h01m ALERT; el futuro no cuenta)"
setup
add $((NOW - 25 * 3600 - 59 * 60)) >/dev/null
run "$NOW"
check "último válido de hace 25 h 59 m => rc=0" '[[ $RC == 0 ]]'
teardown
setup
add $((NOW - 26 * 3600 - 60)) >/dev/null
run "$NOW"
check "último válido de hace 26 h 01 m => rc=2 (ALERT)" '[[ $RC == 2 ]] && status | grep -q " ALERT "'
teardown
setup
add $((NOW - 30 * 3600)) >/dev/null
add $((NOW + 5 * 86400)) >/dev/null
run "$NOW"
check "con un futuro 'más nuevo' y el válido de 30 h => alerta (futuro no cuenta)" '[[ $RC == 5 ]]'
for r in "$T"/bk/quarantine/*.reason; do mv "$r" "$r.reviewed"; done
run "$NOW"
check "...y tras revisar la cuarentena, la frescura sigue en ALERT (rc=2)" '[[ $RC == 2 ]]'
teardown

echo "== QA-S3-09f / 09b: copia mensual, retención de 30 días y poda a los 13 meses"
setup
DAY=86400
# Backups diarios de 40 días hacia atrás; el primero del mes anterior falla la suma.
for i in $(seq 40 -1 0); do add $((NOW - i * DAY)) >/dev/null; done
# Elegimos el mes de NOW-40d y forzamos que su primer archivo tenga suma incorrecta.
m0="$(name_at $((NOW - 40 * DAY)) | cut -c8-13)"
firsts=("$T"/bk/files/condos-"$m0"*.tar.age)
printf '%064d  x\n' 0 > "${firsts[0]}.sha256"
run "$NOW"
check "rc=4 por la suma incorrecta (alerta)" '[[ $RC == 4 ]]'
mdir="$T/bk/monthly/${m0:0:4}-${m0:4:2}"
check "el mes ${m0:0:4}-${m0:4:2} toma el SIGUIENTE verificado" '[[ -f "$mdir/$(basename "${firsts[1]}")" ]]'
check "el que falló no está en monthly/" '[[ ! -e "$mdir/$(basename "${firsts[0]}")" ]]'
for r in "$T"/bk/quarantine/*.reason; do mv "$r" "$r.reviewed"; done
run "$NOW"
check "rc=0 tras revisar" '[[ $RC == 0 ]]'
check "retención: nada en files/ con más de 30 días" '! ls "$T"/bk/files | grep -q "$(name_at $((NOW - 35 * DAY)) | cut -c1-15)"'
check "la copia mensual sobrevive a la retención de 30 días" '[[ -f "$mdir/$(basename "${firsts[1]}")" ]]'
check "la copia mensual es legible (hard link o copia)" 'grep -q "^backup" "$mdir/$(basename "${firsts[1]}")"'
n_before="$(ls "$T"/bk/monthly | wc -l)"
run "$NOW"
check "2.ª corrida idempotente (mismas carpetas mensuales)" '[[ "$(ls "$T"/bk/monthly | wc -l)" == "$n_before" ]]'
# Simular 12 meses después con un backup fresco: el mes de NOW-40d queda a 13 meses => se poda;
# el mes de NOW queda a 12 => se conserva.
LATER=$((NOW + 365 * DAY))
add $((LATER - 3600)) >/dev/null
for i in 1 2 3 4 5 6 7; do add $((LATER - i * DAY)) >/dev/null; done
oldest="$(ls "$T"/bk/monthly | head -1)"
run "$LATER"
check "12 meses después: rc=0" '[[ $RC == 0 ]]'
check "a los 13 meses se podó monthly/$oldest" '[[ ! -d "$T/bk/monthly/$oldest" ]]'
m_now="$(name_at "$NOW" | cut -c8-13)"
check "a los 12 meses se conserva monthly/${m_now:0:4}-${m_now:4:2}" '[[ -d "$T/bk/monthly/${m_now:0:4}-${m_now:4:2}" ]]'
teardown

echo "== Sin backups verificados nunca borra"
setup
add $((NOW - 90 * DAY)) >/dev/null
run "$NOW"
check "backup viejo: rc=2 y el archivo sigue" '[[ $RC == 2 && $(ls "$T"/bk/files/*.tar.age | wc -l) -eq 1 ]]'
teardown

echo
echo "pull-backups-test: $PASS OK, $FAILS fallas"
(( FAILS == 0 ))
