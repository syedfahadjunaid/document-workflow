package com.docflow.storage;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

/**
 * Makes sure the bucket exists when the API starts. The store can report "healthy" a moment
 * before it accepts bucket operations, so this retries for a little while before giving up (and
 * failing the startup, which Docker then retries).
 */
@Component
class StorageBootstrap implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(StorageBootstrap.class);
    private static final int ATTEMPTS = 10;

    private final BlobStorage storage;

    StorageBootstrap(BlobStorage storage) {
        this.storage = storage;
    }

    @Override
    public void run(ApplicationArguments args) throws InterruptedException {
        for (int attempt = 1; ; attempt++) {
            try {
                storage.ensureBucket();
                log.info("Object storage ready: bucket '{}'", storage.bucket());
                return;
            } catch (RuntimeException e) {
                if (attempt == ATTEMPTS) {
                    throw e;
                }
                log.warn("Object storage not ready yet (attempt {}/{}): {}", attempt, ATTEMPTS, e.getMessage());
                Thread.sleep(2_000);
            }
        }
    }
}
