package com.docflow.search;

import com.docflow.shared.DocflowProperties;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * Apache Tika's server, which reads the text out of a file: PDF, Word, Excel, PowerPoint, plain
 * text and many more. One call: PUT the bytes to {@code /tika/text}, get plain text back.
 *
 * <ul>
 *   <li>{@code /tika/text}, not {@code /tika}: in Tika 4, {@code /tika} answers "text/plain" with
 *       Markdown-escaped text ({@code word\_x}, {@code \<b\>}), which would put backslashes into the
 *       index and the snippets.</li>
 *   <li>The file is streamed from object storage straight to Tika; it's never held in memory.</li>
 *   <li>We don't tell Tika what the file claims to be (the uploader's declared type): it detects
 *       the format from the bytes itself.</li>
 *   <li>At most {@code max-text-chars} characters are read; the rest of the answer is dropped and
 *       the text marked truncated.</li>
 *   <li>Tika answering 4xx means it can't read this file (broken, encrypted, or a format it doesn't
 *       know): asking again won't help. A 5xx, a timeout or no answer at all may be temporary.</li>
 * </ul>
 */
@Component
class Tika {

    /** What Tika made of a file. */
    sealed interface Result permits Extracted, Unreadable {}

    /** @param text the file's text, tidied ({@link Texts#clean}); empty if the file has none (an image) */
    record Extracted(String text, boolean truncated) implements Result {}

    /** @param status Tika's answer (422: it couldn't parse the file) */
    record Unreadable(int status) implements Result {}

    /** Tika couldn't be reached, timed out or failed: try again later. */
    static class TikaUnavailableException extends RuntimeException {
        TikaUnavailableException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final URI endpoint;
    private final Duration timeout;
    private final int maxChars;

    @Autowired
    Tika(DocflowProperties props) {
        this(props.search().tikaUri(), props.search().extractionTimeout(), props.search().maxTextChars());
    }

    Tika(URI tikaUri, Duration timeout, int maxChars) {
        this.endpoint = tikaUri.resolve("/tika/text");
        this.timeout = timeout;
        this.maxChars = maxChars;
    }

    /** Sends {@code content} ({@code size} bytes) to Tika. Doesn't close {@code content}. */
    Result extract(InputStream content, long size) {
        HttpRequest request = HttpRequest.newBuilder(endpoint)
                .timeout(timeout)
                .header("Accept", "text/plain; charset=UTF-8")
                .PUT(HttpRequest.BodyPublishers.fromPublisher(HttpRequest.BodyPublishers.ofInputStream(() -> content), size))
                .build();
        HttpResponse<InputStream> response;
        try {
            response = http.send(request, HttpResponse.BodyHandlers.ofInputStream());
        } catch (IOException e) {
            throw new TikaUnavailableException("Tika can't be reached: " + e, e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new TikaUnavailableException("Interrupted while waiting for Tika", e);
        }
        try (InputStream body = response.body()) {
            int status = response.statusCode();
            if (status == 200) {
                return read(body);
            }
            if (status >= 400 && status < 500) {
                return new Unreadable(status);
            }
            throw new TikaUnavailableException("Tika answered HTTP " + status, null);
        } catch (IOException e) {
            throw new TikaUnavailableException("Reading Tika's answer failed: " + e, e);
        }
    }

    /** Reads at most {@code maxChars} characters; if there is more, stops (closing drops the rest). */
    private Extracted read(InputStream body) throws IOException {
        Reader reader = new InputStreamReader(body, StandardCharsets.UTF_8);
        StringBuilder text = new StringBuilder();
        char[] buffer = new char[16 * 1024];
        boolean truncated = false;
        for (int read = reader.read(buffer); read != -1; read = reader.read(buffer)) {
            int room = maxChars - text.length();
            if (read > room) {
                text.append(buffer, 0, room);
                truncated = true;
                break;
            }
            text.append(buffer, 0, read);
        }
        return new Extracted(Texts.clean(text), truncated);
    }
}
