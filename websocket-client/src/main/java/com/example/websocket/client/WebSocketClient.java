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

/** Sends one UTF-8 JSON file as text, verifies echo, and closes. */
public final class WebSocketClient {
    private static final int MAX_MESSAGE = 1024 * 1024;
    private final URI uri;

    public WebSocketClient(URI uri) { this.uri = uri; }

    public String sendJsonFile(Path file) throws Exception {
        if (Files.size(file) > MAX_MESSAGE) throw new IOException("File exceeds 1 MiB limit");
        String json = Files.readString(file, StandardCharsets.UTF_8);
        CompletableFuture<String> echo = new CompletableFuture<>();
        CompletableFuture<Integer> closed = new CompletableFuture<>();
        CompletableFuture<WebSocket> connecting = HttpClient.newHttpClient().newWebSocketBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .buildAsync(uri, new WebSocket.Listener() {
                    private final StringBuilder text = new StringBuilder();
                    @Override public void onOpen(WebSocket socket) {
                        System.out.println("Connected to " + uri);
                        socket.request(1);
                    }
                    @Override public CompletionStage<?> onText(WebSocket socket, CharSequence data, boolean last) {
                        if (text.length() + data.length() > MAX_MESSAGE) {
                            echo.completeExceptionally(new IOException("Response too large"));
                            socket.abort();
                            return null;
                        }
                        text.append(data);
                        if (last) {
                            echo.complete(text.toString());
                            text.setLength(0);
                        }
                        socket.request(1);
                        return null;
                    }
                    @Override public CompletionStage<?> onClose(WebSocket socket, int code, String reason) {
                        closed.complete(code);
                        echo.completeExceptionally(new IOException("Closed before echo: " + code));
                        return null;
                    }
                    @Override public void onError(WebSocket socket, Throwable error) {
                        echo.completeExceptionally(error);
                        closed.completeExceptionally(error);
                    }
                });
        WebSocket socket;
        try { socket = connecting.get(6, TimeUnit.SECONDS); }
        catch (Exception e) { connecting.thenAccept(WebSocket::abort); throw e; }
        try {
            socket.sendText(json, true).get(10, TimeUnit.SECONDS);
            String received = echo.get(10, TimeUnit.SECONDS);
            if (!json.equals(received)) throw new IOException("Echo does not match original JSON");
            System.out.println("JSON round trip verified (" + json.getBytes(StandardCharsets.UTF_8).length + " bytes)");
            socket.sendClose(WebSocket.NORMAL_CLOSURE, "done").get(5, TimeUnit.SECONDS);
            int code = closed.get(5, TimeUnit.SECONDS);
            if (code != WebSocket.NORMAL_CLOSURE) throw new IOException("Unexpected close code: " + code);
            System.out.println("WebSocket closed normally: " + code);
            return received;
        } finally {
            if (!socket.isInputClosed() || !socket.isOutputClosed()) socket.abort();
        }
    }

    public static void main(String[] args) throws Exception {
        URI uri = URI.create(args.length > 0 ? args[0] : "ws://127.0.0.1:18765");
        Path file = Path.of(args.length > 1 ? args[1] : "message.json");
        new WebSocketClient(uri).sendJsonFile(file);
    }
}
