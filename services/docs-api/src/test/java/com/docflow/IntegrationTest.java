package com.docflow;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.docflow.shared.CurrentTenant;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.Supplier;
import org.awaitility.Awaitility;
import org.awaitility.core.ConditionFactory;
import org.junit.jupiter.api.AfterEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Base class for integration tests: the whole application against real Postgres and SeaweedFS
 * containers, called over HTTP (MockMvc) with real signed tokens. All subclasses share one Spring
 * context, and so one database and one bucket.
 *
 * <p>Isolation without cleanup: every test creates its own folders (random names) and files
 * (random contents) and only asserts on those.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Import({TestcontainersConfiguration.class, IntegrationTest.TestBeans.class})
public abstract class IntegrationTest {

    @TestConfiguration(proxyBeanMethods = false)
    static class TestBeans {

        /** Replaces the system clock everywhere in the app. */
        @Bean
        @Primary
        MutableClock testClock() {
            return new MutableClock();
        }

        /** Trusts tokens signed by {@link TestTokens} (instead of Keycloak's keys). */
        @Bean
        @Primary
        JwtDecoder testJwtDecoder() {
            return TestTokens.decoder();
        }

        /** The demo realm's people, in memory (instead of Keycloak's admin API). */
        @Bean
        @Primary
        TestDirectory testDirectory() {
            return new TestDirectory();
        }

        /** Keeps emails instead of sending them. */
        @Bean
        @Primary
        RecordingMailSender recordingMailSender() {
            return new RecordingMailSender();
        }
    }

    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    /** Headers Java's HttpClient sets itself and refuses to take from the caller (browsers too). */
    private static final Set<String> RESTRICTED_HEADERS = Set.of("host", "content-length", "connection", "expect", "upgrade");

    @Autowired
    protected MockMvc mvc;

    @Autowired
    protected JsonMapper json;

    @Autowired
    protected MutableClock clock;

    @Autowired
    protected TestDirectory directory;

    @Autowired
    protected RecordingMailSender mail;

    @Autowired
    protected FakeClamd clamd;

    @Autowired
    private PostgreSQLContainer postgres;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Autowired
    private JdbcClient appJdbc;

    @AfterEach
    void resetClock() {
        clock.reset();
        directory.reset();
        clamd.comeBack();
    }

    /** For things that happen in event listeners, after commit, on another thread (notifications). */
    protected static ConditionFactory eventually() {
        return Awaitility.await().atMost(Duration.ofSeconds(15)).pollInterval(Duration.ofMillis(50));
    }

    protected static String unique(String prefix) {
        return prefix + UUID.randomUUID().toString().replace("-", "").substring(0, 8).toUpperCase(Locale.ROOT);
    }

    // ---- database access for assertions -------------------------------------------------------

    /**
     * The database as its superuser: sees every tenant (superusers bypass row-level security).
     * For assertions only; the application never connects like this.
     */
    protected JdbcClient superuser() {
        return JdbcClient.create(new DriverManagerDataSource(postgres.getJdbcUrl() + "&currentSchema=docflow",
                postgres.getUsername(), postgres.getPassword()));
    }

    /** Runs {@code work} as the application's login, in a transaction set to {@code tenantId} (row-level security on). */
    protected <T> T asApp(String tenantId, java.util.function.Function<JdbcClient, T> work) {
        Supplier<T> inTransaction = () -> new TransactionTemplate(transactionManager).execute(status -> work.apply(appJdbc));
        return tenantId == null ? inTransaction.get() : CurrentTenant.callAs(tenantId, inTransaction::get);
    }

    // ---- folders --------------------------------------------------------------------------------

    protected long rootFolder(TestUsers.User admin, String name) throws Exception {
        return post("/api/folders", admin, Map.of("name", name)).get("id").asLong();
    }

    protected long subfolder(TestUsers.User user, long parentId, String name) throws Exception {
        return post("/api/folders", user, Map.of("parentId", parentId, "name", name)).get("id").asLong();
    }

