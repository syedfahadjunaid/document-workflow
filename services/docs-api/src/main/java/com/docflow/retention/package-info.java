/**
 * Retention and legal hold: what may be deleted, when, and what must not be.
 *
 * <ul>
 *   <li>{@link com.docflow.retention.RetentionPolicies}: per folder, inherited downwards, "keep a
 *       replaced version's file N days". The current and the published version are always kept.</li>
 *   <li>{@link com.docflow.retention.LegalHolds}: on a folder (with everything below it) or a
 *       document; while active, nothing it covers is deleted.</li>
 *   <li>{@link com.docflow.retention.RetentionRun} (hourly, or on an admin's request): deletes what
 *       is due through the documents module ({@code VersionPurges}), which keeps every record and
 *       removes only file bytes and extracted text.</li>
 * </ul>
 *
 * Depends on documents (deleting, and who may see what), folders (permissions) and audit.
 */
package com.docflow.retention;
