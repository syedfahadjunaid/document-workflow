package com.docflow.search;

/** How far a file's text extraction got (mirrors the CHECK constraint on {@code blob_texts.status}). */
public enum TextStatus {
    /** Waiting for, or being read by, the extraction worker. */
    PENDING,
    /** Text found: it is searchable. */
    DONE,
    /** The file has no text Tika can read: an image or a scan (there is no OCR). */
    EMPTY,
    /** Unreadable (a broken or encrypted file), or given up on after too many failed attempts. */
    FAILED,
    /** The file was deleted by a retention policy, and its text with it. */
    PURGED
}
