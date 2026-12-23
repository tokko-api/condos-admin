# GO-LIVE 2027-01 — Checklist ejecutable del droplet nuevo (S2-08)

**Decisiones base:** D2 (droplet **nuevo** en DO, `api.condosadmin.site`, Mongo `rs0`, backups en Spaces) ·
D3 (base **vacía**) · D4 (solo web). **Sin la firma de la sección 12 no hay deploy a prod.**
Cada casilla lleva **responsable** y **evidencia** (comando + salida pegada en `team/runbooks/go-live-2027-01.md`,
o captura). Seguridad revisa la evidencia de §2–§6 y §8 antes de la firma: una casilla sin evidencia ahí es bloqueante.

Convenciones: `M$` = en el Mac de Jorge · `S$` = en el droplet como el admin (`sudo` cuando se indica) ·
`R:` responsable (J = Jorge, DO = DevOps, SEC = Seguridad, QA).

---

## ★ Lista única de GO-LIVE (S9-04) — en este orden, una casilla a la vez
> Resume en un solo lugar lo acumulado de los Sprints 2–9. El detalle (comandos de evidencia, decisiones) sigue en
> las secciones §0–§12; aquí está el **orden** y **qué** debe quedar listo. Release objetivo: la que integre `sprint-9`.

### ★1. Secretos obligatorios (todos nuevos, generados EN el servidor; §4)
Ningún valor se repite entre variables, ninguno viene de git, del Mac ni del droplet anterior (§4.1).
`deploy/check-env.sh` lo verifica (sin imprimir valores) y `deploy.sh` lo corre antes de levantar.

| Variable | Comando para generarla | Va a | Desde |
|---|---|---|---|
| `MONGO_KEYFILE` (ruta) → archivo | `openssl rand -base64 756 > secrets/mongo-keyfile && chmod 400 …` | mongo | S2 |
| `MONGO_INITDB_ROOT_USERNAME` / `_PASSWORD` | `root` + `openssl rand -hex 4` / `openssl rand -hex 32` | mongo (solo initdb y operación) | S2 |
| `MONGO_BACKUP_USER` / `_PASSWORD` | `backup` + `openssl rand -hex 4` / `openssl rand -hex 32` | `backup.sh` | S2 |
| `MONGO_AUTH_API_USER` / `_PASSWORD` | `auth` + `openssl rand -hex 4` / `openssl rand -hex 32` | auth-api | S5 |
| `MONGO_USER_API_USER` / `_PASSWORD` | `user` + `openssl rand -hex 4` / `openssl rand -hex 32` | user-api | S5 |
| `MONGO_TENANT_API_USER` / `_PASSWORD` | `tenant` + `openssl rand -hex 4` / `openssl rand -hex 32` | tenant-api | S5 |
| `MONGO_BOARD_API_USER` / `_PASSWORD` | `board` + `openssl rand -hex 4` / `openssl rand -hex 32` | board-api | S5 |
| `MONGO_BILLING_API_USER` / `_PASSWORD` | `billing` + `openssl rand -hex 4` / `openssl rand -hex 32` | billing-api | S5 |
| `JWT_SECRET` | `openssl rand -base64 48` | las 5 APIs (firma/valida el JWT) | S2 |
| `INTERNAL_AUTH_USER_SECRET` | `openssl rand -hex 32` | auth-api ↔ user-api | S2 |
| `INTERNAL_BOARD_SECRET` | `openssl rand -hex 32` | billing-api → board-api | S2 |
| `INTERNAL_AUTH_TENANT_SECRET` | `openssl rand -hex 32` | tenant-api → auth-api (revocar sesiones) | S4 |
| `INTERNAL_AUTH_BOARD_SECRET` | `openssl rand -hex 32` | board-api → auth-api | S4 |
| `INTERNAL_AUTH_BILLING_SECRET` | `openssl rand -hex 32` | billing-api → auth-api | S4 |
| `INTERNAL_USER_BOARD_SECRET` | `openssl rand -hex 32` | board-api → user-api (nombres del reporte y la bitácora) | S8 |
| `INTERNAL_BILLING_BOARD_SECRET` | `openssl rand -hex 32` | board-api → billing-api (cifras del reporte financiero; billing no arranca sin él) | S11 |
| `S3_ACCESS_KEY` / `S3_SECRET_KEY` | panel de DO: llave **Limited access** solo al bucket de adjuntos (§6) | board-api | S2 |
| `S3_ENDPOINT` / `S3_REGION` / `S3_BUCKET` | región de Spaces y bucket **privado** con versionado | board-api | S2 |
| `MAILGUN_API_KEY` / `MAILGUN_DOMAIN` | API key **nueva** de solo envío, restringida al dominio (revocar la anterior) | billing-api, auth-api (S12: recuperar contraseña e invitaciones) | S2/S12 |
| `MAIL_FROM` / `APP_URL` (no secretas, **sin valor por defecto**) | remitente real verificado en Mailgun (`condomina <no-responder@…>`) / `https://` de la web, sin `/` final (base de los enlaces de los correos) | auth-api, billing-api | S12 |
| `MC_IMAGE` | digest de `cgr.dev/chainguard/minio-client` (`@sha256:…`) | `backup.sh` / `restore.sh` | S2 |
| `ACME_EMAIL`, `APP_CORS_ALLOWED_ORIGINS` | correo real; `https://condosadmin.site` (solo https, sin localhost) | traefik / las APIs | S2 |
| `BOOTSTRAP_SUPERADMIN_EMAIL` / `_PASSWORD` | correo real / `openssl rand -base64 24` — **se borran tras el primer login** | user-api | S2 |
| Solo si `OBJECT_STORAGE=minio`: `MINIO_ROOT_USER` / `_PASSWORD`, `MINIO_IMAGE`, `MINIO_MC_IMAGE` | `openssl rand -hex 12` / `-hex 32`; imágenes por digest | minio | S2 |
| No secretas (ya vienen en `deploy/env.prod.example`; `check-env.sh` también las exige): `IMAGE_PREFIX`, `WEB_IMAGE`, `OBJECT_STORAGE` | revisar que apunten al registro, la imagen web y el almacenamiento (`spaces`) reales | deploy / billing-api / board-api | S9 |

- [ ] `.env` armado desde `deploy/env.prod.example` (§4.2), `root:root 600`, keyfile `400`. R: DO.
- [ ] **`S# /opt/condos/deploy/check-env.sh /opt/condos/.env` → `check-env: OK`** (obligatorias, sin valores de ejemplo/dev,
  longitudes mínimas, sin secretos repetidos; solo imprime nombres). Pegar la salida como evidencia. R: DO/SEC.

### ★2. Base de datos y usuarios por servicio (§5, §5.1)
- [ ] Volumen nuevo (D3: base vacía). initdb crea el replica set `rs0`, los 5 usuarios de servicio y sus roles. R: DO.
- [ ] `deploy/mongo/migrate-users.sh`: lo corre `deploy.sh` (y `rollback.sh`/`restore.sh`) **después** de levantar `mongo` y
  **antes** de las APIs; es idempotente. A mano: `sudo /opt/condos/deploy/mongo/migrate-users.sh`. Debe terminar sin
  "usuarios de condos que no son de servicio" (si aparece el usuario compartido anterior, bórralo: §5.1). R: DO.
