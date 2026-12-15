package com.condos.board.config;

import io.minio.MinioClient;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Cliente S3-compatible (S2-04): MinIO en dev/CI y DigitalOcean Spaces (u otro S3) en prod.
 * Endpoint, región, bucket y estilo de URL (path-style o virtual-host) son configurables.
 */
@Configuration
public class MinioConfig {
    @Bean
    public MinioClient minioClient(
            @Value("${minio.endpoint}") String endpoint,
            @Value("${minio.accessKey}") String accessKey,
            @Value("${minio.secretKey}") String secretKey,
            @Value("${minio.region:us-east-1}") String region,
            @Value("${minio.path-style:true}") boolean pathStyle) {
        MinioClient client = MinioClient.builder()
                .endpoint(endpoint)
                .region(region)
                .credentials(accessKey, secretKey)
                .build();
        if (pathStyle) {
            client.disableVirtualStyleEndpoint();   // MinIO: http://minio:9000/<bucket>/<key>
        } else {
            client.enableVirtualStyleEndpoint();    // Spaces/S3: https://<bucket>.<region>.digitaloceanspaces.com/<key>
        }
        return client;
    }
}
