# Entorno local en un comando (S3-11)

`deploy/local/up.sh` levanta **todo** Condomina en tu Mac (Podman, Apple Silicon) con el **mismo compose de
producción** (`deploy/docker-compose.prod.yml` + MinIO) y un overlay local (`deploy/local/docker-compose.local.yml`).
Entras por HTTPS sin avisos de certificado:

- API: `https://api.condomina.localhost:8443` (rutas bajo `/condos/api`)
- Web: `https://app.condomina.localhost:8443` (con `--with-web`) o Expo en `http://localhost:8081`

Todo escucha solo en `127.0.0.1`: nadie de tu red ve el entorno.

> El `docker-compose.yml` de la raíz queda **deprecado** para uso local (ARQ-24). No lo uses junto con `up.sh`.

---

## 1. Una sola vez: instalar lo necesario

En la Terminal del Mac:

```bash
brew install podman docker-compose mkcert nss
podman machine init --cpus 4 --memory 6144     # si ya tenías una máquina, ver abajo
podman machine start
podman compose version                          # debe decir "Docker Compose version v2.24" o mayor
```

- **Memoria:** hacen falta 6 GB en la máquina de Podman. Si ya existe con menos:
  `podman machine stop && podman machine set --memory 6144 && podman machine start`.
- **`podman compose` debe usar docker-compose**, no `podman-compose` (Python): el overlay usa `!override`, `secrets:` y
  `depends_on: service_completed_successfully`. Si `podman compose version` no dice "Docker Compose", ejecuta
  `brew uninstall podman-compose` (y deja `docker-compose` instalado).
- `nss` solo hace falta si usas Firefox.

Si tenías levantado el stack viejo (el `docker-compose.yml` de la raíz, contenedores `condos-*`), detenlo primero
desde la carpeta del backend: `podman compose -f docker-compose.yml down` (no borra sus volúmenes).

## 2. Levantar

Desde la carpeta del repo del backend:

```bash
deploy/local/up.sh
```

La primera vez:

1. **Revisa los requisitos** y te dice exactamente qué instalar o ejecutar si falta algo.
2. **Crea `deploy/local/.env`** completo, con secretos aleatorios (`openssl rand`), permisos 600 y fuera de git. Solo
   imprime los **nombres** de las variables, nunca los valores. Si ya existe, **solo agrega las que falten** (al final,
   con el comentario `# agregado por up.sh <fecha>`) y no toca las tuyas. Si una variable existente no sirve para local
   (por ejemplo, apunta a otro keyfile), te pregunta antes de cambiarla.
3. **Genera el keyfile de Mongo** (`deploy/local/secrets/mongo-keyfile`, 400).
4. **mkcert:** te avisa y pide confirmación para instalar su CA local en el Llavero (puede pedir tu contraseña de macOS),
   y genera el certificado **solo** para `*.condomina.localhost` en `deploy/local/certs/`.
5. **Compila las 5 APIs** con el `Dockerfile` común (la primera vez tarda unos minutos; después usa la caché de Maven).
6. **Levanta solo Mongo y prueba la contraseña** del `.env` contra el volumen **antes** de crear las APIs.
7. Levanta todo, **espera los healthchecks** y prueba un login por HTTPS. Si algo falla, muestra las últimas 40 líneas
   del log del contenedor que falló.

Al final verás las URLs y la cuenta del perfil local: **`superadmin@system.local` / `changeme`** (solo existe en tu
equipo con el perfil `local`; en prod está prohibida).

Correrlo otra vez es seguro: no regenera secretos, keyfile ni certificados, y no reinicia contenedores sanos.

### Otros comandos

```bash
deploy/local/up.sh status          # estado de los contenedores
deploy/local/up.sh down            # detiene todo (NO borra datos)
deploy/local/up.sh --dry-run       # valida requisitos, .env y compose y muestra el plan; no cambia nada
deploy/local/up.sh --help
```

## 3. La web

- **Rápido (modo dev de Expo):** en el repo del frontend
  ```bash
  BASE=https://api.condomina.localhost:8443
  EXPO_PUBLIC_API_BASE="$BASE/condos/api" npx expo start --web
  ```
  (`http://localhost:8081` ya está permitido en CORS del `.env` local).
- **La web empaquetada, como en prod:** `deploy/local/up.sh --with-web ~/ruta/al/repo-frontend`. Construye la imagen
  con la API local y la sirve en `https://app.condomina.localhost:8443`.

**Safari** no resuelve `*.localhost` por sí solo (Chrome, Firefox y curl sí). Para Safari:
`deploy/local/up.sh --safari-hosts` agrega `127.0.0.1 api.condomina.localhost app.condomina.localhost` a `/etc/hosts`
(te pide confirmación y `sudo`).

## 4. Imágenes de GHCR en lugar de compilar

```bash
deploy/local/up.sh --images ghcr:v0.3.0       # o ghcr:sha-abc1234
```

Usa las imágenes publicadas por CI (multi-arquitectura: corren nativas en Apple Silicon, sin emulación). Como los
paquetes son **privados**, `up.sh` inicia sesión en GHCR con un token guardado en el **Llavero**. El token nunca se
escribe en disco ni en el historial: va del Llavero a `podman login --password-stdin` por una tubería.

**Crear el token (una vez):**

1. GitHub → foto de perfil → **Settings** → **Developer settings** → **Personal access tokens** → **Tokens (classic)**
   → **Generate new token (classic)**.