- [ ] Prueba negativa del rol de board-api: `deleteMany` en `payment_info_audit`, `task_events`, `board_opening_balances` y
  `board_opening_balance_audit` → código `13`. R: DO/SEC.
- [ ] **S11-06 (CF-016) — reporte financiero y saldo inicial.** Secreto nuevo `INTERNAL_BILLING_BOARD_SECRET` (★1; sin él el
  compose no valida y billing-api no arranca). Colecciones nuevas de board-api: `board_opening_balances` (find/insert/update,
  **sin** remove: el saldo inicial se corrige, no se borra) y `board_opening_balance_audit` (solo inserción: quién, cuándo,
  monto y fecha anteriores y nuevos). Las crea en el rol `migrate-users.sh`, que corre `deploy.sh`; sin esa corrida, registrar
  el saldo inicial falla con código 13. Índices nuevos de billing (al arrancar): `ix_payment_org_board_recon_reconciledAt` y
  `ix_expense_org_board_status_period`. El endpoint interno `GET /internal/billing/boards/{id}/financial-month` no lo enruta
  Traefik (compose-smoke: 404 desde internet, 200 solo con el secreto del par). **Rollback:** la versión previa ignora ambas
  colecciones; al volver, el saldo inicial sigue ahí. R: DO/SEC.
- [ ] **S11-01 (ARQ-09)** — `sudo /opt/condos/deploy/mongo/arq09-audit.sh` → `hallazgos=0 corregibles=0` (con D3). Si la base
  trae datos (migración o restauración): reporte → `backup.sh` → `--apply` → reporte otra vez (§5). R: DO/SEC.
- [ ] **S10-03 (ARQ-68) — personas con acceso por unidad.** No hay script que correr: al arrancar, board-api
  (`UnitResidentsMigration`) copia `units.residentUserId` (una persona) a la lista `units.residentUserIds` (máx. 4) cuando
  falta; es idempotente (la 2.ª corrida modifica 0) y no toca unidades sin residente. Log esperado la primera vez:
  `S10-03: N unidad(es) migradas a residentUserIds` (con la base vacía de D3 no aparece). `residentUserId` se conserva
  como espejo del primero de la lista, así que un **rollback** a una versión previa sigue leyendo al primer condómino. Pero la versión previa
  guarda la unidad completa (`save`) y **borra** `residentUserIds` en cada unidad que edite: al volver a esta versión solo
  se recupera al primero y las personas 2–4 de esas unidades pierden el acceso (fail-closed, sin fuga). Después de un
  rollback y de regresar: revisar las unidades con una sola persona y volver a dar acceso a quien falte (S10-REV-09). Verificación:
  `db.units.countDocuments({residentUserId:{$type:"string"}, residentUserIds:{$exists:false}})` → `0`. R: DO.
- [ ] **S11-03 (ARQ-70) — unidad en las incidencias del condómino.** No hay script que correr: al arrancar, board-api
  (`TaskUnitMigration`) pone `tasks.unitId` a cada incidencia que no lo tiene cuando quien la reportó tiene **exactamente
  una** unidad en ese condominio (misma org). Idempotente (solo toca documentos sin `unitId`). Log esperado la primera vez:
  `S11-03: N incidencia(s) con unidad resuelta por quien la reportó` (con la base vacía de D3 no aparece). Las que no se
  resuelven (quien reportó ya salió de la unidad, tiene varias en ese condominio, o es personal) quedan sin unidad: las ve
  **solo el personal**; el condómino deja de verlas (fail-closed). Desde esta versión "las de mi unidad" = `unitId`, así que
  quien sale de la unidad pierde el acceso y las demás personas las siguen viendo. **Rollback:** la versión previa ignora
  `unitId` (vuelve a "lo que reporté + compañeros por board") sin fugas; al regresar, lo creado en medio sigue con su unidad.
  Verificación: `db.tasks.countDocuments({unitId:null, reportedBy:{$type:"string"}})` = incidencias que solo ve el personal. R: DO.
- [ ] **S10-01/S10-03 — llamadas nuevas entre servicios (sin secretos nuevos):** auth-api → board-api con el token del
  supervisor (`BOARD_API_URL`, ya en el compose; fail-closed 503) y board-api → user-api `GET /internal/users/condominos`
  con el `INTERNAL_USER_BOARD_SECRET` existente. R: DO.

### ★3. Orden de arranque (lo hace `deploy.sh`; §9)
1. `check_env_file` (dueño/permisos, digests) + **`check-env.sh`** → si falla, no se levanta nada.
2. `docker compose pull` de las imágenes del tag (inmutables) → `mongo` (`--wait`, healthy).
3. `migrate-users.sh` (usuarios/roles por servicio).
4. APIs con `depends_on: service_healthy`: **auth-api** → **user-api**, **tenant-api**, **board-api** → **billing-api**
   (necesita auth, board y user) → **frontend** y **traefik**. Todo con `--wait` (`WAIT_TIMEOUT`, 240 s).
5. Si algo no queda healthy: **rollback automático** a la release anterior (exit 2). Primer deploy fallido: exit 3, sin rollback.
- [ ] `ssh deploy@<IP> "deploy vX.Y.Z vX.Y.Z"` → exit 0; `status` muestra las 5 APIs `healthy`. R: DO.
- [ ] Bootstrap del superadmin → cambiar su contraseña → borrar `BOOTSTRAP_*` del `.env` → redeploy del mismo tag (§9). R: J.

### ★4. Verificación por rol en prod-candidato (con `/etc/hosts` al droplet nuevo; §10)
Crear con el superadmin una org de prueba con: 1 administrador, 1 supervisor con **un** condominio asignado (y otro
condominio sin él), 1 operativo con **una** tarea asignada en un solo condominio, 1 condómino con unidad.

| Rol | Debe poder (2xx / se ve) | No debe poder (403 / no se ve) |
|---|---|---|
| **Administrador** | Panel general con cobranza del mes (S5); "Cuotas y pagos" con pestañas, conciliar y **rechazar con motivo** (S5); tablero de tareas de cada condominio (S7); **Tareas de toda la empresa** (TAREAS-ORG); reporte de trabajo en pantalla y **PDF** (S8); ver una evidencia **retirada** (auditoría, S9) | Datos de otra org (403) |
| **Supervisor** | Solo **su** condominio en listas, cobranza, tareas, Tareas de la empresa y reporte PDF (S6/S7/S8); quitar evidencia con motivo (S8) | El condominio ajeno: tareas, unidades, cobranza, archivos con la key (S8-02), reporte → 403; crear condominios o cambiar su supervisor → 403 (S7-05); abrir una evidencia retirada → 404 (S9) |
| **Operativo** | "Mis tareas": avanzar OPEN→EN CURSO→TERMINADA, subir fotos del antes/después, quitar su propia foto con la tarea abierta (S7/S8); ver archivos del condominio donde tiene la tarea; subir comprobantes y ver **lo que él subió** (S9) | Cancelar/archivar/reabrir (BE-5); archivos y adjuntos de un condominio **sin tareas suyas** → 403 (S9); evidencia retirada → 404 (S9) |
| **Condómino** | Estado de cuenta, subir comprobante de pago, ver el **motivo de rechazo** sin datos del staff (S6); avisos y actas de su condominio; una **2.ª persona** con acceso a la misma unidad ve lo mismo (S10) | Comprobantes de otra unidad, egresos, tareas de la org (403); evidencia retirada de su reporte → 404 (S9) |

