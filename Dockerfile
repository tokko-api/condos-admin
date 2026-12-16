# syntax=docker/dockerfile:1.7
# =====================================================================
# Dockerfile COMÚN de las 5 APIs (S3-10: ARQ-22 + DEV-08..11). Contexto = raíz del repo.
#
#   docker buildx build --build-arg MODULE=auth-api -t condos-auth-api .
#
# Dos formas de obtener el jar (la etapa `build`):
#  1. CI (backend-ci / compose-smoke): el job Maven ya compiló y PROBÓ los jars. Se pasan con una
#     *named context* que REEMPLAZA la etapa `build` (no se descarga Maven ni se toca Maven Central):
#        --build-context build=./ci-jars/<module>     (el directorio contiene app.jar)
#  2. Local (`deploy/local/up.sh --build`): la etapa `build` compila con Maven y un cache mount de
#     BuildKit para ~/.m2 (no queda en la imagen final). Corre SIEMPRE en la arquitectura nativa
#     ($BUILDPLATFORM): el jar no depende de la arquitectura y QEMU nunca corre Maven.
#
# Runtime: JRE fijado por digest del índice multi-arquitectura, usuario 10001:10001 sin shell de login,
# capas de Spring Boot, java como PID 1 (ENTRYPOINT en forma exec; recibe SIGTERM y apaga ordenado).
# Las opciones de JVM llegan por JAVA_TOOL_OPTIONS desde el compose (no hay `sh -c` ni $JAVA_OPTS).
# =====================================================================

# Imágenes base fijadas por DIGEST del índice multi-arquitectura (amd64 + arm64), verificadas el
# 2026-12-16 con `docker buildx imagetools inspect <imagen>`. Actualizar tag y digest juntos.
ARG MAVEN_IMAGE=maven:3.9-eclipse-temurin-17@sha256:1a352420f7aba21f5ad08df31bab55f74c013fb491f1ae8ab1dd7ff9ed698584
ARG JRE_IMAGE=eclipse-temurin:17-jre-jammy@sha256:5a08413e590b6e5a47435cd77447bd965c76317a627dcc9b8239a43db5bde096

# ===================== build (se reemplaza en CI con --build-context build=...) =====================
FROM --platform=$BUILDPLATFORM ${MAVEN_IMAGE} AS build
ARG MODULE
WORKDIR /workspace
# El agregador referencia todos los módulos: hacen falta sus POMs para resolver el reactor.
COPY pom.xml ./
COPY shared-lib/pom.xml shared-lib/
COPY auth-api/pom.xml auth-api/
COPY tenant-api/pom.xml tenant-api/
COPY user-api/pom.xml user-api/
COPY board-api/pom.xml board-api/
COPY billing-api/pom.xml billing-api/
COPY shared-lib/src shared-lib/src
COPY ${MODULE}/src ${MODULE}/src
# El cache mount (~/.m2) vive solo en esta etapa y nunca se exporta. No se copia ningún settings.xml.
RUN --mount=type=cache,target=/root/.m2,sharing=locked \
    test -n "${MODULE}" \
 && mvn -B -ntp -pl "${MODULE}" -am -DskipTests package \
 && cp "${MODULE}/target/${MODULE}-"*.jar /app.jar

# ===================== layers (nativo: capas del jar y usuario de la app) =====================
# Corre en la arquitectura del builder. También crea el usuario 10001 aquí: /etc/passwd, group, shadow y
# gshadow de esta imagen base son idénticos en amd64 y arm64 (verificado el 2026-12-16), así que la etapa
# runtime solo COPIA archivos y no ejecuta nada bajo QEMU (el build multi-arquitectura no necesita emulación).
FROM --platform=$BUILDPLATFORM ${JRE_IMAGE} AS layers
WORKDIR /layers
COPY --from=build /app.jar /tmp/app.jar
RUN java -Djarmode=layertools -jar /tmp/app.jar extract --destination /layers \
 && groupadd --system --gid 10001 app \
 && useradd --system --uid 10001 --gid app --home-dir /nonexistent --no-create-home --shell /usr/sbin/nologin app

# ===================== runtime =====================
FROM ${JRE_IMAGE} AS runtime
ARG MODULE
LABEL org.opencontainers.image.title="condos-${MODULE}" \
      org.opencontainers.image.source="https://github.com/tokko-api/condos-admin"
# Usuario fijo no root (UID/GID 10001), sin shell de login ni home escribible (creado en `layers`).
# La imagen base ya trae curl (lo usa el HEALTHCHECK): no se instala nada con apt.
COPY --from=layers /etc/passwd /etc/group /etc/shadow /etc/gshadow /etc/
WORKDIR /app
# Capas de menos a más cambiantes (dependencias primero). Dueño root y solo lectura para la app.
COPY --from=layers /layers/dependencies/ ./
COPY --from=layers /layers/spring-boot-loader/ ./
COPY --from=layers /layers/snapshot-dependencies/ ./
COPY --from=layers /layers/application/ ./
USER 10001:10001
# Apagado ordenado dentro de los 10 s de `docker stop`: Tomcat deja de aceptar y espera hasta 5 s
# a las peticiones en curso. Los compose fijan JAVA_TOOL_OPTIONS (memoria); este es el valor por defecto.
# El logger del apagado de Tomcat queda en INFO (org.springframework está en WARN en los application.yml)
# para que "Commencing graceful shutdown" / "Graceful shutdown complete" queden en el log.
ENV SERVER_SHUTDOWN=graceful \
    SPRING_LIFECYCLE_TIMEOUT_PER_SHUTDOWN_PHASE=5s \
    LOGGING_LEVEL_ORG_SPRINGFRAMEWORK_BOOT_WEB_EMBEDDED_TOMCAT=INFO \
    JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=75 -XX:+ExitOnOutOfMemoryError -Duser.timezone=UTC"
EXPOSE 8080
HEALTHCHECK --interval=15s --timeout=5s --start-period=60s --retries=6 \
  CMD ["curl", "-fsS", "-o", "/dev/null", "http://localhost:8080/actuator/health"]
# Forma exec: java es el PID 1 y recibe SIGTERM directamente.
ENTRYPOINT ["java", "org.springframework.boot.loader.launch.JarLauncher"]
