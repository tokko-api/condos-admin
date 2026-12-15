package com.condos.board.config;

import io.minio.BucketExistsArgs;
import io.minio.MinioClient;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * S2-02 / SEC-17: board-api ya NO crea el bucket (su usuario de servicio no tiene permisos de admin).
 * El bucket, el usuario de servicio y su política los crea {@code scripts/minio/minio-init.sh}
 * (servicio one-shot {@code minio-init} del compose, con el root). Aquí solo se verifica que el bucket
 * existe; si no, board-api no arranca.
 */
@Slf4j
@Configuration
@RequiredArgsConstructor
public class MinioBucketInitializer {

    private final MinioClient minio;

    @Value("${minio.bucket}")
    private String bucket;

    @Bean
    ApplicationRunner verifyBucketExists() {
        return args -> verify(minio, bucket);
    }

    static void verify(MinioClient minio, String bucket) throws Exception {
        boolean exists = minio.bucketExists(BucketExistsArgs.builder().bucket(bucket).build());
        if (!exists) {
            throw new IllegalStateException("El bucket de MinIO '" + bucket
                    + "' no existe: ejecuta minio-init (scripts/minio/minio-init.sh) antes de arrancar board-api");
        }
        log.info("MinIO bucket '{}' verificado.", bucket);
    }
}