- [ ] Tabla anterior OK/falla con capturas en `team/runbooks/go-live-2027-01.md`. R: J/QA.
- [ ] Bordes (§8): HSTS/CSP/CORS, límite de login 429, `/internal/**` no enrutado. R: DO/SEC.

### ★5. Rollback
- [ ] Automático: lo hace `deploy.sh` si los healthchecks no quedan en verde (marca la release como `failed`). R: DO.
- [ ] Manual: `ssh deploy@<IP> rollback` → vuelve a la release buena anterior registrada en `RELEASES` (verifica digests y se
  salta las `failed`); objetivo ≤ 300 s (QA-S2-07b, §9). Base de datos: **no** se revierte con el rollback; si hiciera falta,
  `restore.sh` del último backup (§7). R: DO.
- [ ] Ensayo de rollback hecho en el droplet temporal y tiempo anotado (§9). R: DO/QA.

---

## 0. Precondiciones (bloquean el go-live)
- [ ] **Smoke por rol del Sprint 1 (QA-S1-01c)** hecho por Jorge con Podman y registrado en `sprint-1.md` (fecha y resultado). R: J. Evidencia: enlace a la sección.
- [ ] Sprint 2 integrado: S2-01…S2-04, S2-07 aprobadas por Arquitectura; S2-05/S2-06 o su corte documentado; índice anti-duplicado presente aunque S2-06 se corte. R: ARQ.
- [ ] `backend-ci` + `compose-smoke` + `frontend-ci` verdes en `main`. Branch protection activa (ARQ-12). R: J.
- [ ] Spike A1 verde (`deploy/spike/mongo-rs-spike.sh`, ver §13) con Docker **y** con Podman. R: DO/J.
- [ ] **Decisión DEVOPS-S2-D5 aprobada** (adjuntos en DO Spaces vs MinIO autohospedado, ver §6). R: ARQ + J.
- [ ] Dominio confirmado: web en `condosadmin.site` (o `app.condosadmin.site`) y acceso al DNS. R: J.
- [ ] Ensayo QA-S2-07b hecho en un droplet temporal con esta misma guía (§9). R: DO/QA.

## 1. Crear el droplet (panel de DO)
- [ ] Ubuntu **24.04 LTS**, 2 vCPU / 4 GB (mínimo), región `nyc3` (o la misma de Spaces), **Monitoring** activado, **backups de DO** opcional (no sustituye §7). R: J.
- [ ] Autenticación **solo con llave SSH** (la personal de Jorge, con passphrase). Sin contraseña de root. R: J.
- [ ] **Cloud Firewall de DO**: entrada 22/tcp solo desde la IP de Jorge; 80 y 443 desde todos; salida libre. R: J. Evidencia: captura.
- [ ] Reservar IP (Reserved IP) y anotarla. **No** cambiar todavía el DNS (se cambia en §10). R: J.

## 2. Provisión y endurecimiento (script de bootstrap)
```bash
M$ scp deploy/bootstrap-server.sh root@<IP>:/root/
M$ ssh root@<IP> 'ADMIN_USER=jorge ADMIN_SSH_CIDR=<tu.ip>/32 bash /root/bootstrap-server.sh'
M$ ssh jorge@<IP>          # en OTRA terminal, antes de cerrar la de root
S$ sudo passwd jorge       # contraseña de sudo
```
El script: actualizaciones + `unattended-upgrades`, usuario admin con sudo, usuario `deploy` sin sudo general
(solo `deploy.sh`/`rollback.sh` por sudoers), SSH endurecido, ufw 22/80/443, fail2ban, Docker del repo oficial
(huella GPG verificada), rotación de logs de Docker, `age`, swap 2 GB, `/opt/condos` de root.
- [ ] Evidencia de endurecimiento (pegar salida). R: DO.
```bash
S$ sudo sshd -T | grep -Ei '^(permitrootlogin|passwordauthentication|kbdinteractiveauthentication|allowusers)'
#  permitrootlogin no / passwordauthentication no / kbdinteractiveauthentication no / allowusers jorge deploy
S$ sudo ufw status verbose        # deny (incoming); 22 solo desde tu IP; 80, 443
S$ sudo fail2ban-client status sshd
S$ ssh -o PreferredAuthentications=password root@<IP>   # desde el Mac: debe fallar (Permission denied (publickey))
S$ docker --version && docker compose version
```

## 3. Usuario `deploy`, scripts y GHCR
- [ ] Llave **dedicada** de deploy en el Mac (ed25519 con passphrase) y forzar el comando. R: J.
```bash
M$ ssh-keygen -t ed25519 -a 100 -f ~/.ssh/condos_deploy -C "deploy-condos-$(date +%Y%m)"
M$ ssh jorge@<IP> "echo 'restrict,command=\"/opt/condos/deploy/dispatch.sh\" $(cat ~/.ssh/condos_deploy.pub)' | sudo tee /etc/ssh/authorized_keys/deploy >/dev/null"
S$ stat -c '%a %U %n' /etc/ssh/authorized_keys/deploy      # 644 root (S2-SEC-07: deploy no puede modificarla)
M$ ssh-keyscan -t ed25519 <IP> > /tmp/kh && ssh-keygen -lf /tmp/kh      # compara la huella con:
S$ sudo ssh-keygen -lf /etc/ssh/ssh_host_ed25519_key.pub                 # (huella vista DESDE la consola de DO)
M$ cat /tmp/kh >> ~/.ssh/known_hosts                                     # known_hosts fijado (StrictHostKeyChecking)
```
- [ ] Copiar `deploy/` del **tag que se va a desplegar** (dueño root, no editable por `deploy`). R: DO.
```bash
M$ git -C <repo-backend> archive v0.2.0 deploy | ssh jorge@<IP> 'sudo tar -x -C /opt/condos --no-same-owner'
S$ sudo chown -R root:root /opt/condos/deploy && sudo chmod 755 /opt/condos/deploy/*.sh
S$ sudo -u deploy sudo -n -l        # solo deploy.sh y rollback.sh
M$ ssh -i ~/.ssh/condos_deploy deploy@<IP> id            # -> "comandos permitidos: ..." (no hay shell)
```
- [ ] Login **de solo lectura** a GHCR como root (token classic **solo `read:packages`**, 90 días; ver `DEPLOY.md` §4). Paquetes `condos-*` y `condos-web` en **privado**. R: J.
```bash
S$ sudo docker login ghcr.io -u <cuenta-máquina> --password-stdin     # pegar el token, Enter, Ctrl-D
S$ sudo docker pull ghcr.io/tokko-api/condos-auth-api:v0.2.0 && echo OK
S$ curl -s -o /dev/null -w '%{http_code}\n' https://ghcr.io/v2/tokko-api/condos-auth-api/tags/list   # 401 (privado)
```
Vencimiento del token: ____/____/2027 (agendar rotación).

