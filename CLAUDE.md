# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## Commands

Requires **JDK 25** (virtual threads + `maven.compiler.release=25`; `maven-enforcer-plugin` fails the build otherwise). No Maven wrapper — use a system `mvn`.

```bash
mvn javafx:run -P server   # launch the server window (then click Start to bind port 3000)
mvn javafx:run             # launch a client (the `client` profile is activeByDefault; -P client is equivalent)
mvn test                   # run the full test suite (JUnit Jupiter); the TestFX suites need a display
xvfb-run -a mvn test       # same, on a machine without a display (what CI runs)
mvn test -Dtest=UserTest                                      # single test class
mvn test -Dtest='ConnectionIntegrationTest#methodA+methodB'  # specific methods
mvn -B verify              # tests + core coverage gate (see below)
mvn -B package -DskipTests # build target/chat-socket.jar
```

Server and client are **two separate apps in one Maven module**, selected by profile. Each profile only swaps the `javafx-maven-plugin` `mainClass` (`ServerLauncher` vs `ClientLauncher`). Run them in separate terminals. Default port is `3000` (`Config.SERVER_PORT`).

Tests bind **ephemeral ports** (`new ServerSocket(0)`, then `getLocalPort()`), so the suite is parallel-safe and needs no running server. CI (`.github/workflows/tests.yaml`) runs `xvfb-run -a mvn -B test` on JDK 25, then a **separate** coverage-gate step (`mvn -B jacoco:check@check-core-coverage`).

Each side has **one shared fake peer**: `FakeClient` for the server suites, `FakeServer` for the client suites. Both hand-roll the framing instead of calling `IoUtils.writeFramed`, so a regression in the production helper can't hide behind a fake that inherited it. Extend them rather than copying — a per-suite copy is exactly how the two ends drift apart.

### Coverage gate
JaCoCo always writes `target/site/jacoco` on the `test` phase. The gate (`verify` phase) enforces **LINE ≥ 0.80 / BRANCH ≥ 0.70** on the *core only* — the pom excludes the JavaFX layer not exercised by the tests (`*FXMain`, `LoginController`, `ServerController`, `AlertUtils`) and the launchers. `MessageCell` and `ChatController` *are* covered (via TestFX) and so are inside the gate. Don't "fix" a coverage failure by widening the excludes — add the missing core test.

## Architecture

A LAN/educational TCP chat: a JavaFX **server** app (start/stop toggle + live log) and a JavaFX **client** app, exchanging Java-serialized `Message`/`User` objects over raw sockets. Concurrency is built entirely on **virtual threads (Project Loom)** — there are no thread pools.

### JavaFX app bootstrap (both apps)
`Launcher` (plain `main`, does *not* extend `Application`) → `FXMain extends Application` → FXML + `Controller`. The non-`Application` launcher is deliberate: it lets the IDE run the app without `--module-path`/`--add-modules` flags, and it is the entrypoint that `jpackage` and the `javafx-maven-plugin` point at, one per app (`ClientLauncher`/`ServerLauncher`); the jar manifest names the client one, and the jar does not run on its own — JavaFX comes from `target/lib`. Both `FXMain` classes wire `onCloseRequest` before `System.exit(0)`, but the client cleanup is split. `ServerFXMain` stops all clients (`controller.stopServer()`). `ClientFXMain` only exits — on the login screen no `Connection` exists yet, so the client's `Connection.close()` is wired later by `ChatController.setStage`, whose own `onCloseRequest` (→ `shutdown()`) replaces the `ClientFXMain` handler once the chat screen loads.

### Wire protocol (read `ClientHandler` + `Connection` together)
The handshake is a fixed object sequence — both ends must stay in lockstep:
1. Client → server: `User`, then `Boolean isReconnection`.
2. Server → client: a `Message` of type `AUTH_SUCCESS` or `AUTH_ERROR`.
3. On **first** connection only, server → client: a welcome `Message`. Reconnections skip the welcome and the client emits `RECONNECTED` locally instead.

