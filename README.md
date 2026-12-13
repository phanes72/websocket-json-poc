# WebSocket JSON POC

A standalone technical spike to prove that JSON can be exchanged over WebSockets.

## Quick reference for compatibility testing

- Java 17 JDK; run `java -version` and `mvn -version` to confirm the runtime and Maven JDK.
- Default endpoint: `ws://127.0.0.1:18765/` (loopback only).
- Server program arguments: `18765 received.json`.
- Client program arguments: `ws://127.0.0.1:18765/ message.json`.
- Use the server module directory as the server working directory, and the client module directory as the client working directory.
- Run `mvn clean install` from the repository root; start the server first. For a server-only build, use `mvn -f websocket-server/pom.xml clean install`.
- After editing or rebuilding the server, terminate the old JVM and relaunch it. Maven does not restart running applications.
- If a connection fails, run `ss -ltnp | grep 18765`. A connection refusal usually means no listener or the wrong port. HTTP 404 during the upgrade suggests an incorrect endpoint or missing mapping. HTTP 101 confirms the upgrade only.

### Independent server module in a host application

1. Verify the host's runtime JDK, approved dependencies, and available ports before importing source. For a host using Maven, inspect its dependency tree if the dependency plugin is available:

   ```sh
   mvn dependency:tree -Dincludes='org.eclipse.jetty*:*'
   ```

2. Initially build and run only `websocket-server` independently. Test it locally using Firefox or the Java client, with synthetic data. No client module is needed inside the host.
3. If embedding is approved, add `websocket-server` to the host aggregator's `<modules>` if appropriate. Keep its POM independent (no host `<parent>`). Add the dependency below to the consuming module, not to the aggregator merely to aggregate it.

   ```xml
   <dependency>
       <groupId>com.example.websocket</groupId>
       <artifactId>websocket-server</artifactId>
       <version>1.0-SNAPSHOT</version>
   </dependency>
   ```

4. Use the server's `start()` and `stop()` methods in the host lifecycle; retain the server reference and hand received messages to the host using the callback. The standalone `main()` is for local tests, not a required host entry point.
5. Check the resolved runtime classpath and any RPM packaging rules. Aggregation alone does not put the JAR or its dependencies on the host runtime classpath. Include only the selected implementation; these POCs share Java class names and are alternatives, not modules to load together.
6. Complete security and integration review before deployment; this loopback-only POC lacks TLS, authentication and origin validation. Keep employer-specific details and real data out of the public repository.

The hand-written server has no third-party Java dependencies, but implements only a subset of the WebSocket protocol. It is a feasibility fallback, not a production WebSocket stack.

## Layout

- `websocket-server`: independent Maven JAR; hand-written localhost-only WebSocket server.
- `websocket-client`: independent Maven JAR; standard JDK `java.net.http.WebSocket` client.
- Root `pom.xml`: optional build aggregator, not a parent POM.

In Eclipse import via **File > Import > Maven > Existing Maven Projects**, choose this directory, and use a Java 17 JDK. 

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

## Run in Eclipse

### Import the project

1. Open Eclipse.
2. Select File > Import.
3. Select Maven > Existing Maven Projects.
4. Browse to the repository root.
5. Select all three Maven projects.
6. Click Finish.

Ensure both Java modules use JavaSE-17.

### Server Run Configuration

Select Run > Run Configurations.

Create a new Java Application configuration.

| Setting | Value |
|---|---|
| Name | WebSocket Server |
| Project | websocket-server |
| Main class | com.example.websocket.server.WebSocketServer |
| Program arguments | 18765 received.json |
| VM arguments | None |
| JRE | JavaSE-17 |
| Working directory | websocket-server project directory |

Under the Arguments tab, use the default project working
directory or specify:

`${workspace_loc:websocket-server}`

Under the Common tab, save the configuration as a local file.

Click Apply and then Run.

Expected console output:

```text
Listening on /127.0.0.1:18765
```

Leave the server running.

### Client Run Configuration

Create another Java Application configuration.

| Setting | Value |
|---|---|
| Name | WebSocket Client |
| Project | websocket-client |
| Main class | com.example.websocket.client.WebSocketClient |
| Program arguments | ws://127.0.0.1:18765 message.json |
| VM arguments | None |
| JRE | JavaSE-17 |
| Working directory | websocket-client project directory |

Under the Arguments tab, use the default project working
directory or specify:

`${workspace_loc:websocket-client}`

Under the Common tab, save the configuration as a local file.

Click Apply and then Run.

Expected console output:

