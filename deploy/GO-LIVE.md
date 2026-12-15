# GO-LIVE 2027-01 — Checklist ejecutable del droplet nuevo (S2-08)

**Decisiones base:** D2 (droplet **nuevo** en DO, `api.condosadmin.site`, Mongo `rs0`, backups en Spaces) ·
D3 (base **vacía**) · D4 (solo web). **Sin la firma de la sección 12 no hay deploy a prod.**
Cada casilla lleva **responsable** y **evidencia** (comando + salida pegada en `team/runbooks/go-live-2027-01.md`,
o captura). Seguridad revisa la evidencia de §2–§6 y §8 antes de la firma: una casilla sin evidencia ahí es bloqueante.

Convenciones: `M$` = en el Mac de Jorge · `S$` = en el droplet como el admin (`sudo` cuando se indica) ·
`R:` responsable (J = Jorge, DO = DevOps, SEC = Seguridad, QA).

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
`INTERNAL_AUTH_USER_SECRET` ≠ `INTERNAL_BOARD_SECRET`. `SPRING_DATA_MONGODB_URI` con el usuario de app,
`replicaSet=rs0&authSource=condos`. Mailgun: **API key nueva** de envío restringida al dominio y **revocar** la anterior.
- [ ] Evidencia (sin mostrar valores). R: DO.
```bash
S# chown root:root .env && chmod 600 .env                               # S2-SEC-07: deploy.sh rechaza otro dueño
S# stat -c '%a %U %n' .env secrets/mongo-keyfile                       # 600 root / 400 root
S# grep -cE '<|changeme|change-me|minioadmin|dsfgsdfg|ASDFJ|SDFGM' .env  # 0
S# awk -F= '/^(JWT_SECRET|INTERNAL_.*_SECRET)=/{print $1, length($2)}' .env   # JWT >= 44, internos 64
S# API_TAG=v0.2.0 WEB_TAG=v0.2.0 docker compose -p condos --env-file .env -f deploy/docker-compose.prod.yml config -q && echo OK
```

## 5. Base de datos (D3: vacía) y replica set
> **Auditoría ARQ-09 (`scripts/audit/arq09-audit`): FUERA de alcance por D3** (decisión del PO, 2026-12-15). La base de
> prod es **vacía** y no se migran datos, así que no hay `orgId` ni membresías legados que auditar. Si algún día se migra una
> org (D3 opción c), el script vuelve al backlog como requisito previo de esa migración.
- [ ] Volúmenes **nuevos** (droplet nuevo: `docker volume ls` sin `condos_mongo_data` antes del primer deploy). R: DO.
- [ ] Tras el primer deploy (§9): replica set con keyfile y auth, usuario de app limitado, sin puerto publicado. R: DO.
```bash
S# cd /opt/condos && export API_TAG=v0.2.0 WEB_TAG=v0.2.0
S# docker compose -p condos --env-file .env -f deploy/docker-compose.prod.yml exec -T mongo sh -c \
   'mongosh --quiet -u "$MONGO_INITDB_ROOT_USERNAME" -p "$MONGO_INITDB_ROOT_PASSWORD" --authenticationDatabase admin --eval \
   "print(rs.status().set, rs.status().members[0].stateStr); printjson(db.getSiblingDB(\"condos\").getUsers().users.map(u=>u.roles))"'
#  rs0 PRIMARY ; [ [ { role: 'readWrite', db: 'condos' } ] ]
S# docker compose ... exec -T mongo mongosh --quiet --eval 'db.adminCommand({listDatabases:1})'   # sin credenciales -> error de auth
S# docker compose ... exec -T mongo sh -c 'mongosh --quiet -u "$MONGO_INITDB_ROOT_USERNAME" -p "$MONGO_INITDB_ROOT_PASSWORD" --authenticationDatabase admin --eval "db.getSiblingDB(\"condos\").charges.getIndexes().map(i=>i.name)"'
#  incluye uq_regular_unit_schedule_period (índice anti-duplicado, S2-06/S2-08 punto 8)
```

## 6. Adjuntos: DO Spaces (recomendado) — decisión DEVOPS-S2-D5 *pendiente de aprobación*
MinIO archivó su edición comunitaria (sin imágenes nuevas; `quay.io/minio` rechaza pulls anónimos desde 2026-09-24).
**Recomendación DevOps:** en prod usar **Spaces** (S3 compatible, fuera del droplet, cifrado en reposo, sin parches
propios). MinIO queda en dev/CI con la imagen de Chainguard fijada por digest (overlay `docker-compose.minio.yml`).
- [ ] Bucket **privado** dedicado `condos-attachments-prod` (File Listing: Restricted; sin CDN). R: J.
- [ ] Llave **Limited access**: **Read/Write** (sin Delete, S2-SEC-09) **solo** en ese bucket → `S3_ACCESS_KEY`/`S3_SECRET_KEY`. Verificar que permite `HeadBucket` (board-api lo usa al arrancar). R: J.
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
- [ ] Bucket **separado** `condos-backups-prod` (privado) + llave Limited access **solo** a ese bucket y **solo de escritura** (sin List/Delete). `backup.sh` ya no borra nada desde el servidor (S2-SEC-01). R: J.
- [ ] **Retención y anti-borrado** en el bucket de backups (S2-SEC-01): lifecycle rule que expira objetos de `prod/` a los **14 días** y **versionado** activado (o Object Lock en modo *compliance* con retención de 14 días si el proveedor lo ofrece); así un servidor comprometido no puede eliminar respaldos. La llave con borrado/administración del bucket vive **solo** en el Mac/gestor de contraseñas. Evidencia: captura de la regla y `aws s3api get-bucket-lifecycle-configuration`/`get-bucket-versioning` (o `s3cmd info`). R: J/SEC.
- [ ] Usuario de Mongo **solo de respaldo** (`MONGO_BACKUP_USER`, roles `backup` + `clusterMonitor`, S2-SEC-10): lo crea `deploy/mongo/initdb/02-backup-user.js` en la base nueva; `backup.sh` ya no usa el root ni pasa contraseñas por argv. R: DO.
- [ ] Par de llaves `age`: la **privada** se queda en el Mac (y en el gestor de contraseñas); al servidor solo va la pública. R: J.
```bash
M$ age-keygen -o ~/condos-backup.agekey       # guardar también en el gestor de contraseñas; NO subirla
M$ age-keygen -y ~/condos-backup.agekey | ssh jorge@<IP> 'sudo tee /opt/condos/secrets/backup-age.pub'
S# cat > /opt/condos/secrets/spaces.env <<'EOF'      # chmod 600
SPACES_ENDPOINT=<región>.digitaloceanspaces.com
SPACES_BUCKET=condos-backups-prod
SPACES_PREFIX=prod
SPACES_KEY=<llave limitada al bucket de backups>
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

## 8. Borde: Traefik, TLS, headers, CORS y superficie
- [ ] DNS de prueba: en el Mac, `/etc/hosts` con `<IP> api.condosadmin.site condosadmin.site` para validar antes del corte (§10). R: DO.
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
