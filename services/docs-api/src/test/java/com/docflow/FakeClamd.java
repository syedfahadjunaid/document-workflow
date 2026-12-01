package com.docflow;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;

/**
 * A stand-in for ClamAV's daemon in tests: the same TCP protocol (zPING, zVERSION, zINSTREAM), and
 * it "finds" exactly one thing: the EICAR test file, the industry's harmless test string that every
 * virus scanner flags. The real ClamAV (1 GB of signatures, a minute to start) runs in the Compose
 * stack, where the demo uploads the same test file.
 *
 * <p>{@link #goDown()} makes it hang up on every connection, like a ClamAV that isn't there.
 */
public final class FakeClamd implements AutoCloseable {

    /** What the fake reports, like ClamAV does for this file. */
    public static final String SIGNATURE = "Eicar-Test-Signature";

    private final ServerSocket server;
    private final Thread acceptor;
    private volatile boolean down;

    public FakeClamd() throws IOException {
        server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        acceptor = Thread.ofVirtual().start(this::acceptLoop);
    }

    /**
     * The EICAR test file. Decoded at run time on purpose: written out literally in a source file,
     * the developer's own antivirus would (rightly) quarantine the source file.
     */
    public static byte[] eicar() {
        return Base64.getDecoder().decode("WDVPIVAlQEFQWzRcUFpYNTQoUF4pN0NDKTd9JEVJQ0FSLVNUQU5EQVJELUFOVElWSVJVUy1URVNULUZJTEUhJEgrSCo=");
    }

    public int port() {
        return server.getLocalPort();
    }

    public void goDown() {
        down = true;
    }

    public void comeBack() {
        down = false;
    }

    @Override
    public void close() throws IOException {
        server.close();
        acceptor.interrupt();
    }

    private void acceptLoop() {
        while (!server.isClosed()) {
            try {
                Socket socket = server.accept();
                Thread.ofVirtual().start(() -> handle(socket));
            } catch (IOException e) {
                return; // closed
            }
        }
    }

    private void handle(Socket socket) {
        try (socket) {
            if (down) {
                return; // hang up without a word
            }
            DataInputStream in = new DataInputStream(socket.getInputStream());
            OutputStream out = socket.getOutputStream();
            String command = readCommand(in);
            String reply = switch (command) {
                case "zPING" -> "PONG";
                case "zVERSION" -> "ClamAV 1.5.5/0/Fake database for tests";
                case "zINSTREAM" -> containsEicar(readStream(in)) ? "stream: " + SIGNATURE + " FOUND" : "stream: OK";
                default -> "UNKNOWN COMMAND";
            };
            out.write((reply + "\0").getBytes(StandardCharsets.US_ASCII));
            out.flush();
        } catch (IOException e) {
            // the client went away: nothing to do
        }
    }

    private static String readCommand(InputStream in) throws IOException {
        ByteArrayOutputStream command = new ByteArrayOutputStream();
        for (int b = in.read(); b > 0; b = in.read()) {
            command.write(b);
        }
        return command.toString(StandardCharsets.US_ASCII);
    }

    private static byte[] readStream(DataInputStream in) throws IOException {
        ByteArrayOutputStream content = new ByteArrayOutputStream();
        for (int length = in.readInt(); length > 0; length = in.readInt()) {
            content.write(in.readNBytes(length));
        }
        return content.toByteArray();
    }

    private static boolean containsEicar(byte[] content) {
        byte[] eicar = eicar();
        for (int i = 0; i + eicar.length <= content.length; i++) {
            if (Arrays.equals(content, i, i + eicar.length, eicar, 0, eicar.length)) {
                return true;
            }
        }
        return false;
    }
}