## 4. Secretos (todos nuevos, generados EN el servidor)
### 4.1 Valores comprometidos — no reutilizables en ningún ambiente
`MINIO_ROOT_PASSWORD` de `93f8911` · `auth-api/Readme.md:36` · `change-me` / `change-me-in-production` · `minioadmin` ·
`changeme` / `superadmin@system.local` · `dsfgsdfg34513` (compose) · los valores de ejemplo de MinIO de `.env.example` (`ASDFJ…`, `SDFGM…`) ·
**todo** valor del droplet anterior, del `.env` del Mac y de la API key de Mailgun actual.
- [ ] Gitleaks sobre **todo** el historial, cada hallazgo marcado "rotado/comprometido". R: SEC/DO.
```bash
M$ gitleaks git --no-banner --redact --log-opts=--all <repo-backend>   > /tmp/gitleaks-backend.txt
M$ gitleaks git --no-banner --redact --log-opts=--all <repo-frontend>  > /tmp/gitleaks-frontend.txt
```
### 4.2 Generar el `.env` de prod
```bash
S$ sudo -i
S# umask 077; cd /opt/condos
S# openssl rand -base64 756 > secrets/mongo-keyfile && chmod 400 secrets/mongo-keyfile
S# cp deploy/env.prod.example .env && chmod 600 .env && nano .env
```
Generar cada valor con el comando indicado en la plantilla (`openssl rand -hex 32` para contraseñas de
Mongo/MinIO —hex evita caracteres que rompen URIs—, `openssl rand -base64 48` para `JWT_SECRET`).
`INTERNAL_AUTH_USER_SECRET` ≠ `INTERNAL_BOARD_SECRET` ≠ `INTERNAL_AUTH_TENANT_SECRET` ≠ `INTERNAL_AUTH_BOARD_SECRET` ≠
`INTERNAL_AUTH_BILLING_SECRET` ≠ `INTERNAL_USER_BOARD_SECRET` ≠ `INTERNAL_BILLING_BOARD_SECRET` (S4-02: `INTERNAL_AUTH_{TENANT,BOARD,BILLING}_SECRET` son
obligatorios; **S8: `INTERNAL_USER_BOARD_SECRET` (board-api → user-api) es nuevo y obligatorio**; **S11: `INTERNAL_BILLING_BOARD_SECRET`
(board-api → billing-api) también**; sin ellos el compose no valida).
**S5-04 (ARQ-26):** un usuario de Mongo **por servicio** (`MONGO_{AUTH,USER,TENANT,BOARD,BILLING}_API_USER` / `_PASSWORD`):
usuarios distintos, solo alfanuméricos (`<servicio>` + `openssl rand -hex 4`) y contraseñas `openssl rand -hex 32`. El compose
arma la URI de cada servicio (`replicaSet=rs0&authSource=condos`); `APP_MONGO_*` y `SPRING_DATA_MONGODB_URI` ya no se usan
(bórralos del `.env`). `deploy.sh` rechaza valores no alfanuméricos o repetidos y corre `check-env.sh` (S9-04). Mailgun: **API key nueva** de envío restringida al dominio y **revocar** la anterior.
- [ ] Evidencia (sin mostrar valores). R: DO.
```bash
S# chown root:root .env && chmod 600 .env                               # S2-SEC-07: deploy.sh rechaza otro dueño
S# stat -c '%a %U %n' .env secrets/mongo-keyfile                       # 600 root / 400 root
S# /opt/condos/deploy/check-env.sh /opt/condos/.env                 # S9-04: "check-env: OK" (no imprime valores)
S# grep -cE 'dsfgsdfg|ASDFJ|SDFGM' .env                                # 0 (comprometidos de §4.1)
S# API_TAG=v0.2.0 WEB_TAG=v0.2.0 docker compose -p condos --env-file .env -f deploy/docker-compose.prod.yml config -q && echo OK
```

## 5. Base de datos (D3: vacía) y replica set
> **Auditoría ARQ-09 (S11-01): `deploy/mongo/arq09-audit.sh`.** Con D3 (base vacía) no hay nada legado y el reporte debe
> salir en ceros; es **obligatoria** antes de redesplegar sobre una base con datos (migrar una org, D3 opción c, o restaurar
> un respaldo anterior a S1-04). Revisa billing (`charges`, `payments`, `expenses`, `fee_schedules`, `unit_credits`) cuyo
> `orgId` ≠ el del board y membresías inyectadas (SUPERADMIN fuera de la org técnica `000…0`; asignaciones a orgs que no
> existen en `tenants`). Sin contraseñas en argv (el `.js` llega por stdin y usa `process.env` del contenedor mongo).
> Idempotente: la segunda corrida da `corregibles=0`.
- [ ] Auditoría ARQ-09 en modo reporte (sale con `3` si hay algo corregible). Si hay hallazgos: `backup.sh`, luego
  `--apply` (corrige `orgId` y quita el SUPERADMIN inyectado; sube `accountVersion` de esos perfiles = cierra sus sesiones)
  y otra vez en modo reporte. Lo de "solo reporte" (documentos sin board, orgs inexistentes) se decide a mano. R: DO/SEC.
```bash
S# /opt/condos/deploy/mongo/arq09-audit.sh            # "ARQ-09 RESUMEN hallazgos=0 corregibles=0" con D3
S# /opt/condos/deploy/mongo/arq09-audit.sh --apply    # solo si el reporte tuvo corregibles > 0 (después de backup.sh)
```
- [ ] Volúmenes **nuevos** (droplet nuevo: `docker volume ls` sin `condos_mongo_data` antes del primer deploy). R: DO.
- [ ] Tras el primer deploy (§9): replica set con keyfile y auth, un usuario por servicio con su rol limitado, sin puerto publicado. R: DO.
```bash
S# cd /opt/condos && export API_TAG=v0.2.0 WEB_TAG=v0.2.0
S# docker compose -p condos --env-file .env -f deploy/docker-compose.prod.yml exec -T mongo sh -c \
   'mongosh --quiet -u "$MONGO_INITDB_ROOT_USERNAME" -p "$MONGO_INITDB_ROOT_PASSWORD" --authenticationDatabase admin --eval \
   "print(rs.status().set, rs.status().members[0].stateStr); printjson(db.getSiblingDB(\"condos\").getUsers().users.map(u=>u.roles[0].role))"'
#  rs0 PRIMARY ; [ 'condos_auth_api', 'condos_billing_api', 'condos_board_api', 'condos_tenant_api', 'condos_user_api' ] (S5-04)
S# docker compose ... exec -T mongo mongosh --quiet --eval 'db.adminCommand({listDatabases:1})'   # sin credenciales -> error de auth
S# docker compose ... exec -T mongo sh -c 'mongosh --quiet -u "$MONGO_INITDB_ROOT_USERNAME" -p "$MONGO_INITDB_ROOT_PASSWORD" --authenticationDatabase admin --eval "db.getSiblingDB(\"condos\").charges.getIndexes().map(i=>i.name)"'
#  incluye uq_regular_unit_schedule_period (índice anti-duplicado, S2-06/S2-08 punto 8)
```

