package com.example.websocket.client;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.*;

/**
 * Standalone WebSocket client using Java 17's standard HTTP client API.
 *
 * <p>Unlike the server POC, this class delegates the handshake, masking and
 * frame encoding/decoding to the JDK. It sends one UTF-8 file as a text
 * message, verifies the echoed string and performs a normal close handshake.
 * No JSON parser or third-party WebSocket library is needed.
 */
public final class WebSocketClient {
    // File-size limit in bytes; the response listener also applies a character limit.
    private static final int MAX_MESSAGE = 1024 * 1024;
    private final URI uri;

    /**
     * Stores the endpoint; this constructor does not connect to the network.
     * @param uri WebSocket endpoint
     */
    public WebSocketClient(URI uri) { this.uri = uri; }

    /**
     * Connects, sends a UTF-8 file as text, compares the echo and closes the socket.
     * @param file path to the input file, relative to the working directory if not absolute
     * @return the echoed text, after verifying it matches the original
     * @throws Exception if reading, connecting, sending, waiting or closing fails
     */
    public String sendJsonFile(Path file) throws Exception {
        // Check size before reading the entire demo file into memory.
        if (Files.size(file) > MAX_MESSAGE) throw new IOException("File exceeds 1 MiB limit");
        // WebSockets carry the file contents, not the filename or JSON object structure.
        String json = Files.readString(file, StandardCharsets.UTF_8);
        // These futures bridge asynchronous listener callbacks and the calling thread.
        // echo delivers the complete message; closed delivers the peer close status.
        CompletableFuture<String> echo = new CompletableFuture<>();
        CompletableFuture<Integer> closed = new CompletableFuture<>();
        // The JDK handles the HTTP Upgrade and WebSocket protocol for the client.
        // buildAsync starts the connection and returns a future, not an open socket.
        CompletableFuture<WebSocket> connecting = HttpClient.newHttpClient().newWebSocketBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .buildAsync(uri, new WebSocket.Listener() {
                    // onText can be invoked multiple times for a single logical message.
                    private final StringBuilder text = new StringBuilder();
                    // Called after the opening handshake succeeds.
                    @Override public void onOpen(WebSocket socket) {
                        System.out.println("Connected to " + uri);
                        // Request one incoming listener invocation (receive-side demand).
                        socket.request(1);
                    }
                    // data is a text chunk; last marks the final chunk of the message.
                    @Override public CompletionStage<?> onText(WebSocket socket, CharSequence data, boolean last) {
                        // Bound the accumulated UTF-16 character count in this demo.
                        // This is not an exact UTF-8 byte-size check for the response.
                        if (text.length() + data.length() > MAX_MESSAGE) {
                            echo.completeExceptionally(new IOException("Response too large"));
                            socket.abort();
                            return null;
                        }
                        // Join chunks before completing the future to avoid partial echoes.
                        text.append(data);
                        // Completing the future releases a caller waiting on echo.get().
                        if (last) {
                            echo.complete(text.toString());
                            // Reset the buffer for a possible subsequent message.
                            text.setLength(0);
                        }
                        // Allow another callback. Returning null indicates no pending work.
                        // request(1) counts listener invocations, not whole messages.
                        socket.request(1);
                        return null;
                    }
                    // Record the peer close status. If the echo never arrived, fail its future.
                    // Completing an already completed future has no effect.
                    @Override public CompletionStage<?> onClose(WebSocket socket, int code, String reason) {
                        closed.complete(code);
                        echo.completeExceptionally(new IOException("Closed before echo: " + code));
                        return null;
                    }
                    // Propagate asynchronous failure to whichever result the caller awaits.
                    @Override public void onError(WebSocket socket, Throwable error) {
                        echo.completeExceptionally(error);
                        closed.completeExceptionally(error);
                    }
                });
        // Wait a bounded time for the handshake; the socket is usable after success.
        WebSocket socket;
        try { socket = connecting.get(6, TimeUnit.SECONDS); }
        // If the connection completes after our wait fails, abort that late socket.
        catch (Exception e) { connecting.thenAccept(WebSocket::abort); throw e; }
        try {
            // true marks this as the final part of the outgoing text message.
            // Waiting for the send is not the same as receiving an application response.
            socket.sendText(json, true).get(10, TimeUnit.SECONDS);
            // Wait for onText to assemble and complete the echoed message.
            String received = echo.get(10, TimeUnit.SECONDS);
            // Verify exact text equality (including whitespace), not semantic JSON equality.
            if (!json.equals(received)) throw new IOException("Echo does not match original JSON");
            System.out.println("JSON round trip verified (" + json.getBytes(StandardCharsets.UTF_8).length + " bytes)");
            // Initiate the closing handshake with normal status code 1000.
            // Sending the close frame does not by itself mean the peer has replied.
            socket.sendClose(WebSocket.NORMAL_CLOSURE, "done").get(5, TimeUnit.SECONDS);
            // Wait for onClose to confirm the peer response and verify its status.
            int code = closed.get(5, TimeUnit.SECONDS);
            if (code != WebSocket.NORMAL_CLOSURE) throw new IOException("Unexpected close code: " + code);
            System.out.println("WebSocket closed normally: " + code);
            return received;
        } finally {
            // On error or incomplete shutdown, abort rather than leave the socket open.
            if (!socket.isInputClosed() || !socket.isOutputClosed()) socket.abort();
        }
    }

    /**
     * Demo entry point; command-line arguments override the default local endpoint and file.
     * @param args optional WebSocket URI and input file path
     * @throws Exception if the round trip fails
     */
    public static void main(String[] args) throws Exception {
        URI uri = URI.create(args.length > 0 ? args[0] : "ws://127.0.0.1:18765");
        Path file = Path.of(args.length > 1 ? args[1] : "message.json");
        new WebSocketClient(uri).sendJsonFile(file);
    }
}