After the handshake the socket timeout is set to `0` (blocking reads with no deadline); `socket.close()` is the cancellation channel. During the handshake, `Config.CONNECTION_TIMEOUT_MS` (5s) guards every read so a half-open peer can't hang a thread forever — note `setSoTimeout` is applied *before* constructing `ObjectInputStream`, whose constructor blocks reading the stream header.

### Server is authoritative
`ClientHandler.listenForMessages` ignores the `sender` and `type` fields off the wire and always re-broadcasts `new Message(this.user, content, CHAT)`. This blocks impersonation and protocol injection (a client cannot forge `SYSTEM`/`AUTH_*` or claim another user). It also drops **blank** and **oversized** (`> Config.MAX_MESSAGE_LENGTH`) content with `[REJECTED]` — an application-level *eligibility* check that runs **after** deserialization, not a pre-allocation barrier. `User.validate` runs server-side regardless of client-side checks. These guarantees are pinned by `ClientHandlerSecurityTest` — keep it green when touching the listener.

### Concurrency model
- **One virtual thread per accepted client** (`ClientHandler`), plus a **dedicated sender thread per client** that drains a per-client `outbox` (`BlockingQueue`, capacity `Config.OUTBOX_CAPACITY=100`). Sends are async so a slow client never blocks broadcast to others; a full outbox **drops** the message (logged `[DROP]`), it does not block. Handshake responses are written *synchronously* (before the sender thread exists), so a client never times out waiting on a queued AUTH reply.
- The client mirrors this: `ChatController` enqueues to its own `outbox` drained by a single sender thread, so outgoing messages keep FIFO order (`Connection.send` takes a non-fair monitor, which promises no arrival order); a full client outbox surfaces a `SYSTEM` feedback line instead of dropping silently. A send that fails *after* the dequeue is a definitive loss — nothing re-queues it — so the sender thread emits **one feedback line per lost message, naming it**. Don't coalesce those lines: it would trade visible noise for silent data loss.
- **All JavaFX mutation happens on the FX thread**, always via `Platform.runLater` from the network threads. The FX thread never blocks on I/O — login connects on a `login-connect` virtual thread, the client listens on a `chat-listener` virtual thread.
- Server log lines flow through a `Consumer<String>` callback that the controller wraps in `Platform.runLater`, so `Server`/`ClientHandler` stay UI-agnostic.

### Client connection lifecycle (`Connection`)
A `Connection` is **single-session**: `connect()` may be called once per instance (re-login creates a new instance; a second `connect()` or use-after-`close()` throws `IllegalStateException`). Automatic reconnection is internal (`connectToServer`/`reconnect`, up to `MAX_RECONNECTION_ATTEMPTS=10` every `RECONNECTION_DELAY_MS=3000`) and spawns a fresh listener on success. State is published via `ConnectionStatus` (`DISCONNECTED`/`RECONNECTED`/`FAILED`) which `ChatController` turns into UI changes (disabling input during reconnection). Two private monitors guard the instance, always acquired in this order: `reconnectLock` (serializes `reconnect`, held across the retry `sleep`) then `ioLock` (mutual exclusion over socket/streams — `send`, `connectToServer`, `closeResources`). Both are held *across blocking socket I/O*, which costs no carrier: on JDK 25 a virtual thread blocked inside a monitor unmounts from its carrier (JEP 491). `close()` still closes the socket *outside* both locks to unblock a thread parked in `connect()`/`readObject()` — unmounting avoids burning a carrier, it does not shorten the wait for the lock itself.

### MessageBuffer (the "callbacks not ready yet" problem)
`Connection` finishes its handshake (and may receive the welcome message or a `DISCONNECTED`) *before* `LoginController.loadChatScreen` registers callbacks. `MessageBuffer` buffers messages and the latest status until `setCallbacks` runs, then drains them — **status before messages** (so the UI disables input on a dropped session before rendering any backlog). Don't deliver socket events directly to controllers; go through the buffer.

### Server session map & reconnection identity
`Server` keeps a `ConcurrentHashMap<username, ClientHandler>` with a **"last-wins-on-reconnection"** policy implemented atomically via `compute`: an occupied slot is evicted (silently) only when the new client sets `isReconnection=true`, otherwise the name is rejected as in-use. A bounded `recentlyDisconnected` set (`RECENT_DISCONNECT_CAP=1024`) is the anti-spoof guard for the `"X reconnected."` broadcast — it only fires for a real prior session (eviction occurred *or* the name was recently here), so a forged `isReconnection=true` from a never-seen client cannot announce a fake reconnection (it joins silently — no welcome, no "joined", no "reconnected").

