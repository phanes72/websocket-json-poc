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

/**
 * A dependency-free WebSocket server for controlled localhost experiments.
 *
 * <p>Java 17 provides TCP sockets but no standard WebSocket server API.
 * This class implements the relevant portions of RFC 6455 on top of TCP:
 * HTTP Upgrade, frame decoding, masking, fragmented text, ping/pong and close.
 * JSON is treated as UTF-8 text; it is not parsed or validated here.
 *
 * <p>The worker handles one connection at a time. Application-specific work
 * is supplied as a message callback. This is not a production-ready server:
 * there is no TLS, authentication, origin validation or full RFC compliance.
 */
public final class WebSocketServer implements AutoCloseable {
    // Fixed RFC 6455 handshake constant; not a secret or encryption key.
    private static final String GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";
    // Bound incoming payload allocations and accumulated message size to 1 MiB.
    private static final int MAX_MESSAGE = 1024 * 1024;
    private final InetSocketAddress address;
    // Deliver completed messages without depending on the consuming application.
    // This callback executes on the server worker thread.
    private final Consumer<String> messageHandler;
    // The listening socket accepts connections; activeSocket represents one client.
    // Lifecycle access to these references is coordinated with synchronized blocks.
    private ServerSocket listener;
    private Socket activeSocket;
    private Thread worker;
    // Volatile makes changes to the stop flag visible to the worker thread.
    private volatile boolean running;

    /**
     * Creates a server bound to the IPv4 loopback interface (127.0.0.1).
     * @param port local TCP port to listen on
     * @param messageHandler callback for complete UTF-8 messages
     */
    public WebSocketServer(int port, Consumer<String> messageHandler) {
        this(new InetSocketAddress("127.0.0.1", port), messageHandler);
    }

    /**
     * Creates a server with an explicit loopback address and callback.
     * No socket is opened until start() is called.
     * @param address resolved loopback address and port
     * @param messageHandler non-null consumer of complete messages
     * @throws IllegalArgumentException if the address is not resolved loopback
     */
    public WebSocketServer(InetSocketAddress address, Consumer<String> messageHandler) {
        if (address.getAddress() == null || !address.getAddress().isLoopbackAddress()) {
            throw new IllegalArgumentException("This POC only accepts loopback addresses");
        }
        this.address = address;
        this.messageHandler = Objects.requireNonNull(messageHandler);
    }

    /**
     * Binds synchronously and starts a background worker for client connections.
     * @throws IOException if the listening socket cannot be created or bound
     * @throws IllegalStateException if the worker is already running
     */
    public synchronized void start() throws IOException {
        // Serialize lifecycle startup and prevent a second live worker.
        if (worker != null && worker.isAlive()) throw new IllegalStateException("Already started");
        // An unbound socket becomes a TCP listener only after bind succeeds.
        ServerSocket server = new ServerSocket();
        try {
            // Bind on the calling thread so the caller sees errors such as a busy port.
            server.bind(address);
        } catch (IOException e) {
            server.close();
            throw e;
        }
        listener = server;
        running = true;
        // accept() blocks, so perform connection handling on a dedicated thread.
        // This non-daemon worker also keeps the standalone JVM alive.
        worker = new Thread(() -> acceptLoop(server), "websocket-server");
        worker.start();
        System.out.println("Listening on " + server.getLocalSocketAddress());
    }

