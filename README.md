# WebSocket JSON POC

A standalone technical spike to prove that JSON can be exchanged over WebSockets. 

## Layout

- `websocket-server`: independent Maven JAR; hand-written localhost-only WebSocket server.
- `websocket-client`: independent Maven JAR; standard JDK `java.net.http.WebSocket` client.
- Root `pom.xml`: optional build aggregator, not a parent POM.

In eclipse import via **File > Import > Maven > Existing Maven Projects**, choose this directory, and use a Java 17 JDK. Eclipse generates workspace metadata; it is intentionally not committed.

## Build with Maven

From this directory:

```sh
java -version
mvn -version
mvn clean install
```

Or build each module independently:

```sh
mvn -f websocket-server/pom.xml clean install
mvn -f websocket-client/pom.xml clean install
```

No Maven plugin versions are pinned in these POMs, to avoid requiring an arbitrary newer plugin. Maven still needs its standard lifecycle plugins. If your environment requires specific approved plugin versions, reuse the compiler/plugin versions from a known working build; use Java 17 source and target (and release 17 if supported). Offline mode (`mvn -o clean install`) only works if all needed artifacts are already cached.

## Run in two terminals

Start in the repository root in both terminals.

Terminal 1:

```sh
cd websocket-server
java -cp target/classes com.example.websocket.server.WebSocketServer
```

Terminal 2:

```sh
cd websocket-client
java -cp target/classes com.example.websocket.client.WebSocketClient
```

The server listens on `127.0.0.1:18765`. The client sends `message.json` as UTF-8 WebSocket text. The server writes `received.json`, then echoes the payload. The client verifies the echo and completes the WebSocket close handshake. The server stays running for further sequential tests. Stop it with Ctrl+C.

Compare the original and received files from the repository root:

```sh
diff -u websocket-client/message.json websocket-server/received.json
```

No output means the files match. The last message overwrites the output file.

## Change the port or paths

Server arguments: `[port] [output-file]`.

```sh
java -cp target/classes com.example.websocket.server.WebSocketServer 18766 received.json
```

Client arguments: `[ws-uri] [input-file]`.

```sh
java -cp target/classes com.example.websocket.client.WebSocketClient ws://127.0.0.1:18766 message.json
```

Run the above from the relevant module directories. `ss -ltn` can show existing listeners. Only use ports permitted in your environment.

## Fallback: build without Maven

From the repository root:

```sh
mkdir -p websocket-server/target/classes websocket-client/target/classes
javac --release 17 -d websocket-server/target/classes websocket-server/src/main/java/com/example/websocket/server/WebSocketServer.java
javac --release 17 -d websocket-client/target/classes websocket-client/src/main/java/com/example/websocket/client/WebSocketClient.java
```

Then run as above. This distinguishes Maven plugin availability from Java/API availability.

## Integration with existing application (Phase 2)

The client remains external; the server is embedded as an independent JAR or Maven module (aggregation without inheritance). Example integration with the actual server API:

```java
import com.example.websocket.server.WebSocketServer;

WebSocketServer server = new WebSocketServer(18765, json -> {
    System.out.println("Received JSON: " + json);
    // Forward the message to existing application logic here.
});
server.start(); // throws IOException on bind failure; returns after binding
// Retain the server reference for the host lifecycle.
server.stop();  // when the host shuts down
```

The callback runs on the server worker thread; hand off to the appropriate host thread if required. The standalone `main()` is just a demonstration of this API. The server owns no application-specific data or dependencies. The existing RPM packager must eventually include the JAR; that configuration is outside this POC. Do not embed the POC in a production service without review.

## Scope and limitations

- Loopback only; endpoint path `/`; one client at a time, repeated connections supported.
- UTF-8 text messages only, up to 1 MiB. JSON is transported verbatim; its syntax is not validated. No filename metadata is transmitted.
- Handles upgrade handshake, masked client frames, unmasked server frames, extended lengths, fragmented text, ping/pong and ordinary peer-initiated close. Does not implement the entire RFC, e.g. full close payload validation or extension negotiation.
- No authentication, TLS, origin validation, concurrency, or production-grade denial-of-service protection. Use only synthetic data in a controlled local test. Browser pages can potentially connect to loopback, so don't leave this server running unnecessarily. Server stop closes sockets rather than initiating a graceful WebSocket close; a blocking callback must return on its own.
- No automatic reconnection; client sends one file per connection and waits for echo before closing.
- Verified with `javac --release 17` on OpenJDK 21 and actual localhost round trips (8, 211, and 80,016 bytes, including Unicode), byte comparisons and normal close code 1000. Maven and a Java 17 runtime were unavailable in the test environment; verify `mvn clean install` and runtime execution on the target machine.

## GitHub

Only use synthetic examples and keep employer-specific code/configuration out of this repo. After creating an approved GitHub repository:

```sh
git init
git add .
git commit -m "Prove Java 17 WebSocket JSON round trip"
git branch -M main
# git remote add origin <your repository URL>
# git push -u origin main
```