### 5.1 Usuarios de Mongo por servicio (S5-04, ARQ-26)
Cada API se conecta con **su** usuario; su rol (`condos_<servicio>_api`, en la base `condos`) solo da acceso a **sus**
colecciones y nunca `dropCollection`/`dropDatabase`. Las auditorías son de **solo inserción**: `board-api` tiene `find` +
`insert` en `payment_info_audit` (sin `update` ni `remove`: la auditoría de CLABE no se puede borrar desde la app) y `auth-api`
lo mismo en `account_audit`. La definición está en `deploy/mongo/initdb/03-service-users.js`.
- **Volumen nuevo:** initdb los crea en el primer arranque.
- **Volumen existente** (prod ya en marcha, la Mac de Jorge): `deploy.sh`/`rollback.sh`/`restore.sh` levantan primero `mongo`,
  corren `deploy/mongo/migrate-users.sh` (idempotente) y después las APIs; `deploy/local/up.sh` hace lo mismo tras su
  preflight. A mano: `sudo /opt/condos/deploy/mongo/migrate-users.sh` (con `mongo` ya recreado con el `.env` nuevo).
  Sin contraseñas en argv: el script corre el mismo `.js` dentro del contenedor y lee las credenciales de su entorno.
- [ ] Agregar las 10 variables al `.env` (§4.2), desplegar y verificar que las 5 APIs quedan sanas. R: DO.
- [ ] Prueba negativa: el usuario de board-api **no** puede borrar la auditoría (debe imprimir `13`). R: DO/SEC.
```bash
S# docker compose -p condos --env-file .env -f deploy/docker-compose.prod.yml exec -T mongo mongosh --quiet --norc --eval \
   'const c=db.getSiblingDB("condos"); c.auth(process.env.MONGO_BOARD_API_USER, process.env.MONGO_BOARD_API_PASSWORD);
    try { c.payment_info_audit.deleteMany({}); print("PERMITIDO") } catch (e) { print(e.code) }'
```
- [ ] Usuario de app compartido anterior (`APP_MONGO_USER`, `readWrite` en todo `condos`): `migrate-users.sh` lo reporta como
  "usuarios de condos que no son de servicio". Cuando las 5 APIs estén sanas con sus usuarios, bórralo y quita
  `APP_MONGO_*`/`SPRING_DATA_MONGODB_URI` del `.env`. R: DO.
```bash
S# docker compose ... exec -T mongo sh -c 'mongosh --quiet -u "$MONGO_INITDB_ROOT_USERNAME" -p "$MONGO_INITDB_ROOT_PASSWORD" --authenticationDatabase admin --eval "db.getSiblingDB(\"condos\").dropUser(\"<APP_MONGO_USER>\")"'
```
- Si una API agrega una colección, se agrega a su lista en `03-service-users.js` (si no, la operación falla con
  `Unauthorized`, código 13, y el compose-smoke lo detecta en los logs).

## 6. Adjuntos: DO Spaces (recomendado) — decisión DEVOPS-S2-D5 *pendiente de aprobación*
MinIO archivó su edición comunitaria (sin imágenes nuevas; `quay.io/minio` rechaza pulls anónimos desde 2026-09-24).
**Recomendación DevOps:** en prod usar **Spaces** (S3 compatible, fuera del droplet, cifrado en reposo, sin parches
propios). MinIO queda en dev/CI con la imagen de Chainguard fijada por digest (overlay `docker-compose.minio.yml`).
- [ ] Bucket **privado** dedicado `condos-attachments-prod` (File Listing: Restricted; sin CDN). R: J.
- [ ] Llave **Limited access** con permiso **Read/Write/Delete** **solo** en ese bucket → `S3_ACCESS_KEY`/`S3_SECRET_KEY`.
  Spaces solo ofrece *Read* o *Read/Write/Delete* por bucket (no hay "escritura sin borrado"); board-api no borra
  objetos (S2-SEC-09: la política de MinIO ya no tiene `DeleteObject`). Verificar que permite `HeadBucket` (board-api lo usa al arrancar). R: J.
- [ ] **Versionado** activado en el bucket de adjuntos (en Spaces solo por API): permite recuperar un objeto borrado o sobrescrito. R: J.
```bash
M$ aws s3api put-bucket-versioning --endpoint-url https://<región>.digitaloceanspaces.com \
     --bucket condos-attachments-prod --versioning-configuration Status=Enabled      # llave de ADMINISTRACIÓN, desde el Mac
M$ aws s3api get-bucket-versioning --endpoint-url https://<región>.digitaloceanspaces.com --bucket condos-attachments-prod   # "Enabled"
```
- [ ] `.env`: `OBJECT_STORAGE=spaces`, `S3_ENDPOINT=https://<región>.digitaloceanspaces.com` (sin bucket), `S3_REGION=<región>`, `S3_BUCKET`. R: DO.
- [ ] Evidencia: la llave no lista otros buckets y el bucket no es público. R: SEC.
```bash
M$ curl -s -o /dev/null -w '%{http_code}\n' https://condos-attachments-prod.<región>.digitaloceanspaces.com/   # 403
```
Impacto en código (S2-04, cliente `io.minio:minio` 8.5.10): compatible con Spaces si (1) `MinioConfig` pasa
`.region(minio.region)` al builder (hoy no lo hace; sin región el SDK pide `GetBucketLocation`), (2) el arranque
**solo verifica** el bucket (`bucketExists`), nunca `makeBucket`, (3) no se usan presign ni ACL públicas (diseño S2-04 ya lo cumple).
Si se elige MinIO en prod: `OBJECT_STORAGE=minio` + `MINIO_IMAGE`/`MINIO_MC_IMAGE` por digest (Chainguard) y respaldo en §7 igual.

## 7. Backups cifrados a Spaces y restauración probada
- [ ] Bucket **separado** `condos-backups-prod` (privado). Llaves *Limited access* **solo** sobre ese bucket. Spaces solo
  permite *Read* o *Read/Write/Delete* por bucket: no existe "solo escritura" ni *bucket policies* con llaves limitadas. R: J.

  | Llave | Dónde vive | Permiso en Spaces | Uso |
  |---|---|---|---|
  | `condos-backups-droplet` | `/opt/condos/secrets/spaces.env` (root, 600) | **Read/Write/Delete** (lo mínimo que permite escribir) | `backup.sh` sube; **no borra** nada |
  | `condos-backups-m2-ro` | Llavero de la Mac mini M2 | **Read** | `pull-backups.sh` descarga la copia externa (§7b) |
  | Llave de administración | Gestor de contraseñas de Jorge | Total | Lifecycle, versionado y rotaciones; **nunca** en el droplet |