```text
Connected to ws://127.0.0.1:18765
JSON round trip verified (172 bytes)
WebSocket closed normally: 1000
```

The number of bytes depends on the contents of message.json.

Refresh the websocket-server project (F5) to see the
generated received.json file.

### Running and Debugging

Always launch the server before launching the client.

The server remains running after the client disconnects,
allowing additional sequential client executions.

Use the Console selection dropdown to switch between the
server and client consoles.

Use Debug Configurations to launch either application
with the debugger attached.

Stop the server using the red Terminate button in the
Eclipse Console.

If the server reports "Address already in use", check
whether another server instance is already running.

The generated received.json file, Maven build artifacts,
and Eclipse metadata are excluded from Git.

## Test with a Web Browser

The Java WebSocket server can also communicate with a
browser using its native JavaScript WebSocket API.

No additional libraries, browser extensions, or changes
to the Java server are required.

### Start the server

Start the WebSocket server from Eclipse or the terminal.

Expected server output:

```text
Listening on /127.0.0.1:18765
```

Do not start the Java client while testing with a browser.

### Open Firefox Developer Tools

1. Open Firefox.
2. In FF open a tab and type `about:blank`.
3. Press F12 to open Developer Tools. (If that doesn't work try Ctrl+Shift+I or Ctrl+Shift+K) (You can also try the hamburger -> More tools -> Web Developer Tools)
4. Select the Console tab.

If Firefox prevents pasting into the console, manually
type the following JavaScript commands.

### Establish a WebSocket connection

```javascript
var socket = new WebSocket("ws://127.0.0.1:18765");
```

Register a callback to display incoming messages:

```javascript
socket.onmessage = e => console.log(e.data);
```

Verify the connection state:

```javascript
socket.readyState
```

Possible connection states:

- `0` - CONNECTING
- `1` - OPEN
- `2` - CLOSING
- `3` - CLOSED

Wait until the connection state returns `1` before
sending a message.

Create only one WebSocket connection at a time.

### Send JSON to the server

```javascript
socket.send('{"message":"Hello from Firefox!"}');
```

Expected response in the browser console:

```json
{"message":"Hello from Firefox!"}
```

The server echoes the JSON and writes its contents
to `received.json`.

Refresh the websocket-server project in Eclipse (F5)
and open received.json to verify the contents.

### Close the connection

```javascript
socket.close(1000);
```

The server supports one client at a time. Close the
browser connection before connecting another client.

If the connection is closed or becomes unresponsive,
refresh the browser page and establish a new connection.

### Verification with FF

Successfully demonstrated:

- Native browser WebSocket connectivity.
- Browser-to-Java JSON transmission.
- Java-to-browser JSON transmission.
- Server-side JSON file creation.
- Interoperability between Java and JavaScript.
- Zero third-party dependencies.
- No modifications to the Java server.

This demonstrates interoperability between independent
WebSocket implementations using the standard protocol.

## Test with curl

Start the WebSocket server and ensure no other client
is connected.

Check whether curl supports WebSockets:

```sh
curl --version
```

Look for `ws` and `wss` in the supported protocols.

Establish a WebSocket connection:

```sh
curl -v -N --max-time 5 ws://127.0.0.1:18765/
```

A successful WebSocket handshake will look like this:

```text
< HTTP/1.1 101 Switching Protocols
< Upgrade: websocket
< Connection: Upgrade
< Sec-WebSocket-Accept: ...

* [WS] Received 101, switch to WebSocket
```

A timeout after receiving the HTTP 101 response is
expected because the command is limited to five seconds.

Successfully verified using curl 8.14.1.

This test verifies WebSocket connectivity and the
HTTP Upgrade handshake. It does not verify JSON
message transmission.

## Integration with existing application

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


## Verification status

Local Java 17 proof-of-concept testing completed on 2026-12-11.

| Check | Result |
|---|---|
| Root `mvn clean install` | Passed |
| Server startup on loopback | Passed |
| JDK client connection and JSON echo verification | Passed |
| Normal client close (1000) | Passed |
| Firefox JSON round trip | Passed |
| curl HTTP 101 upgrade (handshake only) | Passed |
| Host integration, workplace dependencies and packaging | Not yet verified |
| TLS, authentication and production security | Not implemented / not verified |

These are manual local test results, not automated regression tests. Repeat the build and the server/client tests in the approved target environment. Use `diff -u websocket-client/message.json websocket-server/received.json` from the repository root after a Java client test to check the output file. The file is overwritten by subsequent messages. Stop the server after testing.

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
