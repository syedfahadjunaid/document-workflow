package com.docflow;

import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSenderImpl;

/** Replaces the SMTP sender in tests: keeps every message instead of sending it. */
public class RecordingMailSender extends JavaMailSenderImpl {

    private final Queue<SimpleMailMessage> sent = new ConcurrentLinkedQueue<>();

    @Override
    public void send(SimpleMailMessage... messages) {
        sent.addAll(List.of(messages));
    }

    /** Messages to this address whose subject contains {@code text}. */
    public List<SimpleMailMessage> to(String email, String text) {
        return sent.stream()
                .filter(m -> m.getTo() != null && List.of(m.getTo()).contains(email))
                .filter(m -> m.getSubject() != null && m.getSubject().contains(text))
                .toList();
    }
}
