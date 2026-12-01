package com.docflow;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.test.context.DynamicPropertyRegistrar;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.images.builder.ImageFromDockerfile;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * Real dependencies in throwaway Docker containers (Testcontainers): Postgres 18, SeaweedFS,
 * OpenSearch and Apache Tika. No in-memory database, no mocked S3 or search: the migrations,
 * triggers, row-level security policies, grants and locks under test are the real ones, and so are
 * presigned URLs, checksums, text extraction and the index's permissions.
 *
 * <p>Like production, Flyway runs as the schema owner (the container's superuser here) and the
 * application as {@code docflow_app}, with only the privileges the migrations grant and subject to
 * row-level security. Likewise OpenSearch is built from the stack's own Dockerfile
 * (infra/opensearch) and the application signs in as "docflow", limited to DocFlow's indices. So a
 * test also fails if the app tries something its logins may not do.
 */
@TestConfiguration(proxyBeanMethods = false)
public class TestcontainersConfiguration {

    static final String APP_ROLE = "docflow_app";
    static final String APP_PASSWORD = "docflow-app-test";
    static final String STORAGE_ACCESS_KEY = "test-access-key";
    static final String STORAGE_SECRET_KEY = "test-secret-key-0123456789";
    public static final String OPENSEARCH_ADMIN_PASSWORD = "Test-Admin-Passw0rd-4711";
    static final String OPENSEARCH_APP_PASSWORD = "Test-App-Passw0rd-4711";

    @Bean
    PostgreSQLContainer postgresContainer() {
        return new PostgreSQLContainer(DockerImageName.parse("postgres:18-alpine"))
                .withDatabaseName("docflow")
                .withInitScript("db/test-roles.sql")
                // The default is 60 s. On a slow or busy machine Postgres can take longer to
                // report "ready"; failing then would be a false alarm, not a bug.
                .withStartupTimeout(Duration.ofMinutes(3));
    }

    /**
     * SeaweedFS (master, volume server, filer and S3 gateway in one container). Its own type, because
     * PostgreSQLContainer is a GenericContainer too and Spring injects by type.
     */
    public static final class SeaweedFsContainer extends GenericContainer<SeaweedFsContainer> {

        SeaweedFsContainer() {
            super(DockerImageName.parse("chrislusf/seaweedfs:4.53"));
            withCommand("server", "-s3", "-filer", "-ip=127.0.0.1", "-ip.bind=0.0.0.0");
            withEnv("AWS_ACCESS_KEY_ID", STORAGE_ACCESS_KEY);
            withEnv("AWS_SECRET_ACCESS_KEY", STORAGE_SECRET_KEY);
            withExposedPorts(8333);
            waitingFor(Wait.forHttp("/healthz").forPort(8333).forStatusCode(200));
            withStartupTimeout(Duration.ofMinutes(3));
        }
    }

    /**
     * OpenSearch, built from infra/opensearch (the image Docker Compose runs): only the security
     * plugin, users "admin" and "docflow". The first build takes a minute or two; after that Docker's
     * layer cache makes it instant.
     */
    public static final class OpenSearchContainer extends GenericContainer<OpenSearchContainer> {

        OpenSearchContainer() {
            super(new ImageFromDockerfile("docflow-opensearch-test", false).withFileFromPath(".", openSearchDockerDirectory()));
            withEnv("discovery.type", "single-node");
            withEnv("OPENSEARCH_JAVA_OPTS", "-Xms512m -Xmx512m");
            withEnv("OPENSEARCH_INITIAL_ADMIN_PASSWORD", OPENSEARCH_ADMIN_PASSWORD);
            withEnv("DOCFLOW_OPENSEARCH_PASSWORD", OPENSEARCH_APP_PASSWORD);
            withEnv("plugins.security.ssl.http.enabled", "false");
            withEnv("action.auto_create_index", "false");
            withExposedPorts(9200);
            waitingFor(Wait.forHttp("/_cluster/health").forPort(9200)
                    .withBasicCredentials("admin", OPENSEARCH_ADMIN_PASSWORD).forStatusCode(200));
            withStartupTimeout(Duration.ofMinutes(5));
        }

        public String url() {
            return "http://" + getHost() + ":" + getMappedPort(9200);
        }

        /** infra/opensearch, from services/docs-api (where Maven runs) or from the repository root. */
        private static Path openSearchDockerDirectory() {
            for (Path candidate : new Path[] {Path.of("..", "..", "infra", "opensearch"), Path.of("infra", "opensearch")}) {
                if (Files.isRegularFile(candidate.resolve("Dockerfile"))) {
                    return candidate;
                }
            }
            throw new IllegalStateException("infra/opensearch not found from " + Path.of("").toAbsolutePath()
                    + ": run the tests from services/docs-api inside the repository (the whole repository mounted, in Docker)");
        }
    }

    /** Apache Tika's server (the same image as in Docker Compose). */
    public static final class TikaContainer extends GenericContainer<TikaContainer> {

        TikaContainer() {
            super(DockerImageName.parse("apache/tika:4.2.0"));
            withExposedPorts(9998);
            waitingFor(Wait.forHttp("/tika").forPort(9998).forStatusCode(200));
            withStartupTimeout(Duration.ofMinutes(3));
        }
    }

    /** Started by Spring when the context needs it (Testcontainers' Spring Boot support starts container beans). */
    @Bean
    SeaweedFsContainer seaweedfsContainer() {
        return new SeaweedFsContainer();
    }

    @Bean
    OpenSearchContainer openSearchContainer() {
        return new OpenSearchContainer();
    }

    @Bean
    TikaContainer tikaContainer() {
        return new TikaContainer();
    }

    /** ClamAV's protocol, faked in-process (see {@link FakeClamd}): no 1 GB of signatures in the tests. */
    @Bean(destroyMethod = "close")
    FakeClamd fakeClamd() throws java.io.IOException {
        return new FakeClamd();
    }

    @Bean
    DynamicPropertyRegistrar containerProperties(PostgreSQLContainer postgres, SeaweedFsContainer seaweedfs,
            OpenSearchContainer openSearch, TikaContainer tika, FakeClamd clamd) {
        return registry -> {
            registry.add("spring.datasource.url", () -> postgres.getJdbcUrl() + "&currentSchema=docflow");
            registry.add("spring.datasource.username", () -> APP_ROLE);
            registry.add("spring.datasource.password", () -> APP_PASSWORD);
            registry.add("spring.flyway.user", postgres::getUsername);
            registry.add("spring.flyway.password", postgres::getPassword);
            registry.add("spring.flyway.placeholders.appRole", () -> APP_ROLE);
            // No nginx in tests: presigned URLs point straight at the container, so tests PUT and GET there.
            String endpoint = "http://" + seaweedfs.getHost() + ":" + seaweedfs.getMappedPort(8333);
            registry.add("docflow.storage.endpoint", () -> endpoint);
            registry.add("docflow.storage.public-endpoint", () -> endpoint);
            registry.add("docflow.storage.access-key", () -> STORAGE_ACCESS_KEY);
            registry.add("docflow.storage.secret-key", () -> STORAGE_SECRET_KEY);
            registry.add("docflow.search.opensearch-uri", openSearch::url);
            registry.add("docflow.search.password", () -> OPENSEARCH_APP_PASSWORD);
            registry.add("docflow.search.tika-uri", () -> "http://" + tika.getHost() + ":" + tika.getMappedPort(9998));
            registry.add("docflow.scanning.host", () -> "localhost");
            registry.add("docflow.scanning.port", clamd::port);
        };
    }
}
