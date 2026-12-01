package com.docflow.shared;

import static org.assertj.core.api.Assertions.assertThat;

import com.docflow.IntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.scheduling.config.TaskManagementConfigUtils;

/**
 * In tests the background jobs (upload cleanup, escalation, text extraction, indexing, outbox
 * maintenance) must not run by themselves: tests run them by hand, at the moment they choose, and
 * a job running on its own in between makes them flaky. {@code docflow.scheduling.enabled=false}
 * only works if nothing else turns scheduling on. A library did once (Spring Modulith's
 * "Moments", now excluded in pom.xml): the indexer then claimed documents behind a test's back.
 */
class SchedulingTests extends IntegrationTest {

    @Autowired
    private ApplicationContext context;

    @Test
    void noScheduledJobRunsInTests() {
        assertThat(context.containsBean(TaskManagementConfigUtils.SCHEDULED_ANNOTATION_PROCESSOR_BEAN_NAME))
                .as("something switched @Scheduled processing on (a dependency with @EnableScheduling?)")
                .isFalse();
    }
}
