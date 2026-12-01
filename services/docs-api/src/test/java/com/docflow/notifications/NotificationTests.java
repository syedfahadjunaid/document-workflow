package com.docflow.notifications;

import static org.assertj.core.api.Assertions.assertThat;

import com.docflow.IntegrationTest;
import com.docflow.TestDirectory;
import com.docflow.workflow.ReviewEvents;
import java.time.Duration;
import java.util.concurrent.ThreadLocalRandom;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/** Review emails: content, and at most one email per event even when the outbox delivers it twice. */
class NotificationTests extends IntegrationTest {

    @Autowired
    ReviewNotifications notifications;

    @Test
    void aRedeliveredEventSendsNoSecondEmail() {
        long taskId = ThreadLocalRandom.current().nextLong(1_000_000, Long.MAX_VALUE);
        String title = unique("Redelivered ");
        ReviewEvents.TaskAssigned event = new ReviewEvents.TaskAssigned("acme", 1, taskId, 42, title, 3, "Legal review",
                "lena", "REGULAR", clock.instant().plus(Duration.ofHours(48)));

        notifications.on(event);
        notifications.on(event); // the outbox may hand an event over again (at-least-once delivery)

        eventually().untilAsserted(() -> assertThat(superuser().sql("SELECT count(*) FROM notifications WHERE dedup_key = :key")
                .param("key", "task-assigned:" + taskId).query(Long.class).single()).isEqualTo(1));
        eventually().untilAsserted(() -> assertThat(mail.to(TestDirectory.emailOf("lena"), title)).singleElement()
                .satisfies(message -> {
                    assertThat(message.getSubject()).isEqualTo("Please review: " + title);
                    assertThat(message.getText()).contains("Hello Lena Legal,", "version 3", "Legal review",
                            "http://localhost:5980/documents/42", "Please decide by");
                }));
    }

    @Test
    void theOutcomeGoesToTheAuthorAndTheSubmitterOnce() {
        long reviewId = ThreadLocalRandom.current().nextLong(1_000_000, Long.MAX_VALUE);
        String title = unique("Outcome ");
        notifications.on(new ReviewEvents.ReviewFinished("acme", reviewId, 7, title, 2, "REJECTED", "dora",
                "Clause 4 is unclear", "fred", "fred"));

        eventually().untilAsserted(() -> assertThat(mail.to(TestDirectory.emailOf("fred"), title)).singleElement()
                .satisfies(message -> assertThat(message.getText()).contains("rejected by dora", "Clause 4 is unclear")));
    }
}