- [ ] **Retención en Spaces:** lifecycle rule que expira `prod/` a los **14 días** (la aplica DO, no el droplet) y **versionado**
  activado. Riesgo residual aceptado en D6: la llave del droplet puede borrar objetos (y probablemente sus versiones); lo cubre
  la **copia externa por pull** de §7b, que el droplet no puede alcanzar. Evidencia con la llave de administración desde el Mac:
  `aws s3api get-bucket-lifecycle-configuration` y `aws s3api get-bucket-versioning` con `--endpoint-url https://<región>.digitaloceanspaces.com`. R: J/SEC.
- [ ] `backup.sh` sube también `<archivo>.tar.age.sha256` (suma del archivo cifrado) que verifica la copia externa. R: DO.
- [ ] Usuario de Mongo **solo de respaldo** (`MONGO_BACKUP_USER`, roles `backup` + `clusterMonitor`, S2-SEC-10): lo crea `deploy/mongo/initdb/02-backup-user.js` en la base nueva; `backup.sh` ya no usa el root ni pasa contraseñas por argv. R: DO.
- [ ] Par de llaves `age`: la **privada** se queda en el Mac (y en el gestor de contraseñas); al servidor solo va la pública. R: J.
```bash
M$ age-keygen -o ~/condos-backup.agekey       # guardar también en el gestor de contraseñas; NO subirla
M$ age-keygen -y ~/condos-backup.agekey | ssh jorge@<IP> 'sudo tee /opt/condos/secrets/backup-age.pub'
S# cat > /opt/condos/secrets/spaces.env <<'EOF'      # chmod 600
SPACES_ENDPOINT=<región>.digitaloceanspaces.com
SPACES_BUCKET=condos-backups-prod
SPACES_PREFIX=prod
SPACES_KEY=<llave condos-backups-droplet (Read/Write/Delete solo en condos-backups-prod)>
SPACES_SECRET=<secreto>
BACKUP_PING_URL=<URL de healthchecks.io u otro dead man's switch con alerta por correo>
EOF
S# chmod 600 /opt/condos/secrets/spaces.env
S# echo '20 3 * * * root /opt/condos/deploy/backup.sh >> /var/log/condos-backup.log 2>&1' > /etc/cron.d/condos-backup
S# /opt/condos/deploy/backup.sh && cat /var/lib/condos/backup-status        # status=OK ...
```
- [ ] **Backup que falla alerta** (QA-S2-08f): poner una `SPACES_SECRET` mala → `status=FAIL` y llega el correo del ping. Restaurar el valor. R: QA.
- [ ] **Restauración probada** (QA-S2-08b/e) con conteos y montos de `charges` idénticos; anotar tiempo. R: DO/QA.
```bash
S# docker run --rm --env-file <(printf 'MC_HOST_s=https://%s:%s@%s\n' KEY SECRET ENDPOINT) -v /var/tmp:/o "$(grep ^MC_IMAGE= /opt/condos/.env | cut -d= -f2)" \
     cp s/condos-backups-prod/prod/<archivo>.tar.age /o/        # o bajarlo desde el panel
M$ scp ~/condos-backup.agekey jorge@<IP>:/dev/shm/k && ssh jorge@<IP> 'sudo chown root /dev/shm/k'
S# /opt/condos/deploy/restore.sh --verify /var/tmp/<archivo>.tar.age --identity /dev/shm/k
#  "VERIFICACIÓN OK (conteos y montos de charges idénticos) en NN s"   (el script borra /dev/shm/k)
```
- [ ] **Login con datos restaurados**: en el droplet de ensayo (§9) `restore.sh --apply ... --yes-overwrite-production` y login del superadmin → 200. R: QA.

## 7b. Copia externa en la Mac mini M2 (D6, cierra S2-SEC-01)
Segunda copia **por pull** desde fuera del droplet, con una llave de **solo lectura**. Si el servidor se compromete y borra o
sobrescribe los objetos de Spaces, la copia local no cambia: `rclone copy --immutable`, sin `--delete`, con verificación
SHA-256 y retención local propia (30 días) que **no poda** si los backups dejan de llegar.
Archivos: `deploy/offsite/pull-backups.sh` y `deploy/offsite/com.condomina.pull-backups.plist` (launchd).
- [ ] Llave `condos-backups-m2-ro` (*Limited access*, **Read**, solo `condos-backups-prod`). R: J.
- [ ] Instalación en la M2 (macOS, Apple Silicon; FileVault activado). Los comandos van en la Terminal de la M2. R: J.
```bash
brew install rclone age
mkdir -p ~/bin ~/.config/condomina ~/Library/Logs/condomina ~/Library/LaunchAgents
install -m 700 deploy/offsite/pull-backups.sh ~/bin/condomina-pull-backups.sh
# ~/.config/condomina/offsite.conf (chmod 600), una CLAVE=valor por línea:
#   SPACES_ENDPOINT=<región>.digitaloceanspaces.com
#   SPACES_BUCKET=condos-backups-prod
#   SPACES_PREFIX=prod
#   SPACES_KEY_ID=<id de condos-backups-m2-ro>
#   LOCAL_DIR=$HOME/CondominaBackups
#   RETENTION_DAYS=30
#   MIN_KEEP=7
#   MAX_AGE_HOURS=26
#   MONTHLY_KEEP=12
#   AGE_VERIFY=1
chmod 600 ~/.config/condomina/offsite.conf
security add-generic-password -U -s condomina-spaces-ro -a "<id de condos-backups-m2-ro>" -w      # pide el secreto
# Opcional (AGE_VERIFY=1): la llave privada age en el Llavero, para el descifrado de prueba en streaming.
# S2-SEC-12: la llave privada NUNCA por argv (visible en `ps`). `-w` sin valor la pide: pega la línea
# AGE-SECRET-KEY-… de ~/condos-backup.agekey en el prompt.
security add-generic-password -U -s condomina-age -a age -w      # pide la llave privada
~/bin/condomina-pull-backups.sh; echo "rc=$?"            # 0 = descargado, sumas OK y backup de menos de 26 h
sed "s#__HOME__#$HOME#g" deploy/offsite/com.condomina.pull-backups.plist > ~/Library/LaunchAgents/com.condomina.pull-backups.plist
plutil -lint ~/Library/LaunchAgents/com.condomina.pull-backups.plist
launchctl bootstrap gui/$(id -u) ~/Library/LaunchAgents/com.condomina.pull-backups.plist
launchctl kickstart -k gui/$(id -u)/com.condomina.pull-backups
cat ~/Library/Logs/condomina/pull-backups.status
```
  Corre a diario a las **03:30 CDMX** (el backup del droplet es a las 03:20 UTC = 21:20 CDMX del día anterior). Es un
  *LaunchAgent*: la sesión de Jorge debe estar iniciada en la M2 (Llavero y notificaciones).
  Códigos: `0` OK · `1` falló la descarga · `2` backup más reciente con más de 26 h (o ninguno) · `3` no se pudo descifrar ·
  `4` suma incorrecta (archivo en `quarantine/`) · `5` archivo con **fecha futura** (> now + 1 h) o sin fecha válida en el
  nombre (a `quarantine/`) · `6` hay archivos en `quarantine/` **sin revisar** · `78` configuración. Todos los ≠ 0 escriben
  `ALERT` en `pull-backups.status` y muestran una notificación de macOS.