    /** One access-list entry, e.g. {@code entry("GROUP", "legal", "VIEW")}. */
    protected static Map<String, Object> entry(String type, String principal, String permission) {
        return Map.of("principalType", type, "principal", principal, "permission", permission);
    }

    /** Replaces a folder's access list (reads the folder version first, like the UI). */
    protected JsonNode setAcl(TestUsers.User manager, long folderId, boolean inherit, List<Map<String, Object>> entries)
            throws Exception {
        long version = get("/api/folders/" + folderId + "/acl", manager).get("version").asLong();
        return read(performPut("/api/folders/" + folderId + "/acl", manager,
                Map.of("inheritAcl", inherit, "version", version, "entries", entries)).andExpect(status().isOk()));
    }

    /** A root folder (created by {@code admin}) where {@code author} may EDIT. */
    protected long folderFor(TestUsers.User admin, TestUsers.User author) throws Exception {
        long folder = rootFolder(admin, unique("Folder-"));
        setAcl(admin, folder, true, List.of(entry("USER", author.username(), "EDIT")));
        return folder;
    }

    // ---- uploads --------------------------------------------------------------------------------

    protected static byte[] randomContent() {
        return ("%PDF-1.4 test document " + UUID.randomUUID() + "\n").repeat(20).getBytes(StandardCharsets.US_ASCII);
    }

