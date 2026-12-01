/**
 * Full-text search over the documents' titles, file names and the text inside their files.
 *
 * <ol>
 *   <li><b>Extraction.</b> Every newly stored file is queued for text extraction (a trigger on
 *       {@code blobs} adds a {@code blob_texts} row). {@link com.docflow.search.TextExtractor}
 *       streams it from object storage to Apache Tika (its own container) and keeps the text in
 *       Postgres, once per distinct file.</li>
 *   <li><b>The outbox.</b> Every change to a document, and its file's text becoming ready, queues
 *       the document ({@code search_queue}, filled by triggers in the same transaction as the
 *       change). {@link com.docflow.search.SearchIndexer} writes each queued document's current
 *       state to OpenSearch. The index is eventually consistent (a second or two behind), and can be
 *       rebuilt from Postgres at any time ({@link com.docflow.search.SearchIndexes}).</li>
 *   <li><b>Searching.</b> {@link com.docflow.search.SearchService} puts the caller's tenant and
 *       visible folders <em>inside</em> the OpenSearch query ({@link com.docflow.search.SearchQuery}),
 *       so a forbidden document never appears in results, highlights or counts. Permissions aren't
 *       stored in the index: an access-list change applies to the very next search.</li>
 * </ol>
 *
 * <p>Depends on documents (their current state), folders (permissions), storage (file bytes) and
 * audit. Nothing depends on this module: documents don't know they're being indexed.
 */
package com.docflow.search;
