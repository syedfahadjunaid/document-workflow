package com.docflow.documents.scanning;

import com.docflow.shared.DocflowProperties;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * ClamAV's daemon (clamd), over its TCP protocol. Two commands are used:
 *
 * <ul>
 *   <li>{@code zVERSION}: which engine and virus database answer (recorded with each scan);</li>
 *   <li>{@code zINSTREAM}: the file follows in chunks, each a 4-byte big-endian length and that many
 *       bytes, ended by a zero length. The answer is {@code stream: OK}, {@code stream: <name> FOUND},
 *       or {@code ... ERROR} (e.g. the stream exceeds clamd's StreamMaxLength, 100 MB by default).</li>
 * </ul>
 * The "z" prefix makes clamd end its answers with a NUL byte instead of a newline.
 *
 * <p>The file is streamed from object storage straight to clamd; it is never held in memory.
 */
@Component
public class ClamAv {

    /** What ClamAV said about a file. */
    public sealed interface Verdict permits Clean, Infected {
        /** The ClamAV and database version that judged it, e.g. "ClamAV 1.5.5/28191/Sun Nov 22 06:27:13 2026". */
        String engine();
    }

    public record Clean(String engine) implements Verdict {}

    /** @param signature what was found, e.g. "Win.Test.EICAR_HDB-1" */
    public record Infected(String signature, String engine) implements Verdict {}

    /** ClamAV can't be reached or didn't answer: nothing can be judged, try again later. */
    public static class ScannerUnavailableException extends RuntimeException {
        ScannerUnavailableException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /** ClamAV refused this file (e.g. too large to scan): it can't be judged, and won't be on retry. */
    public static class NotScannableException extends RuntimeException {
        NotScannableException(String message) {
            super(message);
        }
    }

    private static final int CHUNK = 64 * 1024;

    private final String host;
    private final int port;
    private final Duration timeout;

    @Autowired
    ClamAv(DocflowProperties props) {
        this(props.scanning().host(), props.scanning().port(), props.scanning().timeout());
    }

    public ClamAv(String host, int port, Duration timeout) {
        this.host = host;
        this.port = port;
        this.timeout = timeout;
    }

    /** Scans the stream's content (doesn't close it). */
    public Verdict scan(InputStream content) {
        String engine = version();
        String reply;
        try (Socket socket = connect()) {
            OutputStream out = socket.getOutputStream();
            out.write("zINSTREAM\0".getBytes(StandardCharsets.US_ASCII));
            byte[] buffer = new byte[CHUNK];
            try {
                for (int read = content.read(buffer); read != -1; read = content.read(buffer)) {
                    out.write(ByteBuffer.allocate(4).putInt(read).array());
                    out.write(buffer, 0, read);
                }
                out.write(new byte[4]); // a zero-length chunk: the end of the file
                out.flush();
            } catch (IOException e) {
                // clamd may stop reading early (e.g. "size limit exceeded") and say why: read its answer anyway.
                reply = readReply(socket);
                if (reply.endsWith("ERROR")) {
                    throw new NotScannableException(reply);
                }
                throw e;
            }
            reply = readReply(socket);
        } catch (IOException e) {
            throw new ScannerUnavailableException("ClamAV can't be reached at " + host + ":" + port + ": " + e, e);
        }
        if (reply.equals("stream: OK")) {
            return new Clean(engine);
        }
        if (reply.startsWith("stream: ") && reply.endsWith(" FOUND")) {
            return new Infected(reply.substring("stream: ".length(), reply.length() - " FOUND".length()), engine);
        }
        if (reply.endsWith("ERROR")) {
            throw new NotScannableException(reply);
        }
        throw new ScannerUnavailableException("Unexpected answer from ClamAV: " + reply, null);
    }

    /** The engine and database version, e.g. "ClamAV 1.5.5/28191/Sun Nov 22 06:27:13 2026". */
    public String version() {
        try (Socket socket = connect()) {
            socket.getOutputStream().write("zVERSION\0".getBytes(StandardCharsets.US_ASCII));
            return readReply(socket);
        } catch (IOException e) {
            throw new ScannerUnavailableException("ClamAV can't be reached at " + host + ":" + port + ": " + e, e);
        }
    }

    private Socket connect() throws IOException {
        Socket socket = new Socket();
        socket.connect(new InetSocketAddress(host, port), (int) Math.min(timeout.toMillis(), 5_000));
        socket.setSoTimeout((int) timeout.toMillis());
        return socket;
    }

    /** Reads one answer, up to its terminating NUL (or the end of the connection). */
    private static String readReply(Socket socket) throws IOException {
        InputStream in = socket.getInputStream();
        ByteArrayOutputStream reply = new ByteArrayOutputStream();
        for (int b = in.read(); b != -1 && b != 0; b = in.read()) {
            reply.write(b);
            if (reply.size() > 4096) {
                break;
            }
        }
        if (reply.size() == 0) {
            throw new IOException("ClamAV closed the connection without answering");
        }
        return reply.toString(StandardCharsets.US_ASCII).strip();
    }
}
