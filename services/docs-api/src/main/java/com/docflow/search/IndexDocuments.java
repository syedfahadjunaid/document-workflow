package com.docflow.search;

import com.docflow.documents.DocumentSnapshots.Snapshot;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * What one document looks like in the index (see {@code search/document-index.json}): its current
 * state, and its current version's extracted text. Permissions are not in it: they're applied at
 * search time from the folder id, so changing an access list needs no re-indexing.
 */
final class IndexDocuments {

    private IndexDocuments() {}

    /** The document's id in the index. Tenant first, so ids can never collide across tenants. */
    static String id(String tenantId, long documentId) {
        return tenantId + ":" + documentId;
    }

    /** @param text the current version's text, or null if extraction hasn't even been queued yet */
    static OpenSearch.BulkItem of(String tenantId, Snapshot document, BlobTexts.Text text) {
        ObjectNode json = JsonNodeFactory.instance.objectNode();
        json.put("tenantId", tenantId);
        json.put("documentId", document.documentId());
        json.put("folderId", document.folderId());
        json.put("title", Texts.withoutMarkers(document.title()));
        json.put("status", document.status().name());
        json.put("owner", document.owner());
        json.put("updatedAt", document.updatedAt().toString());
        json.put("versionNumber", document.versionNumber());
        json.put("fileName", Texts.withoutMarkers(document.fileName()));
        json.put("mimeType", document.mimeType());
        TextStatus status = text == null ? TextStatus.PENDING : text.status();
        json.put("textStatus", status.name());
        if (status == TextStatus.DONE) {
            json.put("content", text.content());
        }
        return new OpenSearch.BulkItem(id(tenantId, document.documentId()), json.toString());
    }
}
