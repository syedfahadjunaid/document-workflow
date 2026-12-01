package com.docflow.folders;

/**
 * What a principal may do in a folder (and to the documents in it). Ordered: each level includes
 * the ones before it, so "the effective permission" is simply the highest level any matching
 * access-list entry grants.
 */
public enum Permission {
    /** See the folder and its documents, download versions, read a document's history. */
    VIEW,
    /** Also: create documents, upload new versions, rename, archive and restore documents. */
    EDIT,
    /** Also: create subfolders, rename the folder, change its access list. */
    MANAGE;

    public boolean includes(Permission other) {
        return compareTo(other) >= 0;
    }

    /** The level numbers the permission SQL uses (1, 2, 3). */
    static Permission ofLevel(int level) {
        return values()[level - 1];
    }
}