2. Nombre: `condomina-ghcr-mac`. **Expiration:** 90 días.
3. Marca **solo** `read:packages`. Nada más (ni `repo`, ni `write:packages`).
   *GHCR no acepta tokens fine-grained; por eso es classic, pero con ese único permiso.*
4. **Generate token** y cópialo (GitHub no lo vuelve a mostrar).

**Guardarlo en el Llavero** (te pide el token; no lo escribas en la línea de comando):

```bash
security add-generic-password -U -s condomina-ghcr -a <tu-usuario-de-github> -w
```

Para cerrar la sesión de GHCR: `podman logout ghcr.io`. Para rotar el token: crea uno nuevo, vuelve a correr el
`security add-generic-password …` de arriba, `podman logout ghcr.io`, y revoca el anterior en GitHub.

## 5. Problemas conocidos (incidentes del 2026-12-16) y cómo los resuelve `up.sh`

| Síntoma | Causa | Qué hace `up.sh` |
|---|---|---|
| Las APIs se quedan en `Created` y faltan variables | `.env` viejo | Agrega solo las variables que faltan y lista sus nombres |
| `condos-mongo` *unhealthy*, `Authentication failed` | El volumen de Mongo se creó con otra contraseña | Lo detecta **antes** de crear las APIs y se detiene: "El volumen de Mongo se creó con otra contraseña. Opciones: restaurar el .env anterior o `up.sh --reset-data` (borra los datos locales)" |
| `ERR_CERT_AUTHORITY_INVALID` | Certificado sin una CA de confianza | CA de mkcert instalada (con aviso) y certificado para `*.condomina.localhost` |
| HSTS en el navegador | Un gateway que mandó `Strict-Transport-Security` | El gateway local **no** manda HSTS. Si Chrome lo tiene cacheado de antes: `chrome://net-internals/#hsts` → *Delete domain security policies* → `api.condomina.localhost` (y `app.…`) → **Delete** |
| 502 en el login | El navegador llegó a Traefik antes de que las APIs estuvieran sanas | `up.sh` espera los healthchecks y prueba el login por HTTPS antes de decir "Listo" |
| `toomanyrequests: You have reached your unauthenticated pull rate limit` (S4-04, 2026-12-17) | Docker Hub limita las descargas **anónimas** por IP (`traefik`, `mongo` y las imágenes base cuentan) | Termina con: "Límite de descargas de Docker Hub: corre `podman login docker.io` (cuenta gratuita, token de solo lectura) o espera unas horas y repite." Ver abajo |

**Límite de Docker Hub** (S4-04). Con una cuenta gratuita el límite es mayor y se cuenta por cuenta, no por IP. Crea un *Personal access token* de **solo lectura** (Docker Hub → Account settings → Personal access
tokens → *Read-only*) y entra una sola vez; Podman lo guarda en su archivo de autenticación y `up.sh` no lo pide ni
lo imprime:

```bash
podman login docker.io          # usuario de Docker Hub; como contraseña, el token de solo lectura
deploy/local/up.sh              # repetir; las imágenes ya descargadas no vuelven a contar
```

Sin cuenta, basta esperar unas horas: el contador anónimo se repone solo. `up.sh` detecta el límite en la compilación,
en el arranque de Mongo, en el `up` general y en `--with-web`; cualquier otro error se muestra tal cual.

**Borrar los datos locales** (por ejemplo, si perdiste el `.env` anterior):

```bash
deploy/local/up.sh --reset-data
```

Te muestra los volúmenes que va a borrar (solo los de `condomina-local_*`) y pide que escribas **`BORRAR`**
exactamente. Se niega a correr sin terminal, si el `.env` parece de producción o si existe `/opt/condos/.env`.

## 6. Seguridad del entorno local

- `deploy/local/.env`, `deploy/local/secrets/` y `deploy/local/certs/` están en `.gitignore`. Nunca copies aquí valores
  de producción: `up.sh` se niega a usar un `.env` con valores de prod o comprometidos (GO-LIVE §4.1).
- **La CA de mkcert nunca sale de tu Mac.** `rootCA-key.pem` (en `mkcert -CAROOT`) no se copia, no se monta en ningún
  contenedor y no se comparte; a Traefik solo se monta el certificado y la llave del host. Para quitarla del Llavero:
  `mkcert -uninstall`.
- El certificado es solo para `*.condomina.localhost`, nunca para un dominio real.

## 7. Qué se probó y dónde

- **En Linux con Docker** (sustituto, `CONTAINER_ENGINE=docker`; ver "Resultado DevOps" del Sprint 3): primera
  ejecución, re-ejecución idempotente, `.env` viejo y con permisos 644, valor inválido con y sin terminal, `.env` de
  prod o comprometido, volumen de Mongo con otra contraseña (por huella y por prueba de autenticación),
  `--reset-data` (`borrar`, `BORRAR␠`, vacío, sin TTY y `BORRAR`), `status`/`down` sin borrar volúmenes, HTTPS sin `-k`,
  sin HSTS, puertos solo en 127.0.0.1 y la CA sin montar.
- **Solo se puede probar en tu Mac** (evidencia pendiente, QA-S3-11a–e): la revisión de la máquina de Podman
  (estado y 6 GB), `podman compose` con docker-compose, el keyfile 400 a través del volumen compartido de Podman,
  `mkcert -install` en el Llavero y el navegador sin aviso, Safari con `--safari-hosts`, el login a GHCR con el token
  del Llavero, `--images ghcr:<tag>` nativo en arm64 y `--with-web`.
