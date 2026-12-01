package com.docflow.documents;

/**
 * "Is this person reviewing (or did they review) this document?" A reviewer may read the document
 * and download its versions even without permission on its folder: someone in Legal can review a
 * Finance policy they otherwise can't see.
 *
 * <p>Declared here, implemented by the workflow module (which knows the review tasks). That way
 * documents doesn't depend on workflow, while workflow depends on documents: no cycle
 * (dependency inversion; {@code ModularityTests} checks it).
 */
public interface ReviewerAccess {

    boolean isReviewer(String tenantId, String username, long documentId);
}
