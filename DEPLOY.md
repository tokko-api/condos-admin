# Guia de Despliegue - DigitalOcean

> **Sprint 2 (S2-07) — producción se despliega POR IMAGEN, nunca compilando en el servidor.**
> Lo de abajo de la línea "Guía anterior" queda solo como referencia para dev local.
> El checklist del droplet nuevo (provisión, secretos, backups, firma) está en `deploy/GO-LIVE.md`.

## Producción: release, deploy y rollback

**Piezas** (todo en `deploy/`, se copia a `/opt/condos/deploy/` en el servidor, dueño root):

| Archivo | Qué hace |
|---|---|
| `docker-compose.prod.yml` | Compose **autónomo** de prod: imágenes GHCR `:${API_TAG}`/`:${WEB_TAG}`, Mongo `rs0` + keyfile, Traefik sin dashboard, `SPRING_PROFILES_ACTIVE=prod`, healthchecks, logs con `max-size`. Sin `build:` |
| `docker-compose.minio.yml` | Overlay opcional (CI y `OBJECT_STORAGE=minio`): MinIO de Chainguard fijado por digest + `minio-init` |
| `traefik/dynamic.yml` | Routers de prod: excluye `/internal`, Swagger; headers HSTS/CSP/nosniff/frame |
| `deploy.sh` | `--api vX --web vY`: valida tags, `config`, `pull`, `up --wait`, registra en `/opt/condos/RELEASES` con digests, conserva 3 releases; **rollback automático** si fallan los healthchecks |
| `check-env.sh` | (S9-04) Valida el `.env` de prod sin imprimir valores: obligatorias, sin valores de ejemplo/dev, longitudes mínimas, sin secretos repetidos. `deploy.sh` lo corre antes de levantar; pruebas en `deploy/tests/check-env-test.sh` |
| `rollback.sh` | Vuelve a la release buena anterior (verifica digests; se salta las `failed`) |
| `dispatch.sh` | Comando forzado de SSH del usuario `deploy` (`deploy <api> <web>` / `rollback` / `status`) |
| `backup.sh` / `restore.sh` | Backup cifrado (age) a Spaces y restauración verificada (S2-08) |

### 1. Crear una release (tag inmutable)
1. Merge a `main` → `backend-ci` publica `ghcr.io/tokko-api/condos-<svc>:sha-<7>` (job bloqueante).
2. Esperar `backend-ci` verde en ese commit y crear el tag **sobre un commit de main**:
   `git tag -a v0.2.0 -m "v0.2.0" <sha> && git push origin v0.2.0` (rc: `v0.2.0-rc1`).
3. `release.yml` valida el tag, pide aprobación (environment `production`) y re-etiqueta
   `sha-<7>` → `v0.2.0` **sin recompilar**, verificando que el digest es el que pasó CI.
   Nunca sobrescribe un `vX.Y.Z` existente. El frontend hace lo mismo (`condos-web`).

### 2. Desplegar (desde el Mac de Jorge)
```bash
ssh -i ~/.ssh/condos_deploy deploy@<droplet> "deploy v0.2.0 v0.2.0"   # api, web
ssh -i ~/.ssh/condos_deploy deploy@<droplet> status
```
La llave `condos_deploy` es **dedicada** (ed25519 con passphrase) y en el servidor entra con
`restrict,command="/opt/condos/deploy/dispatch.sh"`: no da shell. `deploy` no está en el grupo
docker; sudo solo le permite `deploy.sh` y `rollback.sh` (root, no editables).
Alternativa: workflow `deploy.yml` (manual, environment `production`), apagado hasta que
`CD_SSH_ENABLED=true` (Sprint 3).

Códigos de `deploy.sh`: `0` OK · `2` falló y se hizo rollback automático · `3` falló y no se pudo
restaurar (revisar `docker compose logs`) · `1` validación (no tocó el stack).

### 3. Rollback (objetivo ≤ 5 min)
```bash
ssh -i ~/.ssh/condos_deploy deploy@<droplet> rollback
```
Usa `RELEASES` (`fecha  deploy|rollback|failed  api  web  digests`). Si no hay release anterior
válida, lo dice y **no toca el stack**. Las migraciones son aditivas (A6), por eso volver a la
versión anterior es seguro.

### 4. Login de solo lectura a GHCR en el servidor
- Token **classic** con **solo `read:packages`** (GHCR no acepta fine-grained), de una cuenta
  de máquina con lectura a `condos-*` y `condos-web`; expiración 90 días.
