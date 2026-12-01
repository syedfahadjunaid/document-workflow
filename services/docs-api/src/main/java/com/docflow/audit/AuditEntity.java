package com.docflow.audit;

/** What an audit event is about (mirrors the CHECK constraint on {@code audit_events.entity_type}). */
public enum AuditEntity {
    FOLDER,
    DOCUMENT,
    UPLOAD,
    REVIEW,
    WORKFLOW,
    SEARCH_INDEX
}
