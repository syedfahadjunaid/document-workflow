package com.docflow.storage;

import com.docflow.shared.DocflowProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.checksums.RequestChecksumCalculation;
import software.amazon.awssdk.core.checksums.ResponseChecksumValidation;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;

/**
 * The S3 client (server-side calls) and the presigner (URLs for browsers and scripts).
 *
 * <p>They point at different addresses on purpose. The client calls the store directly (inside
 * Docker, {@code http://seaweedfs:8333}). Presigned URLs are for browsers, and a signature covers
 * the host name, so they are signed for the host the browser will actually use: nginx on the web
 * app's own origin, which forwards {@code /docflow-blobs/...} to the store with the Host header
 * unchanged. Presigning is pure computation (HMAC); the presigner never connects anywhere.
 *
 * <p>Path-style URLs ({@code http://host/bucket/key}) because the bucket isn't a DNS name here.
 */
@Configuration(proxyBeanMethods = false)
class StorageConfig {

    @Bean
    S3Client s3Client(DocflowProperties props) {
        DocflowProperties.Storage storage = props.storage();
        return S3Client.builder()
                .endpointOverride(storage.endpoint())
                .region(Region.of(storage.region()))
                .credentialsProvider(credentials(storage))
                .forcePathStyle(true)
                // Recent SDKs add CRC checksums to every upload and check them on every download by
                // default. Not every S3-compatible store supports those headers; this app verifies
                // content with its own SHA-256 instead, so only send checksums an operation requires.
                .requestChecksumCalculation(RequestChecksumCalculation.WHEN_REQUIRED)
                .responseChecksumValidation(ResponseChecksumValidation.WHEN_REQUIRED)
                .build();
    }

    @Bean
    S3Presigner s3Presigner(DocflowProperties props) {
        DocflowProperties.Storage storage = props.storage();
        return S3Presigner.builder()
                .endpointOverride(storage.publicEndpoint())
                .region(Region.of(storage.region()))
                .credentialsProvider(credentials(storage))
                .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(true).build())
                .build();
    }

    private static StaticCredentialsProvider credentials(DocflowProperties.Storage storage) {
        return StaticCredentialsProvider.create(AwsBasicCredentials.create(storage.accessKey(), storage.secretKey()));
    }
}
