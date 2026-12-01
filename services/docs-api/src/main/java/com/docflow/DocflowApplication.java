package com.docflow;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

/**
 * Document management with an approval workflow (milestone 1: store and version).
 *
 * <p>One deployable, split into modules that are the direct sub-packages of this one (Spring
 * Modulith checks the rules in {@code ModularityTests}):
 *
 * <pre>
 * shared     (open) errors, the signed-in Actor, security, tenancy, configuration
 * audit      the append-only audit trail                                   -> shared
 * storage    object storage over the S3 API: presigned URLs, hashing, copy -> shared
 * folders    the folder tree, access lists, permission checks             -> audit
 * documents  documents, uploads, immutable versions, downloads            -> folders, storage, audit
 * </pre>
 */
@SpringBootApplication
@ConfigurationPropertiesScan
public class DocflowApplication {

    public static void main(String[] args) {
        SpringApplication.run(DocflowApplication.class, args);
    }
}