- **S3-09 (ARQ-16) · Cuarentena:** nunca borra. Cada archivo apartado lleva un `X.reason` con el motivo. La alerta (y la
  pausa de la retención) sigue hasta que una persona lo revisa y lo marca: `mv X.reason X.reason.reviewed`. Lo que está en
  cuarentena no se vuelve a descargar. Un archivo con el mismo nombre que uno ya apartado entra como `X.dupN` (no lo pisa).
- **S3-09 (ARQ-16) · Copia mensual:** el **primer backup verificado de cada mes** se enlaza en `monthly/AAAA-MM/` (hard link,
  sin duplicar espacio; dentro de `LOCAL_DIR`, chmod 700, cifrado con age y en disco con FileVault). La retención de 30 días
  no lo toca; se conservan 12 meses (`MONTHLY_KEEP=12`; a los 13 se poda el más viejo, y solo si todo está al día).
- **Residual de autenticidad (aceptado, S3-09):** el droplet cifra con la llave **pública** age, así que un droplet
  comprometido puede subir backups **válidos pero falsos** (bien cifrados, con su `.sha256` y fecha correcta). Ni la suma ni
  la prueba de descifrado lo detectan; la fecha futura y la cuarentena solo cubren el caso de reloj/nombre manipulado. Lo
  mitigan: (1) la copia mensual y los 30 días de historia permiten volver a un punto anterior al compromiso; (2) la
  restauración de prueba (`restore.sh --verify`) compara conteos y montos, así que un backup vacío o truncado se nota;
  (3) tras un incidente en el droplet, se restaura desde un backup **anterior** a la fecha estimada del compromiso. Firmar
  los backups con una llave que no viva en el droplet queda fuera del alcance (backlog). R: J acepta. ________
  Pruebas automatizadas: `bash deploy/offsite/tests/pull-backups-test.sh` (reloj simulado; Linux y macOS, job `ops-scripts`).
- [ ] **La llave de la M2 no puede escribir** (debe fallar con AccessDenied). R: SEC.
```bash
RCLONE_CONFIG_RO_TYPE=s3 RCLONE_CONFIG_RO_PROVIDER=DigitalOcean RCLONE_CONFIG_RO_ENDPOINT=<región>.digitaloceanspaces.com \
RCLONE_CONFIG_RO_ACCESS_KEY_ID=<id> RCLONE_CONFIG_RO_SECRET_ACCESS_KEY="$(security find-generic-password -s condomina-spaces-ro -w)" \
  rclone copyto /etc/hosts ro:condos-backups-prod/prod/escritura-prohibida.txt; echo "rc=$?"        # rc != 0
```
- [ ] **Alertas probadas:** con `MAX_AGE_HOURS=1` en el conf, `~/bin/condomina-pull-backups.sh --check-only` → notificación
  "el backup más reciente tiene N h" y rc=2. Restaurar el valor. R: QA.
- [ ] **Restauración desde la M2** (sin tocar el droplet): `restore.sh --verify` con el archivo DESCARGADO, usando Podman. R: QA/J.
```bash
podman machine start
ls -t ~/CondominaBackups/files/condos-*.tar.age | head -1
CONTAINER_ENGINE=podman deploy/restore.sh --verify ~/CondominaBackups/files/<archivo>.tar.age --identity ~/condos-backup.agekey
#  "VERIFICACIÓN OK (conteos y montos de charges idénticos) en NN s"
```
  Evidencia: la salida completa y `pull-backups.status` de 3 días seguidos.

## 8. Borde: Traefik, TLS, headers, CORS y superficie
- [ ] DNS de prueba: en el Mac, `/etc/hosts` con `<IP> api.condosadmin.site condosadmin.site` para validar antes del corte (§10). R: DO.
- [ ] **Traefik en la última 3.x fijada por digest** (S2-SEC-05, S3-09/ARQ-18, S11-01): `traefik:v3.8.3@sha256:1b619d8d1a5b81c0669c88bb131d09e8fbf578f5105e6d4bc516121ef7db0a09`
  (índice multi-arquitectura). Verificada el 2026-12-23: `docker buildx imagetools inspect traefik:v3` da el mismo digest
  y la etiqueta `org.opencontainers.image.version=v3.8.3` (no existen `v3.8.4` ni `v3.9`); probada con `compose-smoke`
  (404 de `/internal` y Swagger, 400 de `%2F`/`%3B`/`%5C`, headers, `sniStrict`, límite de login 429).
  Antes del go-live, revisar si hay un parche 3.8.x más nuevo; si lo hay, actualizar **tag y digest juntos**
  (`docker buildx imagetools inspect traefik:v3.8.x`), correr `compose-smoke` y anotar la versión. R: DO. Versión en prod: ________
- [ ] Traefik rechaza rutas con caracteres codificados (`encodedCharacters.*=false`) y borra cabeceras alias (`aliasHeadersStrategy=delete`). R: SEC.
```bash
M$ curl -s -o /dev/null -w '%{http_code}\n' --path-as-is https://api.condosadmin.site/condos/api/auth/internal%2Faccounts   # 400
```
- [ ] Headers y TLS (pegar salidas). R: SEC.
```bash
M$ curl -sI https://api.condosadmin.site/condos/api/auth/ping | grep -Ei 'strict-transport|x-content-type|x-frame|referrer|permissions|content-security|^server'
#  HSTS max-age=31536000; includeSubDomains · nosniff · DENY · strict-origin-when-cross-origin · Permissions-Policy · CSP · SIN Server
M$ curl -sI https://condosadmin.site/ | grep -Ei 'content-security|x-frame|strict-transport'
M$ curl -sI http://api.condosadmin.site/condos/api/auth/ping | head -1          # 301/308 a https
M$ curl -s --tls-max 1.1 https://api.condosadmin.site/ -o /dev/null; echo $?     # != 0 (TLS 1.1 rechazado)
```
- [ ] Web carga sin errores de CSP en la consola del navegador (si un `<script>` inline se bloquea: agregar su `sha256-…` en `deploy/traefik/dynamic.yml`, nunca `'unsafe-inline'`). R: J.
- [ ] **CORS** (una sola capa, Spring; lista exacta). Requiere que `shared-lib` lea `APP_CORS_ALLOWED_ORIGINS` (pendiente Dev/SEC-24). R: SEC.
```bash
M$ for o in https://evil.example http://localhost:8081 http://condosadmin.site https://condosadmin.site; do
     printf '%-28s ' "$o"; curl -s -o /dev/null -D - -X OPTIONS -H "Origin: $o" -H 'Access-Control-Request-Method: GET' \
       https://api.condosadmin.site/condos/api/auth/me | grep -i '^access-control-allow-origin' || echo '(sin ACAO)'; done
#  solo https://condosadmin.site recibe ACAO
```
- [ ] **Superficie** desde internet (todas 404). R: SEC.
```bash
M$ for p in /internal/users/x /internal/boards/x/units /condos/api/auth/internal/accounts /condos/api/user/internal/users/x \
     '/condos/api/auth/internal;x/a' /dashboard/ /api/rawdata /condos/api/auth/v3/api-docs /condos/api/auth/swagger-ui/index.html \
     /condos/api/user/v3/api-docs /actuator/health /actuator/env; do
     printf '%-45s %s\n' "$p" "$(curl -s -o /dev/null -w '%{http_code}' --path-as-is "https://api.condosadmin.site$p")"; done
S$ sudo ss -tlnp | grep -vE '127\.0\.0\.(1|53)'      # solo :22, :80, :443
M$ nmap -Pn -p 1-65535 --min-rate 2000 <IP>           # solo 22 (desde tu IP), 80, 443
```

