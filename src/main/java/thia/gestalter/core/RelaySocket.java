package thia.gestalter.core;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.util.*;

/**
 * A minimal RFC 6455 WebSocket client for the Olymp relay: one connection, text and binary
 * messages, ping/pong and close. The platform supplies the (TLS) socket.
 */
public final class RelaySocket implements Closeable {
    private static final int MAX_MESSAGE = 16 << 20;
    /** The relay pings every 30 seconds; silence beyond this means the connection is gone. */
    private static final int IDLE_MS = 75000;

    @FunctionalInterface
    public interface Connector {
        Socket open(String host, int port, boolean secure) throws IOException;
    }

    public interface Listener {
        void text(String message) throws Exception;
        void binary(byte[] message) throws Exception;
        /** Called once when the connection ends, with the close code (1006 if none was received). */
        void closed(int code);
    }

    private final Socket socket;
    private final InputStream in;
    private final OutputStream out;
    private final SecureRandom random = new SecureRandom();
    private volatile boolean closing;

    private RelaySocket(Socket socket, InputStream in) throws IOException {
        this.socket = socket;
        this.in = in;
        this.out = new BufferedOutputStream(socket.getOutputStream());
    }

    /** Opens the connection and completes the handshake. Call {@link #listen} to start receiving. */
    public static RelaySocket connect(Connector connector, String url) throws IOException {
        URI uri = URI.create(url);
        boolean secure = "wss".equals(uri.getScheme());
        int port = uri.getPort() == -1 ? secure ? 443 : 80 : uri.getPort();
        Socket socket = connector.open(uri.getHost(), port, secure);
        try {
            socket.setSoTimeout(IDLE_MS);
            byte[] nonce = new byte[16];
            new SecureRandom().nextBytes(nonce);
            String key = Base64.getEncoder().encodeToString(nonce);
            String host = uri.getHost() + (uri.getPort() == -1 ? "" : ":" + uri.getPort());
            OutputStream raw = socket.getOutputStream();
            raw.write(("GET " + uri.getRawPath() + " HTTP/1.1\r\nHost: " + host
                    + "\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Key: " + key
                    + "\r\nSec-WebSocket-Version: 13\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            raw.flush();
            InputStream in = new BufferedInputStream(socket.getInputStream());
            String status = line(in);
            if (!status.matches("HTTP/1\\.1 101( .*)?")) throw new IOException("Olymp relay refused: " + status);
            String accept = null;
            for (String header = line(in); !header.isEmpty(); header = line(in)) {
                int colon = header.indexOf(':');
                if (colon > 0 && header.substring(0, colon).trim().equalsIgnoreCase("Sec-WebSocket-Accept"))
                    accept = header.substring(colon + 1).trim();
            }
            MessageDigest sha1 = MessageDigest.getInstance("SHA-1");
            String expected = Base64.getEncoder().encodeToString(sha1.digest(
                    (key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").getBytes(StandardCharsets.US_ASCII)));
            if (!expected.equals(accept)) throw new IOException("Invalid Olymp relay handshake.");
            return new RelaySocket(socket, in);
        } catch (IOException | RuntimeException error) {
            socket.close();
            throw error;
        } catch (NoSuchAlgorithmException error) {
            socket.close();
            throw new IOException(error);
        }
    }

    private static String line(InputStream in) throws IOException {
        StringBuilder text = new StringBuilder();
        for (int c = in.read(); c != '\n'; c = in.read()) {
            if (c == -1) throw new EOFException("Olymp relay closed during the handshake.");
            if (c != '\r') text.append((char) c);
            if (text.length() > 8192) throw new IOException("Oversized Olymp relay header.");
        }
        return text.toString();
    }

    /** Receives on a daemon thread until the connection ends. */
    public void listen(Listener listener) {
        Thread reader = new Thread(() -> listener.closed(receive(listener)), "olymp-relay");
        reader.setDaemon(true);
        reader.start();
    }

    private int receive(Listener listener) {
        ByteArrayOutputStream message = new ByteArrayOutputStream();
        int type = -1;
        try {
            while (true) {
                int first = in.read();
                int second = in.read();
                if (first == -1 || second == -1) return 1006;
                boolean fin = (first & 0x80) != 0;
                int opcode = first & 0x0f;
                long length = second & 0x7f;
                if (length == 126) length = (next() << 8) | next();
                else if (length == 127) {
                    length = 0;
                    for (int i = 0; i < 8; i++) length = (length << 8) | next();
                }
                if ((second & 0x80) != 0 || length > MAX_MESSAGE) return 1002;
                byte[] payload = new byte[(int) length];
                new DataInputStream(in).readFully(payload);
                if (opcode == 8) {
                    int code = payload.length >= 2 ? ((payload[0] & 255) << 8) | (payload[1] & 255) : 1005;
                    if (!closing) close(1000);
                    return code;
                }
                if (opcode == 9) {
                    send(10, payload);
                    continue;
                }
                if (opcode == 10) continue;
                if (opcode == 1 || opcode == 2) {
                    type = opcode;
                    message.reset();
                } else if (opcode != 0 || type == -1) return 1002;
                if (message.size() + payload.length > MAX_MESSAGE) return 1009;
                message.write(payload);
                if (!fin) continue;
                byte[] complete = message.toByteArray();
                message.reset();
                if (type == 1) listener.text(new String(complete, StandardCharsets.UTF_8));
                else listener.binary(complete);
                type = -1;
            }
        } catch (Exception error) {
            return 1006;
        } finally {
            try { socket.close(); } catch (IOException ignored) { /* already gone */ }
        }
    }

    private long next() throws IOException {
        int value = in.read();
        if (value == -1) throw new EOFException();
        return value;
    }

    public void sendText(String text) throws IOException {
        send(1, text.getBytes(StandardCharsets.UTF_8));
    }

    public void sendBinary(byte[] data) throws IOException {
        send(2, data);
    }

    private synchronized void send(int opcode, byte[] payload) throws IOException {
        out.write(0x80 | opcode);
        if (payload.length < 126) out.write(0x80 | payload.length);
        else if (payload.length < 65536) {
            out.write(0x80 | 126);
            out.write(payload.length >>> 8);
            out.write(payload.length);
        } else {
            out.write(0x80 | 127);
            for (int shift = 56; shift >= 0; shift -= 8) out.write((int) ((long) payload.length >>> shift));
        }
        byte[] mask = new byte[4];
        random.nextBytes(mask);
        out.write(mask);
        byte[] masked = new byte[payload.length];
        for (int i = 0; i < payload.length; i++) masked[i] = (byte) (payload[i] ^ mask[i & 3]);
        out.write(masked);
        out.flush();
    }

    private void close(int code) {
        closing = true;
        try {
            send(8, new byte[]{(byte) (code >>> 8), (byte) code});
        } catch (IOException ignored) { /* the connection is already gone */ }
    }

    @Override public void close() {
        if (!closing) close(1000);
        try { socket.close(); } catch (IOException ignored) { /* already closed */ }
    }
}
