package com.docflow.notifications;

import com.docflow.directory.UserDirectory;
import com.docflow.directory.UserDirectory.DirectoryUser;
import com.docflow.shared.CurrentTenant;
import com.docflow.shared.DocflowProperties;
import com.docflow.workflow.ReviewEvents;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Emails people about reviews: "please review", "delegated to you", "escalated to you", and the
 * outcome for the author and the submitter.
 *
 * <p>Delivery is at least once. The events come from the outbox (Spring Modulith's event publication
 * registry): stored in the transaction that caused them, handed to this listener after commit, on
 * another thread, and handed again if it fails (say, the mail server is down). So each email is first
 * recorded in {@code notifications} under a dedup key, in the same transaction that sends it: a
 * redelivered event finds the row and sends nothing.
 *
 * <p>The methods are {@link TransactionalEventListener}s without {@code @Transactional}: the event
 * says which tenant it belongs to, and that tenant must be bound <em>before</em> the transaction
 * starts (row-level security), so the transaction is opened by hand inside
 * {@link CurrentTenant#runAs}.
 */
@Component
class ReviewNotifications {

    private static final Logger log = LoggerFactory.getLogger(ReviewNotifications.class);
    private static final DateTimeFormatter DUE = DateTimeFormatter.ofPattern("d MMM yyyy, HH:mm 'UTC'", Locale.ENGLISH);

    private final UserDirectory directory;
    private final JavaMailSender mail;
    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final DocflowProperties props;
    private final Clock clock;

    ReviewNotifications(UserDirectory directory, JavaMailSender mail, JdbcClient jdbc, PlatformTransactionManager transactionManager,
            DocflowProperties props, Clock clock) {
        this.directory = directory;
        this.mail = mail;
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(transactionManager);
        this.props = props;
        this.clock = clock;
    }

    @Async
    @TransactionalEventListener
    void on(ReviewEvents.TaskAssigned event) {
        String subject = switch (event.kind()) {
            case "DELEGATED" -> "Delegated to you: " + event.documentTitle();
            case "ESCALATION" -> "Overdue review escalated to you: " + event.documentTitle();
            default -> "Please review: " + event.documentTitle();
        };
        String due = event.dueAt() == null ? "" : "\nPlease decide by " + DUE.format(event.dueAt().atOffset(ZoneOffset.UTC)) + ".\n";
        String body = """
                Hello,

                "%s" (version %d) is waiting for your decision in the step "%s".
                %s
                Open it, read it, then approve, reject or delegate it:
                %s/documents/%d

                DocFlow
                """.formatted(event.documentTitle(), event.versionNumber(), event.stepName(), due, props.publicUrl(),
                event.documentId());
        CurrentTenant.runAs(event.tenantId(), () -> tx.executeWithoutResult(status ->
                send(event.tenantId(), "task-assigned:" + event.taskId(), event.assignee(), subject, body)));
    }

    @Async
    @TransactionalEventListener
    void on(ReviewEvents.ReviewFinished event) {
        String subject = switch (event.outcome()) {
            case "APPROVED" -> "Published: " + event.documentTitle() + " (version " + event.versionNumber() + ")";
            case "REJECTED" -> "Changes requested: " + event.documentTitle();
            default -> "Review withdrawn: " + event.documentTitle();
        };
        String outcome = switch (event.outcome()) {
            case "APPROVED" -> "was approved in every step and is now published.";
            case "REJECTED" -> "was rejected by " + event.decidedBy() + ":\n\n    " + Optional.ofNullable(event.comment()).orElse("")
                    + "\n\nIt is a draft again: upload a new version and submit it once more.";
            default -> "was withdrawn by " + event.decidedBy() + ". It is a draft again.";
        };
        String body = """
                Hello,

                The review of "%s" (version %d) %s

                %s/documents/%d

                DocFlow
                """.formatted(event.documentTitle(), event.versionNumber(), outcome, props.publicUrl(), event.documentId());
        Set<String> recipients = new LinkedHashSet<>();
        recipients.add(event.author());
        recipients.add(event.submittedBy());
        CurrentTenant.runAs(event.tenantId(), () -> tx.executeWithoutResult(status -> {
            for (String recipient : recipients) {
                send(event.tenantId(), "review-finished:" + event.reviewId() + ":" + recipient, recipient, subject, body);
            }
        }));
    }

    /** Records and sends one email, unless this dedup key was sent already. */
    private void send(String tenantId, String dedupKey, String username, String subject, String body) {
        Optional<DirectoryUser> user = directory.user(tenantId, username);
        if (user.isEmpty() || user.get().email() == null) {
            log.warn("Not notifying {} ({}): no email address in the directory", username, dedupKey);
            return;
        }
        int inserted = jdbc.sql("""
                INSERT INTO notifications (tenant_id, dedup_key, recipient, email, subject, sent_at)
                VALUES (:tenant, :key, :recipient, :email, :subject, :at)
                ON CONFLICT (tenant_id, dedup_key) DO NOTHING
                """)
                .param("tenant", tenantId)
                .param("key", dedupKey)
                .param("recipient", username)
                .param("email", user.get().email())
                .param("subject", subject)
                .param("at", OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC))
                .update();
        if (inserted == 0) {
            return; // already sent: this is a redelivery
        }
        SimpleMailMessage message = new SimpleMailMessage();
        message.setFrom(props.notifications().from());
        message.setTo(user.get().email());
        message.setSubject(subject);
        message.setText("Hello " + user.get().displayName() + ",\n" + body.substring(body.indexOf('\n') + 1));
        mail.send(message); // fails -> the transaction (and the row) roll back, and the event is retried
    }
}