## Conventions

- **Framed writes are always `writeObject + flush + reset()`**, via the shared `IoUtils.writeFramed(output, obj)`. The `reset()` is mandatory: without it `ObjectOutputStream` re-sends cached references for already-serialized `User`/`Message` objects and the peer sees stale data. Both ends call the same helper (`Connection.send`/`sendHandshake`, `ClientHandler.processSendQueue`/`writeHandshakeResponse`) so the invariant can't drift — route new write paths through it. The helper does not synchronize; `ObjectOutputStream` isn't thread-safe, and mutual exclusion belongs to the caller — the client writes under `Connection.ioLock`, the server relies on confinement (only the sender thread writes after the handshake, and the handshake itself runs before that thread exists).
- **`ObjectInputStream` is locked down with `Config.WIRE_FILTER`** (a whitelist ending in `!*`, plus `maxarray=0` / `maxdepth=10`) applied immediately after construction, on both ends, as a deserialization-gadget defense. Any new type that must cross the wire has to be added to this filter. Scalar `String` bypasses the class filter via `TC_STRING`, so content size is bounded at the app layer (`MAX_MESSAGE_LENGTH`), not here.
- **Defense-in-depth validation.** `Message`/`User` are records whose canonical constructors reject null/blank/oversized fields — JEP 359 invokes them during deserialization, so forged payloads fail before reaching app logic. Validation is layered: canonical constructor → server-authoritative check → client UI (`User.validate`, `IpValidator`).
- **Every deserialized payload is `instanceof`-checked before cast**, and read sites catch `IllegalArgumentException`/`NullPointerException` from canonical constructors. Both ends prefer *drop-and-continue* (or clean `IOException`) over letting a `ClassCastException`/runtime exception escape and silently kill a virtual thread (which would leak it / skip reconnection or cleanup). Match this when adding read paths.
- **Cross-thread fields are `volatile`** with the reasoning documented inline; thread-start uses the `unstarted() + start()` pattern where a reference must be published to a volatile field before the thread runs (so a concurrent disconnect can interrupt it). Read the Javadoc before changing a `volatile` or a lock boundary — most guard a specific documented race. All locking is `synchronized` on a **dedicated private monitor** (`Connection.ioLock`/`reconnectLock`, `Server.nameLocks`) or on `this` where the object is the lock (`Server.start`/`stop`, `MessageBuffer`); a virtual thread blocked inside a monitor unmounts from its carrier (JEP 491), so a critical section may hold blocking I/O. Keep new critical sections on a private monitor rather than exposing one.
- `Config` is the home for nearly all tunables (port, timeouts, capacities, retry counts, window title, wire filter). Reference its constants; don't inline literals. Two deliberate exceptions: `Server.RECENT_DISCONNECT_CAP`, package-private in `Server` as a test seam (`ServerLifecycleIntegrationTest` pins the prune bound), and the stylesheet path, private to `SceneUtils.applyTheme` — the single place that resolves it for all three scenes.
- **`com.wxrley.server` keeps its collaboration package-private.** Public on `Server`/`ClientHandler` is only what creates them and what the UI drives: the constructors, `start`/`stop`/`isRunning`, and `run()` by `Runnable` contract. The mediator protocol between the two — `addClient`, `broadcast`, `broadcastExcept`, `sendMessage`, `forceDisconnect` — is package-private on purpose. Don't widen it to reach something from outside the package.
- **Language split:** all user-facing strings and log output are **English**; internal Javadoc and comments are **Brazilian Portuguese** and unusually detailed (they explain *why*, especially for concurrency invariants). New code is expected to match that documentation depth.

## Scope (by design)
LAN / educational only: **no TLS** (plain-text wire), **no real authentication** (username uniqueness is the only check; `isReconnection` is trust-based), **no persistence** (history lives only during a session), **no connection cap**. Don't add features that assume otherwise without revisiting these boundaries.
