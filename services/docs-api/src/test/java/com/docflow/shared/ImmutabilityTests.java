package com.docflow.shared;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.docflow.IntegrationTest;
import com.docflow.TestUsers;
import org.junit.jupiter.api.Test;

/**
 * What the database itself guarantees, whoever connects: versions, blobs and audit events are
 * append-only; version numbers are consecutive; a document always has a current version; and
 * the app's login lacks the privileges to change what it may only add to.
 */
class ImmutabilityTests extends IntegrationTest {

    @Test
    void versionsCantBeChangedOrDeletedEvenByTheSuperuser() throws Exception {
        long document = documentWithOneVersion();

        assertThatThrownBy(() -> superuser().sql("UPDATE document_versions SET file_name = 'forged.pdf' WHERE document_id = :id")
                .param("id", document).update())
                .hasStackTraceContaining("document_versions is append-only");
        assertThatThrownBy(() -> superuser().sql("DELETE FROM document_versions WHERE document_id = :id")
                .param("id", document).update())
                .hasStackTraceContaining("document_versions is append-only");
    }

    @Test
    void theAuditTrailAndBlobsAreAppendOnly() throws Exception {
        long document = documentWithOneVersion();

        assertThatThrownBy(() -> superuser().sql("UPDATE audit_events SET actor = 'nobody' WHERE document_id = :id")
                .param("id", document).update())
                .hasStackTraceContaining("audit_events is append-only");
        assertThatThrownBy(() -> superuser().sql("DELETE FROM audit_events WHERE document_id = :id")
                .param("id", document).update())
                .hasStackTraceContaining("audit_events is append-only");
        assertThatThrownBy(() -> superuser().sql("UPDATE blobs SET size_bytes = size_bytes + 1 WHERE tenant_id = 'acme'").update())
                .hasStackTraceContaining("blobs is append-only");
        // No table references audit_events, so TRUNCATE reaches its trigger (and nothing else is at risk).
        assertThatThrownBy(() -> superuser().sql("TRUNCATE audit_events").update())
                .hasStackTraceContaining("audit_events is append-only: TRUNCATE refused");
    }

    @Test
    void theAppsLoginLacksThePrivilegeToChangeHistory() throws Exception {
        long document = documentWithOneVersion();

        // Refused before any trigger runs: the login simply has no UPDATE/DELETE grant.
        assertThatThrownBy(() -> asApp("acme", jdbc -> jdbc.sql("UPDATE document_versions SET comment = 'x' WHERE document_id = :id")
                .param("id", document).update()))
                .hasStackTraceContaining("permission denied");
        assertThatThrownBy(() -> asApp("acme", jdbc -> jdbc.sql("DELETE FROM audit_events WHERE document_id = :id")
                .param("id", document).update()))
                .hasStackTraceContaining("permission denied");
        // Column-level grants: a document's owner is fixed.
        assertThatThrownBy(() -> asApp("acme", jdbc -> jdbc.sql("UPDATE documents SET owner = 'mallory' WHERE id = :id")
                .param("id", document).update()))
                .hasStackTraceContaining("permission denied");
    }

    @Test
    void versionNumbersCantSkip() throws Exception {
        long document = documentWithOneVersion();

        assertThatThrownBy(() -> superuser().sql("""
                INSERT INTO document_versions (tenant_id, document_id, number, blob_sha256, size_bytes, mime_type, file_name,
                                               upload_id, created_by, created_at)
                SELECT tenant_id, document_id, 3, blob_sha256, size_bytes, mime_type, file_name, gen_random_uuid(), 'x', now()
                FROM document_versions WHERE document_id = :id
                """).param("id", document).update())
                .hasStackTraceContaining("but the next version is 2");
    }

    @Test
    void aDocumentCantBeCommittedWithoutAVersion() throws Exception {
        long folder = folderFor(TestUsers.ALICE, TestUsers.FRED);

        assertThatThrownBy(() -> superuser().sql("""
                INSERT INTO documents (tenant_id, folder_id, title, owner, status, created_by, created_at, updated_by, updated_at)
                VALUES ('acme', :folder, 'Empty', 'x', 'DRAFT', 'x', now(), 'x', now())
                """).param("folder", folder).update())
                .hasStackTraceContaining("has no current version");
    }

    private long documentWithOneVersion() throws Exception {
        long folder = folderFor(TestUsers.ALICE, TestUsers.FRED);
        return createDocument(TestUsers.FRED, folder, unique("Immutable-"), randomContent()).get("id").asLong();
    }
}
