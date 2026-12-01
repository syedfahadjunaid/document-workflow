package com.docflow.shared;

import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Application settings under {@code docflow.*} in application.yml, bound once at startup.
 *
 * @param publicUrl     where people reach the web app (nginx), e.g. http://localhost:5980. The sign-in
 *                      redirect URI and links in emails are built from it, never from request headers
 * @param keycloak      browser sign-in, bearer-token checks and the user directory
 * @param storage       the S3-compatible object store holding the files
 * @param uploads       limits and lifetimes of uploads and download links
 * @param reviews       the review workflow's background job
 * @param notifications review emails
 * @param events        maintenance of the event publication registry (the outbox)
 * @param search        the full-text index (OpenSearch) and text extraction (Apache Tika)
 * @param signatures    the keystore whose key signs review decisions
 * @param retention     the job that deletes replaced versions past their retention period
 * @param scanning      virus scanning of uploads (ClamAV)
 * @param scheduling    background jobs (tests switch them off and run them by hand)
 */
@ConfigurationProperties("docflow")
public record DocflowProperties(
        String publicUrl,
        Keycloak keycloak,
        Storage storage,
        Uploads uploads,
        Reviews reviews,
        Notifications notifications,
        Events events,
        Search search,
        Signatures signatures,
        Retention retention,
        Scanning scanning,
        Scheduling scheduling) {

    /**
     * @param issuerUri      the realm as browsers and scripts see it; the {@code iss} of every token
     * @param backchannelUri the same realm as this service reaches it (inside Docker:
     *                       http://keycloak:8080/realms/docflow, because "localhost" there is the container)
     * @param audience       the {@code aud} every bearer token must carry: tokens for other apps are refused
     * @param clientId       this app's confidential client for browser sign-in ("docflow-web")
     * @param clientSecret   its secret (from .env; the browser never sees it)
     * @param adminUri       the realm's admin REST API, as this service reaches it (the user directory)
     * @param directoryClientId     the confidential client whose service account reads the directory
     * @param directoryClientSecret its secret (from .env)
     */
    public record Keycloak(String issuerUri, String backchannelUri, String audience, String clientId, String clientSecret,
            String adminUri, String directoryClientId, String directoryClientSecret) {}

    /**
     * @param endpoint       where this service sends S3 calls (inside Docker: http://seaweedfs:8333)
     * @param publicEndpoint the origin presigned URLs point at (nginx, same origin as the web app). A
     *                       signature covers the host, so it must be the host the browser will use
     * @param region         signature region (SeaweedFS accepts any)
     * @param accessKey      S3 credentials (from .env)
     * @param secretKey      S3 credentials (from .env)
     * @param bucket         the one bucket holding every tenant's files, under "tenant/..." prefixes
     */
    public record Storage(URI endpoint, URI publicEndpoint, String region, String accessKey, String secretKey, String bucket) {}

    /**
     * @param urlTtl          how long an upload (and its signed URL) stays valid
     * @param downloadUrlTtl  how long a signed download URL stays valid
     * @param maxBytes        the largest accepted file
     * @param allowedTypes    the accepted (declared) media types
     * @param cleanupInterval how often expired uploads are cleaned up
     * @param verifyingGrace  how long past its expiry a "verifying" upload counts as still running
     */
    public record Uploads(Duration urlTtl, Duration downloadUrlTtl, long maxBytes, List<String> allowedTypes,
            Duration cleanupInterval, Duration verifyingGrace) {

        public Uploads {
            allowedTypes = List.copyOf(allowedTypes);
        }
    }

    /** @param escalationInterval how often overdue review steps are looked for */
    public record Reviews(Duration escalationInterval) {}

    /** @param from the sender of review emails */
    public record Notifications(String from) {}

    /**
     * @param resubmitFailedAfter how old a failed event publication must be before it is retried
     * @param keepCompletedFor    how long completed publications are kept (for debugging) before deletion
     */
    public record Events(Duration resubmitFailedAfter, Duration keepCompletedFor) {}

    /**
     * @param opensearchUri      the OpenSearch node (inside Docker: http://opensearch:9200)
     * @param username           who the API signs in as ("docflow": DocFlow's indices only)
     * @param password           its password (from .env)
     * @param requestTimeout     how long one OpenSearch call may take
     * @param tikaUri            the Tika server that extracts text (inside Docker: http://tika:9998)
     * @param extractionTimeout  how long one file's extraction may take
     * @param maxTextChars       the most text kept per file; the rest is cut off (marked truncated)
     * @param extractionInterval how often the extraction worker looks for new files
     * @param indexInterval      how often the indexer looks at its queue
     * @param lease              how long a worker reserves what it claimed (another takes over after)
     * @param maxAttempts        failed extraction attempts (Tika unreachable) before giving up on a file
     */
    public record Search(URI opensearchUri, String username, String password, Duration requestTimeout, URI tikaUri,
            Duration extractionTimeout, int maxTextChars, Duration extractionInterval, Duration indexInterval,
            Duration lease, int maxAttempts) {}

    /**
     * @param keystorePath     the PKCS#12 keystore with the signing keys (created on first start)
     * @param keystorePassword protects it (from .env)
     */
    public record Signatures(Path keystorePath, String keystorePassword) {}

    /** @param interval how often the retention job runs */
    public record Retention(Duration interval) {}

    /**
     * @param host               ClamAV's daemon (inside Docker: clamav)
     * @param port               its TCP port (3310)
     * @param timeout            how long one scan may take
     * @param backgroundInterval how often files stored before scanning existed are looked for
     */
    public record Scanning(String host, int port, Duration timeout, Duration backgroundInterval) {}

    /** @param enabled whether the scheduled jobs run */
    public record Scheduling(boolean enabled) {}
}
