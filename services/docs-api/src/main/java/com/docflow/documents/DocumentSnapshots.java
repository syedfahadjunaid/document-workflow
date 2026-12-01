package com.docflow.documents;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Collection;
import java.util.List;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Documents as the search index needs them: the current state of each, with its current version's
 * file. For background work (the indexer, an index rebuild), so there is <b>no permission check</b>
 * here: the search module applies folder permissions inside every search query instead, and
 * checks them itself wherever it shows a single document.
 */
@Service
@Transactional(readOnly = true)
public class DocumentSnapshots {

    /**
     * One document's current state.
     *
     * @param blobSha256 the current version's file (by content hash): where its extracted text is
     */
    public record Snapshot(long documentId, long folderId, String title, DocumentStatus status, String owner,
            Instant updatedAt, int versionNumber, String fileName, String mimeType, String blobSha256) {}

    private static final String SELECT = """
            SELECT d.id, d.folder_id, d.title, d.status, d.owner, d.updated_at,
                   v.number, v.file_name, v.mime_type, v.blob_sha256
            FROM documents d
            JOIN document_versions v ON v.tenant_id = d.tenant_id AND v.id = d.current_version_id
            """;

    private final JdbcClient jdbc;

    DocumentSnapshots(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** The documents with these ids (unknown ids are simply missing from the result). */
    public List<Snapshot> of(String tenantId, Collection<Long> documentIds) {
        if (documentIds.isEmpty()) {
            return List.of();
        }
        return jdbc.sql(SELECT + "WHERE d.tenant_id = :tenant AND d.id IN (:ids) ORDER BY d.id")
                .param("tenant", tenantId)
                .param("ids", documentIds)
                .query(DocumentSnapshots::snapshot)
                .list();
    }

    /** All of the tenant's documents, a page at a time: those with an id above {@code afterId}, in id order. */
    public List<Snapshot> page(String tenantId, long afterId, int limit) {
        return jdbc.sql(SELECT + "WHERE d.tenant_id = :tenant AND d.id > :after ORDER BY d.id LIMIT :limit")
                .param("tenant", tenantId)
                .param("after", afterId)
                .param("limit", limit)
                .query(DocumentSnapshots::snapshot)
                .list();
    }

    /** How many documents the tenant has (archived ones included). */
    public long count(String tenantId) {
        return jdbc.sql("SELECT count(*) FROM documents WHERE tenant_id = :tenant")
                .param("tenant", tenantId)
                .query(Long.class).single();
    }

    private static Snapshot snapshot(ResultSet rs, int row) throws SQLException {
        return new Snapshot(rs.getLong("id"), rs.getLong("folder_id"), rs.getString("title"),
                DocumentStatus.valueOf(rs.getString("status")), rs.getString("owner"),
                rs.getObject("updated_at", OffsetDateTime.class).toInstant(), rs.getInt("number"),
                rs.getString("file_name"), rs.getString("mime_type"), rs.getString("blob_sha256"));
    }
}