## 9. Primer deploy, bootstrap del superadmin y ensayo de rollback
```bash
M$ ssh -i ~/.ssh/condos_deploy deploy@<IP> "deploy v0.2.0 v0.2.0"    # exit 0; healthchecks verdes
M$ ssh -i ~/.ssh/condos_deploy deploy@<IP> status
```
- [ ] Login del superadmin del bootstrap → cambiar su contraseña en la app → **borrar** `BOOTSTRAP_*` del `.env` → redeploy del mismo tag. R: J.
```bash
S# sed -i '/^BOOTSTRAP_SUPERADMIN_/d' /opt/condos/.env && grep -c BOOTSTRAP /opt/condos/.env    # 0
S# docker compose -p condos logs 2>&1 | grep -ci 'password'   # revisar que ninguna línea traiga la contraseña
```
- [ ] **Ensayo de rollback (QA-S2-07b)** en el droplet temporal: `deploy v0.2.0-rc1` → `deploy v0.2.0-rc2` → `rollback`;
  tiempo del rollback ≤ 300 s (lo imprime el script) y `status` muestra rc1. Repetir `rollback` sin release válida →
  mensaje claro y stack intacto (QA-S2-07h). R: DO/QA. Tiempo medido: ______ s.

## 10. Smoke por rol en prod-candidato y corte de DNS
- [ ] Con `/etc/hosts` apuntando al droplet nuevo: guion QA-S1-01c (superadmin, administrador, supervisor, operativo,
  condómino, QA-12) + casos nuevos S2-03..S2-06 (conciliación concurrente → 409 legible; comprobante subido/descargado con
  aislamiento por org; OVERDUE visible; generación sin duplicados). R: J/QA. Evidencia: tabla OK/falla con capturas.
- [ ] Cambiar DNS (A de `api` y apex a la IP reservada, TTL 300) y repetir §8 sin `/etc/hosts`. Certificados de Let's Encrypt emitidos (`docker compose logs traefik | grep -i acme` sin errores). R: J.

## 11. Destrucción del droplet anterior
- [ ] Exportar lo que haya que conservar (D3: nada de datos; solo logs si SEC lo pide). R: J.
- [ ] Quitar su IP del DNS, revocar sus llaves SSH/tokens (GHCR, Mailgun, Spaces), apagarlo y **destruirlo** (incluidos snapshots y volúmenes). R: J. Evidencia: captura del panel sin el droplet.
- [ ] Revocar en GitHub los tokens/llaves de deploy que usaba el droplet anterior. R: J.

## 12. Firma
| Rol | Nombre | Fecha | Firma / comentario |
|---|---|---|---|
| DevOps (preparó y verificó §1–§11) | Agente DevOps | | |
| Seguridad (revisó evidencia §2–§6, §8) | Agente Seguridad | | |
| QA (§7 restauración, §9 rollback, §10 smoke) | Agente QA | | |
| Arquitectura (§0, D5) | Agente Arquitecto | | |
| **Dueño — aprueba el relanzamiento** | **Jorge** | | |

Fecha de relanzamiento fijada: ____/01/2027. Release: API `v_____` · web `v_____`.

---

## 13. Anexo: spike A1 (Mongo `rs0` + keyfile) — cómo probarlo en el Mac con Podman
Config: `deploy/docker-compose.prod.yml` servicio `mongo` (idéntico en `docker-compose.yml` de dev).
- `command: mongod --replSet rs0 --keyFile /tmp/mongo-keyfile --bind_ip_all`; el `entrypoint` copia el keyfile montado
  como secret a `/tmp` con dueño 999 y modo 400 (funciona con Docker y con Podman rootless).
- `docker-entrypoint.sh` de `mongo:7.0` **quita `--keyFile` y `--replSet`** en el mongod temporal de initdb, así que
  `initdb/01-app-user.js` crea el usuario de app igual que en standalone (verificado en el código del entrypoint).
- Init del RS: el healthcheck ejecuta `deploy/mongo/rs-init.js` (root): `rs.initiate({_id:"rs0",members:[{_id:0,host:"mongo:27017"}]})`
  solo si `NotYetInitialized`, y da verde **solo** como PRIMARY. Comando manual equivalente:
  `docker compose exec mongo sh -c 'mongosh -u "$MONGO_INITDB_ROOT_USERNAME" -p "$MONGO_INITDB_ROOT_PASSWORD" --authenticationDatabase admin /opt/condos/rs-init.js'`
```bash
M$ brew install podman docker-compose            # `podman compose` usa docker-compose como proveedor
M$ podman machine init --cpus 4 --memory 6144 && podman machine start     # (si no existe)
M$ ENGINE=podman deploy/spike/mongo-rs-spike.sh
#  Espera: initdb OK, rs0 PRIMARY mongo:27017, app user escribe, transacción commit=2 abort=0,
#  app sin acceso a admin, 27017 no publicado, reinicio OK y rs-init idempotente.  "Spike A1: 9 OK, 0 fallas"
M$ ENGINE=docker deploy/spike/mongo-rs-spike.sh   # igual en el droplet o en CI
```
Dev local (`docker-compose.yml`): `mkdir -p secrets && openssl rand -base64 756 > secrets/mongo-keyfile && chmod 400 secrets/mongo-keyfile`,
URI con `?replicaSet=rs0&authSource=condos`. Con un volumen standalone ya existente basta reiniciar: el healthcheck inicia `rs0` sobre los datos.
MinIO de dev: `cgr.dev/chainguard/minio` (fijar `MINIO_IMAGE=…@sha256:` en `.env`; obtener el digest con
`podman manifest inspect cgr.dev/chainguard/minio:latest` o `docker buildx imagetools inspect`).