    protected static String sha256(byte[] content) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    protected static Map<String, Object> newDocument(long folderId, String title, byte[] content) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("folderId", folderId);
        body.put("title", title);
        body.put("fileName", title + ".pdf");
        body.put("mimeType", "application/pdf");
        body.put("sizeBytes", content.length);
        body.put("sha256", sha256(content));
        return body;
    }

    protected static Map<String, Object> newVersion(long documentId, int basedOn, byte[] content) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("documentId", documentId);
        body.put("basedOnVersion", basedOn);
        body.put("fileName", "v" + (basedOn + 1) + ".pdf");
        body.put("mimeType", "application/pdf");
        body.put("sizeBytes", content.length);
        body.put("sha256", sha256(content));
        return body;
    }

    protected JsonNode startUpload(TestUsers.User user, Map<String, Object> body) throws Exception {
        return read(perform("/api/uploads", user, body).andExpect(status().isCreated()));
    }

    /** PUTs bytes to the presigned URL from {@code started}, with its signed headers, like a browser would. */
    protected int putFile(JsonNode started, byte[] content) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(started.get("uploadUrl").asString()))
                .PUT(HttpRequest.BodyPublishers.ofByteArray(content));
        for (Map.Entry<String, JsonNode> header : started.get("uploadHeaders").properties()) {
            if (!RESTRICTED_HEADERS.contains(header.getKey().toLowerCase(Locale.ROOT))) {
                request.header(header.getKey(), header.getValue().asString());
            }
        }
        return HTTP.send(request.build(), HttpResponse.BodyHandlers.discarding()).statusCode();
    }

    protected ResultActions complete(TestUsers.User user, JsonNode started) throws Exception {
        return mvc.perform(MockMvcRequestBuilders.post("/api/uploads/" + started.get("uploadId").asString() + "/complete")
                .with(user.bearer()));
    }

    /** Start, PUT (unless the content is already stored), complete: returns the document detail. */
    protected JsonNode upload(TestUsers.User user, Map<String, Object> body, byte[] content) throws Exception {
        JsonNode started = startUpload(user, body);
        if (!started.get("alreadyStored").asBoolean()) {
            assertThat(putFile(started, content)).as("PUT to the presigned URL").isEqualTo(200);
        }
        return read(complete(user, started).andExpect(status().isOk()));
    }

    protected JsonNode createDocument(TestUsers.User user, long folderId, String title, byte[] content) throws Exception {
        return upload(user, newDocument(folderId, title, content), content);
    }

    /** GETs a URL (a presigned download) and returns status, headers and body. */
    protected HttpResponse<byte[]> fetch(URI url) throws Exception {
        return HTTP.send(HttpRequest.newBuilder(url).GET().build(), HttpResponse.BodyHandlers.ofByteArray());
    }

    // ---- reviews ----------------------------------------------------------------------------------------

    /** Submits the document for review with the latest version of {@code workflowKey}. */
    protected ResultActions submitReview(TestUsers.User user, long documentId, String workflowKey) throws Exception {
        long version = get("/api/documents/" + documentId, user).get("version").asLong();
        return perform("/api/documents/" + documentId + "/reviews", user,
                Map.of("workflowKey", workflowKey, "documentVersion", version));
    }

    protected JsonNode reviewOf(TestUsers.User user, long documentId) throws Exception {
        return get("/api/documents/" + documentId + "/reviews", user);
    }

    /** The user's open task for this document (fails if there is none). */
    protected long taskOn(TestUsers.User user, long documentId) throws Exception {
        return get("/api/tasks", user).valueStream()
                .filter(t -> t.get("documentId").asLong() == documentId)
                .findFirst().orElseThrow(() -> new AssertionError(user.username() + " has no task on document " + documentId))
                .get("taskId").asLong();
    }

    protected boolean hasTaskOn(TestUsers.User user, long documentId) throws Exception {
        return get("/api/tasks", user).valueStream().anyMatch(t -> t.get("documentId").asLong() == documentId);
    }

    protected ResultActions decide(TestUsers.User user, long taskId, String decision, String comment) throws Exception {
        return perform("/api/tasks/" + taskId + "/" + decision, user, comment == null ? Map.of() : Map.of("comment", comment));
    }

    /** A document by {@code author} in a folder where the author may EDIT. */
    protected long reviewableDocument(TestUsers.User author, String title) throws Exception {
        long folder = folderFor(TestUsers.ALICE, author);
        return createDocument(author, folder, title, randomContent()).get("id").asLong();
    }

    // ---- HTTP helpers -----------------------------------------------------------------------------

    protected JsonNode get(String path, TestUsers.User user) throws Exception {
        return read(mvc.perform(MockMvcRequestBuilders.get(path).with(user.bearer())).andExpect(status().isOk()));
    }

    protected ResultActions performGet(String path, TestUsers.User user) throws Exception {
        return mvc.perform(MockMvcRequestBuilders.get(path).with(user.bearer()));
    }

    protected JsonNode post(String path, TestUsers.User user, Object body) throws Exception {
        return read(perform(path, user, body).andExpect(status().is2xxSuccessful()));
    }

    protected ResultActions perform(String path, TestUsers.User user, Object body) throws Exception {
        return mvc.perform(MockMvcRequestBuilders.post(path).with(user.bearer())
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(body)));
    }

    protected ResultActions performPut(String path, TestUsers.User user, Object body) throws Exception {
        return mvc.perform(MockMvcRequestBuilders.put(path).with(user.bearer())
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(body)));
    }

    protected JsonNode read(ResultActions result) throws Exception {
        String content = result.andReturn().getResponse().getContentAsString();
        return content.isEmpty() ? json.createObjectNode() : json.readTree(content);
    }

    // ---- concurrency ------------------------------------------------------------------------------

    /**
     * Runs the tasks on separate threads, released at the same moment by a latch, and returns
     * each one's outcome (the result, or the exception it threw).
     */
    protected static <T> List<Object> race(List<Callable<T>> tasks) throws Exception {
        CountDownLatch start = new CountDownLatch(1);
        try (ExecutorService pool = Executors.newFixedThreadPool(tasks.size())) {
            List<Future<Object>> futures = new ArrayList<>();
            for (Callable<T> task : tasks) {
                futures.add(pool.submit(() -> {
                    start.await();
                    try {
                        return task.call();
                    } catch (Exception e) {
                        return e;
                    }
                }));
            }
            start.countDown();
            List<Object> outcomes = new ArrayList<>();
            for (Future<Object> future : futures) {
                outcomes.add(future.get());
            }
            return outcomes;
        }
    }
}
