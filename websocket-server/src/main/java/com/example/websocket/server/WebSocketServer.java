package com.example.websocket.server;

import java.io.*;
import java.net.*;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import java.util.function.Consumer;

/** Loopback-only, single-client-at-a-time WebSocket text-message POC. */
public final class WebSocketServer implements AutoCloseable {
    private static final String GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";
    private static final int MAX_MESSAGE = 1024 * 1024;
    private final InetSocketAddress address;
    private final Consumer<String> messageHandler;
    private ServerSocket listener;
    private Socket activeSocket;
    private Thread worker;
    private volatile boolean running;

    public WebSocketServer(int port, Consumer<String> messageHandler) {
        this(new InetSocketAddress("127.0.0.1", port), messageHandler);
    }

    public WebSocketServer(InetSocketAddress address, Consumer<String> messageHandler) {
        if (address.getAddress() == null || !address.getAddress().isLoopbackAddress()) {
            throw new IllegalArgumentException("This POC only accepts loopback addresses");
        }
        this.address = address;
        this.messageHandler = Objects.requireNonNull(messageHandler);
    }

    /** Binds synchronously; accepts connections on a background thread. */
    public synchronized void start() throws IOException {
        if (worker != null && worker.isAlive()) throw new IllegalStateException("Already started");
        ServerSocket server = new ServerSocket();
        try {
            server.bind(address);
        } catch (IOException e) {
            server.close();
            throw e;
        }
        listener = server;
        running = true;
        worker = new Thread(() -> acceptLoop(server), "websocket-server");
        worker.start();
        System.out.println("Listening on " + server.getLocalSocketAddress());
    }

    private void acceptLoop(ServerSocket server) {
        try {
            while (running) {
                try (Socket socket = server.accept()) {
                    synchronized (this) {
                        if (!running) break;
                        activeSocket = socket;
                    }
                    try {
                        socket.setSoTimeout(10_000);
                        handleConnection(socket);
                    } catch (IOException e) {
                        if (running) System.err.println("Connection ended: " + e.getMessage());
                    } finally {
                        synchronized (this) { activeSocket = null; }
                    }
                }
            }
        } catch (IOException e) {
            if (running) System.err.println("Accept failed: " + e.getMessage());
        } finally {
            running = false;
            closeQuietly(server);
        }
    }

    private void handleConnection(Socket socket) throws IOException {
        DataInputStream in = new DataInputStream(new BufferedInputStream(socket.getInputStream()));
        OutputStream out = new BufferedOutputStream(socket.getOutputStream());
        if (!handshake(in, out)) return;
        System.out.println("WebSocket connected");
        socket.setSoTimeout(0);
        ByteArrayOutputStream message = new ByteArrayOutputStream();
        boolean fragmented = false;
        try {
            while (running) {
                int first = in.read();
                if (first == -1) return;
                int second = in.readUnsignedByte();
                boolean fin = (first & 0x80) != 0;
                int opcode = first & 0x0f;
                boolean control = (opcode & 8) != 0;
                if ((first & 0x70) != 0 || (second & 0x80) == 0 ||
                        (opcode != 0 && opcode != 1 && opcode != 2 && opcode != 8 && opcode != 9 && opcode != 10)) {
                    sendClose(out, 1002); return;
                }
                long length = second & 0x7f;
                if (control && (!fin || length > 125)) { sendClose(out, 1002); return; }
                if (length == 126) {
                    length = in.readUnsignedShort();
                    if (length < 126) { sendClose(out, 1002); return; }
                } else if (length == 127) {
                    length = in.readLong();
                    if (length < 65536) { sendClose(out, 1002); return; }
                }
                if (length > MAX_MESSAGE || (!control && message.size() + length > MAX_MESSAGE)) {
                    sendClose(out, 1009); return;
                }
                byte[] mask = readExactly(in, 4);
                byte[] payload = readExactly(in, (int) length);
                for (int i = 0; i < payload.length; i++) payload[i] ^= mask[i % 4];
                switch (opcode) {
                    case 8 -> {
                        if (payload.length == 1) sendClose(out, 1002);
                        else sendFrame(out, 8, payload);
                        return;
                    }
                    case 9 -> { sendFrame(out, 10, payload); continue; }
                    case 10 -> { continue; }
                    case 2 -> { sendClose(out, 1003); return; }
                    case 1 -> {
                        if (fragmented) { sendClose(out, 1002); return; }
                        message.reset();
                    }
                    case 0 -> {
                        if (!fragmented) { sendClose(out, 1002); return; }
                    }
                    default -> throw new AssertionError();
                }
                message.writeBytes(payload);
                fragmented = !fin;
                if (fin) {
                    byte[] bytes = message.toByteArray();
                    String json;
                    try {
                        json = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
                    } catch (java.nio.charset.CharacterCodingException e) {
                        sendClose(out, 1007); return;
                    }
                    try {
                        messageHandler.accept(json);
                    } catch (RuntimeException e) {
                        System.err.println("Message handler failed: " + e);
                        sendClose(out, 1011); return;
                    }
                    sendFrame(out, 1, bytes); // Echo only after handler succeeds.
                    message.reset();
                }
            }
        } finally {
            System.out.println("WebSocket disconnected");
        }
    }