- Como root: `docker login ghcr.io -u <cuenta> --password-stdin` (queda en `/root/.docker/config.json`, 600).
- **Rotación:** crear el token nuevo → `docker login` de nuevo → `deploy.sh --status` + un `pull` de
  prueba → revocar el anterior. Anotar la fecha de vencimiento en el runbook.
- Los paquetes de GHCR deben ser **privados**.

### 5. Imágenes de las APIs (S3-10)
- **Un solo `Dockerfile`** en la raíz (`--build-arg MODULE=<api>`); los `*/Dockerfile` por servicio ya no existen.
- **CI construye con el jar ya probado:** `Maven verify (17)` sube los jars (`app-jars`) y los jobs de imagen los pasan
  con `--build-context build=ci-jars/<api>`, que reemplaza la etapa Maven. Ningún build de imagen descarga Maven ni
  toca Maven Central (cierra el 429 del PR #7). En local (`deploy/local/up.sh --build`) la etapa `build` compila con
  Maven y un cache mount de BuildKit (`~/.m2`), que no queda en la imagen.
- **Multi-arquitectura:** en `main`, `publish` construye `linux/amd64` + `linux/arm64` con buildx. El jar se compila una
  vez y la etapa runtime solo copia archivos (el usuario se crea en la etapa nativa), así que nada corre bajo QEMU
  (queda instalado por si algún día se agrega un `RUN`). `provenance`/`sbom` apagados: el **índice** es determinista y su
  digest es el que `release.yml` promueve sin recompilar (y verifica que tenga las dos plataformas). En PR solo amd64.
- **Runtime:** `eclipse-temurin:17-jre-jammy` fijado por digest del índice, usuario **10001:10001** sin shell,
  `ENTRYPOINT ["java", …JarLauncher]` (java es el PID 1, recibe SIGTERM), `server.shutdown=graceful` con 5 s por fase:
  `docker stop` termina en < 10 s con código 143. `HEALTHCHECK` con curl sobre `/actuator/health`.
- **Compose de prod:** `read_only: true` + `tmpfs: /tmp` (64 MB; Tomcat y las subidas multipart de 10 MB escriben ahí).
  Las APIs **no escriben en volúmenes** (Mongo y MinIO tienen los suyos y su propio usuario), así que pasar a imágenes sin
  root **no necesita ningún `chown`** en el droplet.

| Servicio | `mem_limit` | Heap máx. (`MaxRAMPercentage=75`) |
|---|---|---|
| auth-api, user-api, tenant-api | 384m | ~288 MiB |
| board-api, billing-api | 512m | ~384 MiB |
| mongo | 1g (WiredTiger 0.4 GB) | — |
| frontend (nginx) | 128m | — |

`JAVA_TOOL_OPTIONS` (`-XX:MaxRAMPercentage=75 -XX:+ExitOnOutOfMemoryError -Duser.timezone=UTC`) solo se fija en el compose:
no viene del `.env` ni del usuario. El 25 % restante cubre metaspace, code cache e hilos. Si una API muere por OOM
(`docker inspect -f '{{.State.OOMKilled}}'`), subir su `mem_limit` (no el porcentaje) y anotarlo aquí. Total de las
APIs: 2,1 GB; con Mongo y Traefik cabe en un droplet de 4 GB.

---

# Guía anterior (dev local / referencia; NO usar para prod)


Este documento describe como desplegar el sistema condos-admin en un Droplet de DigitalOcean.

## Requisitos del Servidor

### Especificaciones Minimas

| Recurso      | Minimo | Recomendado |
|--------------|--------|-------------|
| CPU          | 2 vCPU | 4 vCPU      |
| RAM          | 4 GB   | 8 GB        |
| Almacenamiento| 50 GB | 100 GB      |
| SO           | Ubuntu 22.04 LTS | Ubuntu 22.04 LTS |

### Servicios Necesarios

- Docker
- Docker Compose v2
- Firewall (ufw)

## Preparacion del Servidor

### 1. Actualizar el sistema

```bash
# Conectar al servidor
ssh root@tu-droplet-ip

# Actualizar paquetes
apt update && apt upgrade -y

# Instalar herramientas basicas
apt install -y curl wget git
```

### 2. Instalar Docker

```bash
# Instalar Docker
curl -fsSL https://get.docker.com | sh

# Agregar usuario al grupo docker (opcional)
usermod -aG docker $USER

# Verificar instalacion
docker --version
docker compose version
```

### 3. Configurar Firewall

```bash
# Habilitar puertos necesarios
ufw allow 22/tcp      # SSH
ufw allow 80/tcp      # HTTP
ufw allow 443/tcp     # HTTPS

# Habilitar firewall
ufw enable

# Verificar estado
ufw status
```

### 4. Crear usuario de aplicacion (recomendado)

```bash
# Crear usuario para la aplicacion
adduser condosadmin
usermod -aG docker condosadmin
usermod -aG sudo condosadmin

# Cambiar a este usuario
su - condosadmin
```

## Despliegue de la Aplicacion

### 1. Clonar el repositorio

```bash
# Crear directorio
mkdir -p /opt/condos-admin
cd /opt/condos-admin

# Clonar repositorio
git clone https://github.com/tokko-api/condos-admin.git .

# O copiar archivos via scp
# scp -r ./condos-admin condosadmin@tu-droplet:/opt/
```

### 2. Configurar variables de entorno

```bash
# Crear archivo .env
cp .env.example .env
nano .env
```

**Configuracion de produccion (.env):**

```env
# Proyecto
PROJECT_NAME=condos
NETWORK_NAME=condos-admin-net

# MongoDB (CAMBIAR ESTOS VALORES)
MONGO_INITDB_ROOT_USERNAME=condos_admin_prod
MONGO_INITDB_ROOT_PASSWORD=<generar-password-seguro>
MONGO_INITDB_DATABASE=condos
MONGO_PORT=27017

# Usuario de aplicacion creado por mongo_init/init.js al primer arranque
# (debe coincidir con el usuario/password usados en SPRING_DATA_MONGODB_URI abajo)
APP_MONGO_USER=<generar-usuario-seguro>
APP_MONGO_PASSWORD=<generar-password-seguro>

# URI que usan los microservicios. Usa APP_MONGO_USER/APP_MONGO_PASSWORD y
# authSource=condos (init.js crea ese usuario en la DB "condos", no en admin).
SPRING_DATA_MONGODB_URI=mongodb://<APP_MONGO_USER>:<APP_MONGO_PASSWORD>@mongo:27017/condos?authSource=condos

# JWT (CAMBIAR ESTOS VALORES)
JWT_SECRET=<generar-secreto-64-caracteres>
JWT_EXPIRES_MINUTES=240

# MinIO (CAMBIAR ESTOS VALORES)
MINIO_ROOT_USER=<generar-usuario-seguro>
MINIO_ROOT_PASSWORD=<generar-password-seguro>
MINIO_PORT=9000
MINIO_CONSOLE_PORT=9001

# Perfil de Spring
SPRING_PROFILES_ACTIVE=prod

# Email para Let's Encrypt
ACME_EMAIL=tu-email@dominio.com

# URLs publicas
PUBLIC_API_BASE=https://api.tu-dominio.com
```

**Generar secretos seguros:**

```bash
# JWT_SECRET (64 caracteres)
openssl rand -base64 64 | tr -d '\n'

# Password MongoDB
openssl rand -base64 32 | tr -d '\n'

# MinIO credentials
openssl rand -hex 16
```

### 3. Configurar dominio

Editar `gateway/traefik_dynamic.yml` con tu dominio:

```yaml
http:
  routers:
    r-auth:
      rule: "Host(`api.tu-dominio.com`) && PathPrefix(`/condos/api/auth`)"
      # ... resto de configuracion
```

### 4. Construir y levantar servicios

> S3-10: hay un solo `Dockerfile` común en la raíz (`--build-arg MODULE=<api>`), **multi-stage**: compila cada
> microservicio con Maven dentro de la imagen (etapa `build`) y solo deja las capas del `.jar` en la imagen final.
> Por eso en el Droplet **solo necesitas Docker** — no hace falta instalar Maven
> ni el JDK, ni subir los `target/`. El primer `build` tarda (descarga Maven +
> dependencias); los siguientes usan cache.

```bash
# Construir imagenes (compila dentro de Docker)
docker compose build

# Levantar servicios
docker compose up -d

# Verificar estado
docker compose ps
docker compose logs -f
```

### 5. Verificar salud de los servicios

```bash
# Verificar MongoDB
docker compose exec mongo mongosh -u $MONGO_INITDB_ROOT_USERNAME -p $MONGO_INITDB_ROOT_PASSWORD --eval "db.adminCommand('ping')"

# Verificar auth-api
curl http://localhost:8080/actuator/health

# Verificar conectividad
curl https://api.tu-dominio.com/condos/api/auth/ping
```

## Configuracion de Dominio y SSL

### 1. Configurar DNS

En tu proveedor de DNS (Cloudflare, Namecheap, etc.):

| Tipo  | Nombre          | Valor              |
|-------|-----------------|--------------------|
| A     | api             | IP_DEL_DROPLET     |
| A     | @               | IP_DEL_DROPLET     |
| CNAME | www             | tu-dominio.com     |

### 2. Let's Encrypt (automatico)

Traefik configura automaticamente SSL con Let's Encrypt. El certificado se guarda en `acme.json`.

```bash
# Crear archivo de certificados
touch acme.json
chmod 600 acme.json
```

### 3. Verificar SSL

```bash
# Verificar certificado
curl -vI https://api.tu-dominio.com 2>&1 | grep "SSL certificate"
```

## Mantenimiento

### Logs

```bash
# Ver logs de todos los servicios
docker compose logs -f

# Ver logs de un servicio especifico
docker compose logs -f auth-api

# Ver logs en tiempo real
docker compose logs -f --tail=100
```

### Backups

```bash
# Backup de MongoDB
docker compose exec mongo mongodump --archive=/tmp/backup.archive \
  -u $MONGO_INITDB_ROOT_USERNAME -p $MONGO_INITDB_ROOT_PASSWORD

# Copiar backup al host
docker compose cp mongo:/tmp/backup.archive ./backups/$(date +%Y%m%d_%H%M%S).archive

# Backup de MinIO
docker compose exec minio mc mirror local/ /tmp/minio-backup/
```

### Actualizacion

```bash
# Detener servicios
docker compose down

# Actualizar codigo
git pull origin main

# Reconstruir y levantar
docker compose build --no-cache
docker compose up -d
```

### Rollback

```bash
# Volver a version anterior
git checkout <commit-hash>
docker compose build
docker compose up -d
```

## Monitoreo

### Health Checks

```bash
# Verificar todos los servicios
for service in auth-api tenant-api user-api board-api; do
  echo "Checking $service..."
  docker compose exec $service curl -s http://localhost:8080/actuator/health
done
```

### Recursos

```bash
# Uso de recursos
docker stats

# Espacio en disco
df -h

# Memoria
free -h
```

## Troubleshooting

### Los contenedores no inician

```bash
# Verificar logs
docker compose logs auth-api

# Verificar variables de entorno
docker compose config

# Verificar red
docker network ls
docker network inspect condos-admin-net
```

### Error de conexion a MongoDB

```bash
# Verificar que MongoDB esta corriendo
docker compose ps mongo

# Verificar credenciales
docker compose exec mongo mongosh -u $MONGO_INITDB_ROOT_USERNAME -p $MONGO_INITDB_ROOT_PASSWORD

# Verificar URI de conexion
echo $SPRING_DATA_MONGODB_URI
```

### Error de SSL/Certificado

```bash
# Verificar que acme.json tiene permisos correctos
ls -la acme.json

# Verificar logs de Traefik
docker compose logs traefik

# Forzar renovacion de certificado
rm acme.json && docker compose restart traefik
```

## Seguridad Adicional

### 1. Puertos de MongoDB y MinIO (ya no se exponen por defecto)

El `docker-compose.yml` de este repo **ya no publica** los puertos de Mongo (27017)
ni de MinIO (9000/9001) al host. Docker manipula `iptables` directamente y suele
**evitar las reglas de `ufw`**, asi que publicarlos expondria estos servicios a
internet aunque el firewall diga lo contrario. Ambos servicios solo se acceden
por la red interna de Docker (`mongo:27017`, `minio:9000`).

Si necesitas acceso puntual para debug, usa un tunel SSH en vez de exponer el puerto:

```bash
ssh -L 27017:localhost:27017 usuario@tu-droplet   # Mongo
ssh -L 9001:localhost:9001 usuario@tu-droplet     # Consola MinIO
```

### 2. notify-api no se despliega todavia

El modulo `notify-api` en este repo es actualmente una copia duplicada de
`auth-api` (mismo `artifactId` en su `pom.xml`, mismos paquetes `com.condos.auth.*`).
No esta incluido en `docker-compose.yml` hasta aclarar que debia contener
realmente. No lo agregues al despliegue sin revisar/reescribir su codigo primero.

### 2. Configurar fail2ban (opcional)

```bash
apt install fail2ban
systemctl enable fail2ban
systemctl start fail2ban
```

### 3. Actualizaciones automaticas

```bash
# Instalar unattended-upgrades
apt install unattended-upgrades
dpkg-reconfigure -plow unattended-upgrades
```

## Costos Estimados (DigitalOcean)

| Recurso       | Costo Mensual |
|---------------|---------------|
| Droplet 4GB   | ~$24/mes      |
| Backup        | ~$4.80/mes    |
| Dominio       | ~$12/year     |
| **Total**     | ~$29/mes      |

## Soporte

Para problemas durante el despliegue, revisar:
1. Logs de Docker (`docker compose logs`)
2. Estado de los contenedores (`docker compose ps`)
3. Conexion de red (`docker network inspect`)
4. Variables de entorno (`docker compose config`)