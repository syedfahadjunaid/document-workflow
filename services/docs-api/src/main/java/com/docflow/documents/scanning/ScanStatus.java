package com.docflow.documents.scanning;

/** Where a stored file stands with virus scanning (mirrors the CHECK constraint on {@code blob_scans.status}). */
public enum ScanStatus {
    /** Stored before scanning existed, not scanned yet (the background job will). */
    PENDING,
    /** ClamAV found nothing. */
    CLEAN,
    /** ClamAV found something: quarantined (no downloads, no review). */
    INFECTED
}