    private boolean handshake(InputStream in, OutputStream out) throws IOException {
        // Read exactly through CRLF CRLF; do not consume the first WebSocket frame.
        ByteArrayOutputStream header = new ByteArrayOutputStream();
        int tail = 0;
        while (header.size() < 8192) {
            int b = in.read();
            if (b < 0) return false;
            header.write(b);
            tail = (tail << 8) | b;
            if (tail == 0x0d0a0d0a) break;
        }
        if (tail != 0x0d0a0d0a) return reject(out);
        String[] lines = header.toString(StandardCharsets.US_ASCII).split("\r\n");
        if (lines.length == 0 || !lines[0].matches("GET / HTTP/1\\.1")) return reject(out);
        Map<String, String> headers = new HashMap<>();
        for (int i = 1; i < lines.length; i++) {
            int colon = lines[i].indexOf(':');
            if (colon <= 0) return reject(out);
            headers.merge(lines[i].substring(0, colon).trim().toLowerCase(Locale.ROOT),
                    lines[i].substring(colon + 1).trim(), (a, b) -> a + "," + b);
        }
        String key = headers.get("sec-websocket-key");
        if (key == null || !headers.containsKey("host") ||
                !hasToken(headers.get("upgrade"), "websocket") ||
                !hasToken(headers.get("connection"), "upgrade") ||
                !"13".equals(headers.get("sec-websocket-version"))) return reject(out);
        try {
            if (Base64.getDecoder().decode(key).length != 16) return reject(out);
        } catch (IllegalArgumentException e) { return reject(out); }
        // This demo is intentionally local and unauthenticated. Browser origins are not vetted.
        String accept;
        try {
            accept = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-1")
                    .digest((key + GUID).getBytes(StandardCharsets.US_ASCII)));
        } catch (NoSuchAlgorithmException e) { throw new IOException(e); }
        out.write(("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\n" +
                "Connection: Upgrade\r\nSec-WebSocket-Accept: " + accept + "\r\n\r\n")
                .getBytes(StandardCharsets.US_ASCII));
        out.flush();
        return true;
    }

    private static boolean hasToken(String value, String token) {
        if (value == null) return false;
        for (String part : value.split(",")) if (token.equalsIgnoreCase(part.trim())) return true;
        return false;
    }

    private static boolean reject(OutputStream out) throws IOException {
        out.write("HTTP/1.1 400 Bad Request\r\nConnection: close\r\nContent-Length: 0\r\n\r\n"
                .getBytes(StandardCharsets.US_ASCII));
        out.flush();
        return false;
    }

    private static byte[] readExactly(DataInputStream in, int length) throws IOException {
        byte[] result = new byte[length];
        in.readFully(result);
        return result;
    }

    /** Server-to-client frames are unmasked, as required by RFC 6455. */
    private static void sendFrame(OutputStream out, int opcode, byte[] payload) throws IOException {
        DataOutputStream data = new DataOutputStream(out);
        data.writeByte(0x80 | opcode);
        if (payload.length < 126) data.writeByte(payload.length);
        else if (payload.length <= 65535) {
            data.writeByte(126);
            data.writeShort(payload.length);
        } else {
            data.writeByte(127);
            data.writeLong(payload.length);
        }
        data.write(payload);
        data.flush();
    }

    private static void sendClose(OutputStream out, int code) throws IOException {
        sendFrame(out, 8, new byte[]{(byte) (code >>> 8), (byte) code});
    }

    private static void closeQuietly(Closeable resource) {
        if (resource != null) try { resource.close(); } catch (IOException ignored) { }
    }

    /** Releases sockets and stops accepting; an in-flight handler must return on its own. */
    public void stop() {
        Thread thread;
        synchronized (this) {
            running = false;
            closeQuietly(listener);
            closeQuietly(activeSocket);
            thread = worker;
        }
        if (thread != null && thread != Thread.currentThread()) {
            try { thread.join(2000); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        }
    }

    @Override public void close() { stop(); }

    public static void main(String[] args) throws IOException {
        int port = args.length > 0 ? Integer.parseInt(args[0]) : 18765;
        Path output = Path.of(args.length > 1 ? args[1] : "received.json");
        WebSocketServer server = new WebSocketServer(port, json -> {
            try {
                Files.writeString(output, json, StandardCharsets.UTF_8);
                System.out.println("Saved JSON to " + output.toAbsolutePath());
            } catch (IOException e) { throw new UncheckedIOException(e); }
        });
        server.start();
        Runtime.getRuntime().addShutdownHook(new Thread(server::stop));
    }
}