    /**
     * Accepts and handles sequential client connections until stopped.
     * The try-with-resources closes each accepted socket when its session ends.
     * Closing the listener during stop() releases a blocked accept() call.
     */
    private void acceptLoop(ServerSocket server) {
        try {
            while (running) {
                // Wait for TCP connectivity. A WebSocket handshake has not happened yet.
                try (Socket socket = server.accept()) {
                    synchronized (this) {
                        // Check again in case stop() ran just as accept() returned.
                        if (!running) break;
                        activeSocket = socket;
                    }
                    try {
                        // Limit each blocking read during the HTTP handshake to 10 seconds.
                        // This is not an overall deadline for the entire handshake.
                        socket.setSoTimeout(10_000);
                        handleConnection(socket);
                    } catch (IOException e) {
                        if (running) System.err.println("Connection ended: " + e.getMessage());
                    } finally {
                        // The session is finished; stop() no longer needs this reference.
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

    /**
     * Upgrades an accepted TCP connection and processes WebSocket frames.
     * Control frames are handled separately from application text messages.
     * Complete text messages are passed to the callback and echoed on success.
     * @param socket the already accepted TCP connection
     * @throws IOException if network input or output fails
     */
    private void handleConnection(Socket socket) throws IOException {
        // Use buffered byte streams, not a character reader: frames contain binary
        // headers and masking keys even when their application payload is text.
        DataInputStream in = new DataInputStream(new BufferedInputStream(socket.getInputStream()));
        OutputStream out = new BufferedOutputStream(socket.getOutputStream());
        // Use the same streams after the HTTP Upgrade so buffered frame bytes survive.
        if (!handshake(in, out)) return;
        System.out.println("WebSocket connected");
        // After the handshake, allow the connection to wait indefinitely for messages.
        // stop() can still unblock the read by closing the active socket.
        socket.setSoTimeout(0);
        // A message may span several frames. Accumulate bytes before UTF-8 decoding.
        ByteArrayOutputStream message = new ByteArrayOutputStream();
        boolean fragmented = false;
        try {
            while (running) {
                // Each frame starts with two bytes. read() returns -1 on end of stream.
                int first = in.read();
                if (first == -1) return;
                int second = in.readUnsignedByte();
                // RFC 6455 frame header (first two bytes):
                //   byte 1: FIN | RSV1 RSV2 RSV3 | opcode (4 bits)
                //   byte 2: MASK | payload length (7 bits)
                // 0x80 = 10000000, 0x70 = 01110000, 0x0f = 00001111.
                // Bitwise AND isolates the requested fields without altering the bytes.
                // FIN indicates the last frame of a message; opcode identifies its type.
                boolean fin = (first & 0x80) != 0;
                int opcode = first & 0x0f;
                // Opcodes 8, 9 and 10 identify close, ping and pong control frames.
                boolean control = (opcode & 8) != 0;
                // No extensions are negotiated, so RSV bits must be zero.
                // Client frames must be masked and use a recognized opcode.
                // Close code 1002 means protocol error.
                if ((first & 0x70) != 0 || (second & 0x80) == 0 ||
                        (opcode != 0 && opcode != 1 && opcode != 2 && opcode != 8 && opcode != 9 && opcode != 10)) {
                    sendClose(out, 1002); return;
                }
                // The low seven bits encode either a short length or an extended-length marker.
                // Control frames cannot be fragmented and may carry at most 125 bytes.
                long length = second & 0x7f;
                if (control && (!fin || length > 125)) { sendClose(out, 1002); return; }
                // 126 signals a following unsigned 16-bit length; 127 signals 64 bits.
                // Reject non-minimal encodings and invalid negative 64-bit lengths.
                if (length == 126) {
                    length = in.readUnsignedShort();
                    if (length < 126) { sendClose(out, 1002); return; }
                } else if (length == 127) {
                    length = in.readLong();
                    if (length < 65536) { sendClose(out, 1002); return; }
                }
                // Limit both individual frames and the accumulated fragmented message.
                // Close code 1009 means the message is too big.
                if (length > MAX_MESSAGE || (!control && message.size() + length > MAX_MESSAGE)) {
                    sendClose(out, 1009); return;
                }
                // Client masking uses a four-byte key. Read the key and full payload
                // even if TCP delivers them in several separate reads.
                byte[] mask = readExactly(in, 4);
                byte[] payload = readExactly(in, (int) length);
                // XOR reverses the client mask, repeating the key every four bytes.
                // Masking is a protocol requirement, not encryption or authentication.
                for (int i = 0; i < payload.length; i++) payload[i] ^= mask[i % 4];
                // Dispatch by opcode. Control frames may arrive between text fragments
                // and must not change the accumulated application message.
                switch (opcode) {
                    // Close: echo the peer payload and end the session (partial validation).
                    case 8 -> {
                        if (payload.length == 1) sendClose(out, 1002);
                        else sendFrame(out, 8, payload);
                        return;
                    }
                    // Ping: reply with a pong carrying the same payload. Pong: ignore.
                    case 9 -> { sendFrame(out, 10, payload); continue; }
                    case 10 -> { continue; }
                    // Binary is not supported by this text-only POC (close code 1003).
                    case 2 -> { sendClose(out, 1003); return; }
                    // Text: start a new message only if no fragmented message is active.
                    case 1 -> {
                        if (fragmented) { sendClose(out, 1002); return; }
                        message.reset();
                    }
                    // Continuation: valid only after an unfinished text message.
                    case 0 -> {
                        if (!fragmented) { sendClose(out, 1002); return; }
                    }
                    default -> throw new AssertionError();
                }
                // Append data frames only. FIN determines whether more fragments follow.
                message.writeBytes(payload);
                fragmented = !fin;
                if (fin) {
                    // Decode only once the message is complete: a multi-byte UTF-8
                    // character may span frame boundaries.
                    byte[] bytes = message.toByteArray();
                    String json;
                    try {
                        // The decoder reports malformed input rather than replacing it.
                        // Close code 1007 indicates invalid message payload data.
                        json = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
                    } catch (java.nio.charset.CharacterCodingException e) {
                        sendClose(out, 1007); return;
                    }
                    try {
                        // Hand the message to application logic on this worker thread.
                        // The standalone handler writes a file; another handler may not.
                        messageHandler.accept(json);
                    } catch (RuntimeException e) {
                        // A handler failure is an internal server error (1011); do not echo.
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

    /**
     * Processes a minimal HTTP/1.1 WebSocket Upgrade request (RFC 6455 section 4).
     * @return true after sending HTTP 101, false on EOF or rejected request
     * @throws IOException if the request cannot be read or response written
     */
    private boolean handshake(InputStream in, OutputStream out) throws IOException {
        // Read exactly through CRLF CRLF; do not consume the first WebSocket frame.
        ByteArrayOutputStream header = new ByteArrayOutputStream();
        // Keep the last four bytes in a rolling integer to detect CR LF CR LF.
        // The 8 KiB cap bounds header storage; it is not a complete HTTP parser.
        int tail = 0;
        while (header.size() < 8192) {
            int b = in.read();
            if (b < 0) return false;
            header.write(b);
            tail = (tail << 8) | b;
            if (tail == 0x0d0a0d0a) break;
        }
        // 0x0d0a0d0a is CRLF CRLF, the blank line ending HTTP headers.
        if (tail != 0x0d0a0d0a) return reject(out);
        String[] lines = header.toString(StandardCharsets.US_ASCII).split("\r\n");
        // This POC supports only GET / over HTTP/1.1.
        if (lines.length == 0 || !lines[0].matches("GET / HTTP/1\\.1")) return reject(out);
        // HTTP header names are case-insensitive; combine repeated fields with commas.
        Map<String, String> headers = new HashMap<>();
        for (int i = 1; i < lines.length; i++) {
            int colon = lines[i].indexOf(':');
            if (colon <= 0) return reject(out);
            headers.merge(lines[i].substring(0, colon).trim().toLowerCase(Locale.ROOT),
                    lines[i].substring(colon + 1).trim(), (a, b) -> a + "," + b);
        }
        // Require the essential Upgrade fields and WebSocket version 13.
        String key = headers.get("sec-websocket-key");
        if (key == null || !headers.containsKey("host") ||
                !hasToken(headers.get("upgrade"), "websocket") ||
                !hasToken(headers.get("connection"), "upgrade") ||
                !"13".equals(headers.get("sec-websocket-version"))) return reject(out);
        try {
            // RFC 6455 requires the client key to decode to a 16-byte nonce.
            if (Base64.getDecoder().decode(key).length != 16) return reject(out);
        } catch (IllegalArgumentException e) { return reject(out); }
        // This demo is intentionally local and unauthenticated. Browser origins are not vetted.
        // Compute Base64(SHA-1(client key text + RFC GUID)). The client verifies
        // this response as part of the handshake. SHA-1 here is mandated by the
        // protocol; it does not authenticate the client or encrypt the connection.
        String accept;
        try {
            accept = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-1")
                    .digest((key + GUID).getBytes(StandardCharsets.US_ASCII)));
        } catch (NoSuchAlgorithmException e) { throw new IOException(e); }
        // HTTP 101 completes the Upgrade. Flush so the client can proceed to framing.
        out.write(("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\n" +
                "Connection: Upgrade\r\nSec-WebSocket-Accept: " + accept + "\r\n\r\n")
                .getBytes(StandardCharsets.US_ASCII));
        out.flush();
        return true;
    }

    /** Checks comma-separated HTTP header tokens without regard to case. */
    private static boolean hasToken(String value, String token) {
        if (value == null) return false;
        for (String part : value.split(",")) if (token.equalsIgnoreCase(part.trim())) return true;
        return false;
    }

    /** Rejects an invalid handshake with HTTP 400 and signals the caller to close. */
    private static boolean reject(OutputStream out) throws IOException {
        out.write("HTTP/1.1 400 Bad Request\r\nConnection: close\r\nContent-Length: 0\r\n\r\n"
                .getBytes(StandardCharsets.US_ASCII));
        out.flush();
        return false;
    }

    /** Reads all requested bytes or throws on premature EOF; TCP has no frame boundaries. */
    private static byte[] readExactly(DataInputStream in, int length) throws IOException {
        byte[] result = new byte[length];
        in.readFully(result);
        return result;
    }

    /** Server-to-client frames are unmasked, as required by RFC 6455. */
    private static void sendFrame(OutputStream out, int opcode, byte[] payload) throws IOException {
        // DataOutputStream writes multi-byte integers in network byte order (big-endian).
        DataOutputStream data = new DataOutputStream(out);
        // Set FIN and preserve the opcode. Server frames do not set the MASK bit.
        // Each outgoing message/control frame is sent as a single final frame.
        data.writeByte(0x80 | opcode);
        // Encode the payload length using the shortest permitted representation.
        if (payload.length < 126) data.writeByte(payload.length);
        else if (payload.length <= 65535) {
            data.writeByte(126);
            data.writeShort(payload.length);
        } else {
            data.writeByte(127);
            data.writeLong(payload.length);
        }
        // Append payload bytes and flush the buffered stream to the peer.
        data.write(payload);
        data.flush();
    }

    /**
     * Sends a close frame containing a two-byte status code in network byte order.
     * Unsigned shift extracts the high byte; narrowing to byte keeps the low byte.
     */
    private static void sendClose(OutputStream out, int code) throws IOException {
        sendFrame(out, 8, new byte[]{(byte) (code >>> 8), (byte) code});
    }

    /** Best-effort cleanup; an absent resource or close failure does not stop cleanup. */
    private static void closeQuietly(Closeable resource) {
        if (resource != null) try { resource.close(); } catch (IOException ignored) { }
    }

    /** Releases sockets and stops accepting; an in-flight handler must return on its own. */
    public void stop() {
        // Close both sockets to release blocking accept() and read() operations.
        Thread thread;
        synchronized (this) {
            running = false;
            closeQuietly(listener);
            closeQuietly(activeSocket);
            thread = worker;
        }
        // Join outside the synchronized block so the worker can finish its own cleanup.
        // Avoid joining the current thread; wait at most two seconds for the worker.
        if (thread != null && thread != Thread.currentThread()) {
            try { thread.join(2000); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        }
    }

    // AutoCloseable lets a consuming application use try-with-resources if appropriate.
    @Override public void close() { stop(); }

    /**
     * Standalone demo entry point. Supplies configuration and a file-writing callback.
     * The reusable server itself does not need to know about files or a host application.
     * @param args optional port and output file path
     * @throws IOException if the server cannot start
     */
    public static void main(String[] args) throws IOException {
        int port = args.length > 0 ? Integer.parseInt(args[0]) : 18765;
        Path output = Path.of(args.length > 1 ? args[1] : "received.json");
        // This lambda is the demo Consumer<String>. The last received message
        // replaces the output file; an I/O failure is propagated to the frame handler.
        WebSocketServer server = new WebSocketServer(port, json -> {
            try {
                Files.writeString(output, json, StandardCharsets.UTF_8);
                System.out.println("Saved JSON to " + output.toAbsolutePath());
            } catch (IOException e) { throw new UncheckedIOException(e); }
        });
        server.start();
        // Request socket cleanup on normal JVM shutdown (for example, Ctrl+C).
        // A forcibly killed process is not guaranteed to run shutdown hooks.
        Runtime.getRuntime().addShutdownHook(new Thread(server::stop));
    }
}
