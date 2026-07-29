package com.wxrley.client;

import com.wxrley.config.Config;
import com.wxrley.enums.ConnectionStatus;
import com.wxrley.enums.MessageType;
import com.wxrley.exception.AuthenticationException;
import com.wxrley.model.Message;
import com.wxrley.model.User;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.net.ServerSocket;
import java.net.SocketTimeoutException;
import java.net.Socket;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Testes de integração do {@link Connection} contra servidor TCP falso.
 *
 * O fake server é um {@link ServerSocket} em porta efêmera (port=0) que segue
 * roteiros definidos pelo teste — auth ok, AUTH_ERROR, silent, drop para
 * exercitar reconexão. Permite testar o protocolo sem instanciar {@code Server} real.
 * As duas operações de wire que todo roteiro executa — consumir o handshake e escrever
 * um frame — vêm de {@link FakeServer}, compartilhado com {@link ConnectionReconnectSoakTest}.
 *
 * Porta efêmera por teste → execução paralela segura.
 */
@DisplayName("Connection (integration with fake server)")
class ConnectionIntegrationTest {

    private ServerSocket fakeServer;
    private Thread serverThread;
    private Connection connection;

    @BeforeEach
    void setup() throws Exception {
        fakeServer = new ServerSocket(0);
    }

    @AfterEach
    void teardown() throws Exception {
        if (connection != null) {
            connection.close();
        }
        if (fakeServer != null && !fakeServer.isClosed()) {
            fakeServer.close();
        }
        if (serverThread != null) {
            serverThread.interrupt();
        }
    }

    @Test
    @DisplayName("connects, authenticates and marks isConnected() when server responds correctly")
    @Timeout(value = 3, unit = TimeUnit.SECONDS)
    void connectsSuccessfully() throws Exception {
        startFakeServer((in, out) -> {
            FakeServer.consumeHandshake(in);
            FakeServer.writeMessage(out, "Authenticated.", MessageType.AUTH_SUCCESS);
            FakeServer.writeMessage(out, "You joined the chat as tester", MessageType.SYSTEM);
            Thread.sleep(500);
        });

        connection = new Connection();
        connection.connect("localhost", fakeServer.getLocalPort(), new User("tester"));

        assertTrue(connection.isConnected());
    }

    @Test
    @DisplayName("throws SocketTimeoutException when server does not respond to handshake")
    @Timeout(value = 10, unit = TimeUnit.SECONDS)
    void timeoutWhenServerSilent() throws Exception {
        startFakeServer((in, out) -> {
            // Handshake do ObjectStream OK mas trava antes de responder ao auth.
            Thread.sleep(60_000);
        });

        connection = new Connection();
        long start = System.currentTimeMillis();

        Exception thrown = assertThrows(Exception.class, () ->
                connection.connect("localhost", fakeServer.getLocalPort(), new User("tester"))
        );

        long elapsed = System.currentTimeMillis() - start;

        assertInstanceOf(SocketTimeoutException.class, thrown,
                "Expected SocketTimeoutException, got " + thrown.getClass().getSimpleName());
        assertTrue(elapsed >= Config.CONNECTION_TIMEOUT_MS - 500,
                "Timeout fired earlier than expected: " + elapsed + "ms");
        assertTrue(elapsed <= Config.CONNECTION_TIMEOUT_MS + 2000,
                "Timeout took longer than expected: " + elapsed + "ms");
    }

    @Test
    @DisplayName("throws SocketTimeoutException when server accepts but never writes its OOS header")
    @Timeout(value = 10, unit = TimeUnit.SECONDS)
    @SuppressWarnings("try")
    void timeoutWhenServerNeverWritesHeader() throws Exception {
        // Caso patológico: TCP completo mas peer NUNCA constrói OOS. Pina o setSoTimeout
        // aplicado ANTES do OIS — sem ele o cliente travaria em `new ObjectInputStream`
        // lendo STREAM_HEADER indefinidamente.
        serverThread = Thread.ofVirtual().start(() -> {
            try (Socket s = fakeServer.accept()) {
                Thread.sleep(60_000);
            } catch (Exception ignored) {
            }
        });

        connection = new Connection();
        long start = System.currentTimeMillis();

        Exception thrown = assertThrows(Exception.class, () ->
                connection.connect("localhost", fakeServer.getLocalPort(), new User("tester"))
        );

        long elapsed = System.currentTimeMillis() - start;

        assertInstanceOf(SocketTimeoutException.class, thrown,
                "Expected SocketTimeoutException, got " + thrown.getClass().getSimpleName());
        assertTrue(elapsed <= Config.CONNECTION_TIMEOUT_MS + 2000,
                "Timeout took longer than expected: " + elapsed + "ms");
    }

    @Test
    @DisplayName("non-Message payload at handshake position throws IOException (not ClassCastException) and closes socket")
    @Timeout(value = 5, unit = TimeUnit.SECONDS)
    void rejectsNonMessageHandshakeWithoutLeakingSocket() throws Exception {
        // Defesa de borda no client: WIRE_FILTER barra classes não-whitelisted,
        // mas a whitelist admite User/Boolean E uma String escalar bypassa o
        // filtro via TC_STRING — servidor regredido (ou forjado) poderia enviar
        // um desses na posição de Message no handshake. Este teste envia a String.
        // Sem o instanceof em readAuthResponse, a ClassCastException (RuntimeException)
        // escaparia o try/catch de connectToServer, que cobre só checked exceptions,
        // pulando closeResources — socket leak.
        startFakeServer((in, out) -> {
            FakeServer.consumeHandshake(in);
            out.writeObject("not a message");
            out.flush();
            out.reset();
        });

        connection = new Connection();
        IOException thrown = assertThrows(IOException.class, () ->
                connection.connect("localhost", fakeServer.getLocalPort(), new User("tester")));

        assertTrue(thrown.getMessage() != null && thrown.getMessage().contains("Protocol error"),
                "expected 'Protocol error' diagnostic, got: " + thrown.getMessage());
        assertFalse(connection.isConnected(),
                "connection should be in closed state after handshake protocol error");
    }

    @Test
    @DisplayName("throws AuthenticationException when server responds with AUTH_ERROR")
    @Timeout(value = 3, unit = TimeUnit.SECONDS)
    void authError() throws Exception {
        startFakeServer((in, out) -> {
            FakeServer.consumeHandshake(in);
            FakeServer.writeMessage(out, "The username 'tester' is already in use.", MessageType.AUTH_ERROR);
        });

        connection = new Connection();

        AuthenticationException thrown = assertThrows(AuthenticationException.class, () ->
                connection.connect("localhost", fakeServer.getLocalPort(), new User("tester"))
        );

        assertTrue(thrown.getMessage().contains("already in use"));
    }

    @Test
    @DisplayName("unexpected handshake type (Message that is neither AUTH_SUCCESS nor AUTH_ERROR) throws IOException and closes socket")
    @Timeout(value = 5, unit = TimeUnit.SECONDS)
    void rejectsUnexpectedHandshakeTypeWithoutLeakingSocket() throws Exception {
        // Defesa contra regressão server-side: se o servidor esquecer de enviar
        // AUTH_SUCCESS e mandar um Message de outro tipo (ex.: SYSTEM) no slot de
        // auth, readAuthResponse NÃO pode tratar como sucesso — lança IOException
        // explícito e connectToServer roda closeResources (sem leak de socket).
        startFakeServer((in, out) -> {
            FakeServer.consumeHandshake(in);
            FakeServer.writeMessage(out, "regression: forgot AUTH_SUCCESS", MessageType.SYSTEM);
        });

        connection = new Connection();
        IOException thrown = assertThrows(IOException.class, () ->
                connection.connect("localhost", fakeServer.getLocalPort(), new User("tester")));

        assertTrue(thrown.getMessage() != null
                        && thrown.getMessage().contains("Unexpected handshake response type"),
                "expected 'Unexpected handshake response type' diagnostic, got: " + thrown.getMessage());
        assertFalse(connection.isConnected(),
                "connection should be closed after an unexpected handshake type");
    }

    @Test
    @DisplayName("non-Message welcome payload (after valid AUTH_SUCCESS) throws IOException and closes socket")
    @Timeout(value = 5, unit = TimeUnit.SECONDS)
    void rejectsNonMessageWelcomeWithoutLeakingSocket() throws Exception {
        // readWelcomeOrEmitReconnected (primeira conexão): o welcome deve ser um
        // Message. Servidor regredido/forjado mandando um não-Message (ex.: String)
        // após o AUTH_SUCCESS → IOException 'expected Message in welcome payload',
        // com closeResources liberando o socket — mesmo motivo do instanceof em
        // readAuthResponse (cast direto viraria ClassCastException e leak).
        startFakeServer((in, out) -> {
            FakeServer.consumeHandshake(in);
            FakeServer.writeMessage(out, "Authenticated.", MessageType.AUTH_SUCCESS);
            out.writeObject("not a message");
            out.flush();
            out.reset();
        });

        connection = new Connection();
        IOException thrown = assertThrows(IOException.class, () ->
                connection.connect("localhost", fakeServer.getLocalPort(), new User("tester")));

        assertTrue(thrown.getMessage() != null && thrown.getMessage().contains("welcome payload"),
                "expected 'welcome payload' diagnostic, got: " + thrown.getMessage());
        assertFalse(connection.isConnected(),
                "connection should be closed after a non-Message welcome");
    }

    @Test
    @DisplayName("non-Message payload mid-session is dropped ([WARN]) and the listener survives")
    @Timeout(value = 5, unit = TimeUnit.SECONDS)
    void dropsNonMessagePayloadMidSessionAndSurvives() throws Exception {
        // listenForMessages: após o handshake, um payload não-Message no meio da
        // sessão (servidor regredido/forjado) deve ser DESCARTADO (drop-and-continue),
        // não virar ClassCastException nem matar o listener. A próxima mensagem real
        // deve chegar normalmente — prova que a sessão sobreviveu.
        startFakeServer((in, out) -> {
            FakeServer.consumeHandshake(in);
            FakeServer.writeMessage(out, "Authenticated.", MessageType.AUTH_SUCCESS);
            FakeServer.writeMessage(out, "You joined the chat as tester", MessageType.SYSTEM);
            out.writeObject("junk mid-session");
            out.flush();
            out.reset();
            FakeServer.writeMessage(out, "after junk", MessageType.CHAT);
            Thread.sleep(500);
        });

        BlockingQueue<Message> messages = new LinkedBlockingQueue<>();
        connection = new Connection();
        connection.connect("localhost", fakeServer.getLocalPort(), new User("tester"));
        connection.setCallbacks(messages::offer, s -> {});

        Message welcome = messages.poll(2, TimeUnit.SECONDS);
        assertNotNull(welcome, "welcome should arrive after setCallbacks drain");
        assertEquals("You joined the chat as tester", welcome.content());

        // O "junk" não-Message foi dropado; a próxima entregue é a CHAT real.
        Message afterJunk = messages.poll(2, TimeUnit.SECONDS);
        assertNotNull(afterJunk,
                "listener should survive the non-Message payload and deliver the next real message");
        assertEquals("after junk", afterJunk.content(),
                "the dropped junk must not be delivered; only the real CHAT message should arrive");
    }

    @Test
    @DisplayName("WIRE_FILTER is installed client-side: a non-whitelisted class from the server is rejected (DISCONNECTED), not silently dropped")
    @Timeout(value = 10, unit = TimeUnit.SECONDS)
    void wireFilterRejectsNonWhitelistedClassFromServer() throws Exception {
        // Espelha o lado servidor: o filtro também é instalado em Connection.openSocket.
        // Após o handshake, o servidor envia uma ArrayList (não-whitelisted) — o filtro
        // lança InvalidClassException → IOException → o listener trata como queda, emite
        // DISCONNECTED e tenta reconectar. SEM o filtro, a ArrayList desserializaria e
        // cairia no [WARN] drop-and-continue, sem emitir status nenhum — então o poll
        // devolve null e a asserção falha. É isso que prova que setObjectInputFilter está
        // instalado no cliente (TC_STRING bypassaria o filtro, por isso uma classe e não
        // uma String). O fake server precisa segurar o socket além da janela do poll para
        // que essa dedução se sustente; ver o comentário no sleep abaixo.
        startFakeServer((in, out) -> {
            FakeServer.consumeHandshake(in);
            FakeServer.writeMessage(out, "Authenticated.", MessageType.AUTH_SUCCESS);
            FakeServer.writeMessage(out, "You joined the chat as tester", MessageType.SYSTEM);
            out.writeObject(new java.util.ArrayList<>());
            out.flush();
            out.reset();
            // O sleep precisa exceder a janela do poll da asserção: mantém o socket aberto
            // para que a ÚNICA origem possível de um DISCONNECTED ali seja o filtro. Se o
            // handler retornasse antes, o try-with-resources fecharia o socket e o EOF
            // emitiria o mesmo DISCONNECTED, aprovando o teste com o filtro ausente. O
            // teardown dá interrupt na serverThread, então o minuto nominal não custa
            // tempo de execução.
            Thread.sleep(60_000);
        });

        BlockingQueue<ConnectionStatus> statuses = new LinkedBlockingQueue<>();
        connection = new Connection();
        connection.connect("localhost", fakeServer.getLocalPort(), new User("tester"));
        connection.setCallbacks(m -> {}, statuses::offer);

        ConnectionStatus status = statuses.poll(5, TimeUnit.SECONDS);
        assertEquals(ConnectionStatus.DISCONNECTED, status,
                "filter installed: ArrayList becomes InvalidClassException → DISCONNECTED; "
                        + "without the filter it would be dropped silently, with no status");
    }

    @Test
    @DisplayName("after server drops, emits DISCONNECTED, reconnects, emits RECONNECTED and resumes the listener")
    @Timeout(value = 20, unit = TimeUnit.SECONDS)
    void reconnectAfterServerDrop() throws Exception {
        // 1ª: auth + welcome + close (simula queda). 2ª: auth + SYSTEM "ping"
        // para provar respawn do listener no cliente.
        serverThread = Thread.ofVirtual().start(() -> {
            try {
                try (Socket socket = fakeServer.accept();
                     ObjectOutputStream out = new ObjectOutputStream(socket.getOutputStream());
                     ObjectInputStream in = new ObjectInputStream(socket.getInputStream())) {
                    FakeServer.consumeHandshake(in);
                    FakeServer.writeMessage(out, "Authenticated.", MessageType.AUTH_SUCCESS);
                    FakeServer.writeMessage(out, "You joined the chat as tester", MessageType.SYSTEM);
                    Thread.sleep(500);
                }
                try (Socket socket = fakeServer.accept();
                     ObjectOutputStream out = new ObjectOutputStream(socket.getOutputStream());
                     ObjectInputStream in = new ObjectInputStream(socket.getInputStream())) {
                    FakeServer.consumeHandshake(in);
                    FakeServer.writeMessage(out, "Authenticated.", MessageType.AUTH_SUCCESS);
                    FakeServer.writeMessage(out, "ping after reconnect", MessageType.SYSTEM);
                    Thread.sleep(2000);
                }
            } catch (Exception ignored) {
            }
        });

        BlockingQueue<Message> messages = new LinkedBlockingQueue<>();
        BlockingQueue<ConnectionStatus> statuses = new LinkedBlockingQueue<>();

        connection = new Connection();
        connection.connect("localhost", fakeServer.getLocalPort(), new User("tester"));
        connection.setCallbacks(messages::offer, statuses::offer);

        Message welcome = messages.poll(2, TimeUnit.SECONDS);
        assertNotNull(welcome, "welcome should arrive after setCallbacks drain");

        ConnectionStatus first = statuses.poll(5, TimeUnit.SECONDS);
        assertEquals(ConnectionStatus.DISCONNECTED, first,
                "expected DISCONNECTED after server drops first connection");

        ConnectionStatus second = statuses.poll(
                Config.RECONNECTION_DELAY_MS + 5000, TimeUnit.MILLISECONDS);
        assertEquals(ConnectionStatus.RECONNECTED, second,
                "expected RECONNECTED after reconnect attempt succeeds");

        Message ping = messages.poll(3, TimeUnit.SECONDS);
        assertNotNull(ping, "listener should be respawned and deliver messages after reconnect");
        assertEquals("ping after reconnect", ping.content());
    }

    @Test
    @DisplayName("multiple sequential reconnects each succeed — reconnect serialization holds")
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void multipleReconnectsAllSucceed() throws Exception {
        // Pina a serialização de reconexões pelo reconnectLock: a #2 espera a #1 terminar
        // e então re-checa o estado. Um gate que apenas descartasse a #2 sem esperar
        // deixaria o listener parado quando o spawnado pela #1 já tivesse morrido, e a
        // 2ª iteração não emitiria RECONNECTED.
        final int cycles = 2;
        final AtomicInteger acceptedCount = new AtomicInteger();

        serverThread = Thread.ofVirtual().start(() -> {
            for (int i = 0; i <= cycles; i++) {
                try (Socket socket = fakeServer.accept();
                     ObjectOutputStream out = new ObjectOutputStream(socket.getOutputStream());
                     ObjectInputStream in = new ObjectInputStream(socket.getInputStream())) {
                    acceptedCount.incrementAndGet();
                    FakeServer.consumeHandshake(in);
                    FakeServer.writeMessage(out, "Authenticated.", MessageType.AUTH_SUCCESS);
                    if (i == 0) {
                        FakeServer.writeMessage(out, "welcome", MessageType.SYSTEM);
                    }
                    Thread.sleep(150); // pequena janela para o listener iniciar
                    // close ao sair do try → cliente vê EOF e reconecta
                } catch (Exception ignored) {}
            }
        });

        BlockingQueue<ConnectionStatus> statuses = new LinkedBlockingQueue<>();
        connection = new Connection();
        connection.connect("localhost", fakeServer.getLocalPort(), new User("tester"));
        connection.setCallbacks(m -> {}, statuses::offer);

        // Cada par (DISCONNECTED, RECONNECTED) confirma que o listener não
        // morreu silenciosamente entre reconnects.
        for (int i = 0; i < cycles; i++) {
            ConnectionStatus disc = statuses.poll(
                    Config.RECONNECTION_DELAY_MS + 5000, TimeUnit.MILLISECONDS);
            assertEquals(ConnectionStatus.DISCONNECTED, disc,
                    "cycle " + (i + 1) + ": expected DISCONNECTED after server closed");

            ConnectionStatus rec = statuses.poll(
                    Config.RECONNECTION_DELAY_MS + 5000, TimeUnit.MILLISECONDS);
            assertEquals(ConnectionStatus.RECONNECTED, rec,
                    "cycle " + (i + 1) + ": expected RECONNECTED — listener may be stuck "
                            + "if the reconnectLock wait-and-recheck invariant regressed");
        }

        assertTrue(acceptedCount.get() >= cycles + 1,
                "server should have accepted " + (cycles + 1)
                        + " connections, got " + acceptedCount);
    }

    @Test
    @DisplayName("when reconnect handshake returns AUTH_ERROR, emits DISCONNECTED then FAILED (no RECONNECTED)")
    @Timeout(value = 20, unit = TimeUnit.SECONDS)
    void reconnectFailsWhenServerReturnsAuthErrorOnRetry() throws Exception {
        // Cenário LAN real: durante a queda, outro cliente pegou o nome —
        // reconect recebe AUTH_ERROR, reconnect() captura AuthenticationException
        // e emite FAILED.
        serverThread = Thread.ofVirtual().start(() -> {
            try {
                try (Socket socket = fakeServer.accept();
                     ObjectOutputStream out = new ObjectOutputStream(socket.getOutputStream());
                     ObjectInputStream in = new ObjectInputStream(socket.getInputStream())) {
                    FakeServer.consumeHandshake(in);
                    FakeServer.writeMessage(out, "Authenticated.", MessageType.AUTH_SUCCESS);
                    FakeServer.writeMessage(out, "You joined the chat as tester", MessageType.SYSTEM);
                    Thread.sleep(500);
                }
                try (Socket socket = fakeServer.accept();
                     ObjectOutputStream out = new ObjectOutputStream(socket.getOutputStream());
                     ObjectInputStream in = new ObjectInputStream(socket.getInputStream())) {
                    FakeServer.consumeHandshake(in);
                    FakeServer.writeMessage(out, "The username 'tester' is already in use.", MessageType.AUTH_ERROR);
                }
            } catch (Exception ignored) {
            }
        });

        BlockingQueue<Message> messages = new LinkedBlockingQueue<>();
        BlockingQueue<ConnectionStatus> statuses = new LinkedBlockingQueue<>();

        connection = new Connection();
        connection.connect("localhost", fakeServer.getLocalPort(), new User("tester"));
        connection.setCallbacks(messages::offer, statuses::offer);

        Message welcome = messages.poll(2, TimeUnit.SECONDS);
        assertNotNull(welcome, "welcome should arrive after setCallbacks drain");

        ConnectionStatus first = statuses.poll(5, TimeUnit.SECONDS);
        assertEquals(ConnectionStatus.DISCONNECTED, first,
                "expected DISCONNECTED after server drops first connection");

        ConnectionStatus second = statuses.poll(
                Config.RECONNECTION_DELAY_MS + 5000, TimeUnit.MILLISECONDS);
        assertEquals(ConnectionStatus.FAILED, second,
                "expected FAILED after AuthenticationException on reconnect handshake");

        // Nenhum status adicional — em particular, NÃO deve ter RECONNECTED.
        ConnectionStatus extra = statuses.poll(1, TimeUnit.SECONDS);
        assertNull(extra, "no further status should be emitted after FAILED");
    }

    @Test
    @DisplayName("reconnect emits FAILED after exhausting MAX_RECONNECTION_ATTEMPTS consecutive IOExceptions")
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void reconnectEmitsFailedAfterAttemptsExhausted() throws Exception {
        // Cobre o caminho de EXAUSTÃO do loop de reconexão (distinto do FAILED por
        // AuthenticationException já coberto acima): a 1ª conexão autentica, o
        // servidor cai E fecha o ServerSocket → toda reconexão subsequente falha
        // com ConnectException (IOException), até esgotar MAX_RECONNECTION_ATTEMPTS,
        // quando reconnect() emite exatamente um FAILED e zera shouldReconnect.
        serverThread = Thread.ofVirtual().start(() -> {
            try (Socket socket = fakeServer.accept();
                 ObjectOutputStream out = new ObjectOutputStream(socket.getOutputStream());
                 ObjectInputStream in = new ObjectInputStream(socket.getInputStream())) {
                FakeServer.consumeHandshake(in);
                FakeServer.writeMessage(out, "Authenticated.", MessageType.AUTH_SUCCESS);
                FakeServer.writeMessage(out, "You joined the chat as tester", MessageType.SYSTEM);
                Thread.sleep(300);
            } catch (Exception ignored) {
            }
            // Fecha o listening socket: todo connect() de reconexão falha com ConnectException.
            try { fakeServer.close(); } catch (IOException ignored) {
            }
        });

        BlockingQueue<Message> messages = new LinkedBlockingQueue<>();
        BlockingQueue<ConnectionStatus> statuses = new LinkedBlockingQueue<>();

        connection = new Connection();
        connection.connect("localhost", fakeServer.getLocalPort(), new User("tester"));
        connection.setCallbacks(messages::offer, statuses::offer);

        assertEquals(ConnectionStatus.DISCONNECTED, statuses.poll(5, TimeUnit.SECONDS),
                "expected DISCONNECTED after the server drops the first connection");

        // Orçamento = budget total de retries + margem; poll (nunca sleep fixo).
        long budgetMs = (long) Config.MAX_RECONNECTION_ATTEMPTS * Config.RECONNECTION_DELAY_MS + 5000;
        ConnectionStatus terminal = statuses.poll(budgetMs, TimeUnit.MILLISECONDS);
        assertEquals(ConnectionStatus.FAILED, terminal,
                "expected terminal FAILED after exhausting MAX_RECONNECTION_ATTEMPTS IOException attempts");

        assertNull(statuses.poll(1, TimeUnit.SECONDS),
                "no status after FAILED; in particular RECONNECTED must never appear on exhaustion");
    }

    @Test
    @DisplayName("connect() called twice on the same instance throws IllegalStateException")
    @Timeout(value = 5, unit = TimeUnit.SECONDS)
    void connectTwiceThrowsIllegalState() throws Exception {
        // Single-session é a semântica real (LoginController cria new Connection
        // por login). Sem o guard, um segundo connect abriria sessão paralela
        // e dois listeners competiriam pelo mesmo socket reciclado.
        startFakeServer((in, out) -> {
            FakeServer.consumeHandshake(in);
            FakeServer.writeMessage(out, "Authenticated.", MessageType.AUTH_SUCCESS);
            FakeServer.writeMessage(out, "welcome", MessageType.SYSTEM);
            Thread.sleep(2000);
        });

        connection = new Connection();
        connection.connect("localhost", fakeServer.getLocalPort(), new User("tester"));

        IllegalStateException thrown = assertThrows(IllegalStateException.class,
                () -> connection.connect("localhost", fakeServer.getLocalPort(), new User("tester")));
        assertTrue(thrown.getMessage() != null && thrown.getMessage().contains("single-session"),
                "exception should document the single-session contract; got: " + thrown.getMessage());
    }

    @Test
    @DisplayName("connect() after close() throws IllegalStateException naming the 'closed' state")
    @Timeout(value = 5, unit = TimeUnit.SECONDS)
    void connectAfterCloseThrowsIllegalState() {
        // close() marca closeRequested permanentemente — reusar não é suportado.
        // Mensagem discriminada do path "single-session" (Effective Java Item 75):
        // log do operador precisa identificar QUAL estado disparou o ISE.
        connection = new Connection();
        connection.close();

        IllegalStateException thrown = assertThrows(IllegalStateException.class,
                () -> connection.connect("localhost", 3000, new User("tester")));
        assertTrue(thrown.getMessage() != null && thrown.getMessage().contains("closed"),
                "exception should document the closed state explicitly; got: " + thrown.getMessage());
    }

    @Test
    @DisplayName("setCallbacks(null, ok) throws NPE naming 'onMessage' — delegation to MessageBuffer")
    @Timeout(value = 3, unit = TimeUnit.SECONDS)
    void setCallbacksRejectsNullOnMessage() {
        // Smoke test da delegação Connection → MessageBuffer.setCallbacks.
        // Cobertura completa em MessageBufferTest.
        connection = new Connection();
        NullPointerException npe = assertThrows(NullPointerException.class,
                () -> connection.setCallbacks(null, status -> {}));
        assertTrue(npe.getMessage() != null && npe.getMessage().contains("onMessage"),
                "NPE should name 'onMessage', got: " + npe.getMessage());
    }

    @Test
    @DisplayName("setCallbacks(ok, null) throws NPE naming 'onStatus'")
    @Timeout(value = 3, unit = TimeUnit.SECONDS)
    void setCallbacksRejectsNullOnStatus() {
        connection = new Connection();
        NullPointerException npe = assertThrows(NullPointerException.class,
                () -> connection.setCallbacks(message -> {}, null));
        assertTrue(npe.getMessage() != null && npe.getMessage().contains("onStatus"),
                "NPE should name 'onStatus', got: " + npe.getMessage());
    }

    @Test
    @DisplayName("concurrent send() calls are serialized — all messages reach the server uncorrupted")
    @Timeout(value = 10, unit = TimeUnit.SECONDS)
    void concurrentSendsAreSerialized() throws Exception {
        // Contrato do ioLock em Connection.send: múltiplas virtual threads gravando no
        // mesmo OOS NÃO podem corromper o stream. Ordem entre threads NÃO é asserida —
        // o lock é não-justo e não promete ordem de entrada; ordering FIFO é
        // responsabilidade de ChatController.outbox.
        final int sendCount = 20;
        BlockingQueue<Message> serverReceived = new LinkedBlockingQueue<>();

        startFakeServer((in, out) -> {
            FakeServer.consumeHandshake(in);
            FakeServer.writeMessage(out, "Authenticated.", MessageType.AUTH_SUCCESS);
            FakeServer.writeMessage(out, "You joined the chat as tester", MessageType.SYSTEM);
            try {
                while (true) {
                    Object payload = in.readObject();
                    if (payload instanceof Message m) {
                        serverReceived.offer(m);
                    }
                }
            } catch (Exception ignored) {
            }
        });

        connection = new Connection();
        User user = new User("tester");
        connection.connect("localhost", fakeServer.getLocalPort(), user);
        connection.setCallbacks(m -> {}, s -> {});

        CountDownLatch startGate = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(sendCount);
        AtomicInteger sendErrors = new AtomicInteger();

        for (int i = 0; i < sendCount; i++) {
            final int idx = i;
            Thread.ofVirtual().name("concurrent-sender-" + idx).start(() -> {
                try {
                    startGate.await();
                    connection.send(new Message(user, "msg-" + idx, MessageType.CHAT));
                } catch (Exception e) {
                    sendErrors.incrementAndGet();
                } finally {
                    done.countDown();
                }
            });
        }

        startGate.countDown();
        assertTrue(done.await(5, TimeUnit.SECONDS),
                "all sends should complete within 5s");
        assertEquals(0, sendErrors.get(),
                "no send() call should throw under concurrent access");

        List<String> contents = new ArrayList<>();
        for (int i = 0; i < sendCount; i++) {
            Message m = serverReceived.poll(2, TimeUnit.SECONDS);
            assertNotNull(m, "expected " + sendCount + " messages, server received "
                    + contents.size() + " before timeout");
            contents.add(m.content());
        }

        // Integridade: cada msg-N enviada chegou exatamente uma vez (sem
        // corrupção do stream que duplicaria/fragmentaria payloads).
        for (int i = 0; i < sendCount; i++) {
            assertTrue(contents.contains("msg-" + i),
                    "missing msg-" + i + " in received: " + contents);
        }
    }

    @Test
    @DisplayName("connect() rejects port out of TCP range [1, 65535] with IllegalArgumentException")
    @Timeout(value = 3, unit = TimeUnit.SECONDS)
    void connectRejectsInvalidPort() {
        // Defesa de borda: porta 0 é ephemeral (kernel), >65535 estoura range TCP.
        // Sem este guard, o erro sairia fundo em InetSocketAddress e o
        // LoginController o reportaria como "Network Error" genérico.
        connection = new Connection();
        User user = new User("tester");

        assertThrows(IllegalArgumentException.class,
                () -> connection.connect("localhost", 0, user));
        assertThrows(IllegalArgumentException.class,
                () -> connection.connect("localhost", -1, user));
        assertThrows(IllegalArgumentException.class,
                () -> connection.connect("localhost", 65536, user));
    }

    @Test
    @DisplayName("send(null) throws NullPointerException — Objects.requireNonNull fires before any I/O")
    @Timeout(value = 3, unit = TimeUnit.SECONDS)
    void sendRejectsNullMessage() {
        // Defesa de entrada — NPE antes de checkConnection, não exige conexão.
        connection = new Connection();

        NullPointerException thrown = assertThrows(NullPointerException.class,
                () -> connection.send(null));
        assertTrue(thrown.getMessage() != null && thrown.getMessage().contains("message"),
                "NPE should name the 'message' parameter, got: " + thrown.getMessage());
    }

    @Test
    @DisplayName("send() on a Connection that never called connect() throws IOException with diagnostic")
    @Timeout(value = 3, unit = TimeUnit.SECONDS)
    void sendOnNeverConnectedThrowsIOException() {
        // Connection instanciado sem connect() (ou connect falhou silenciosamente).
        // O guard checkConnection deve produzir IOException — sem ele, writeObject
        // estouraria NPE em stream nulo, matando o caller virtual thread sem feedback.
        connection = new Connection();
        Message message = new Message(new User("alice"), "Anyone there?", MessageType.CHAT);

        IOException thrown = assertThrows(IOException.class, () -> connection.send(message));
        assertTrue(thrown.getMessage() != null && thrown.getMessage().contains("Not connected"),
                "expected diagnostic 'Not connected', got: " + thrown.getMessage());
    }

    @Test
    @DisplayName("close() during slow connect() returns within ms, not after CONNECTION_TIMEOUT_MS")
    @Timeout(value = 5, unit = TimeUnit.SECONDS)
    @SuppressWarnings("try") // o socket aceito é segurado aberto, nunca lido; ver o comentário abaixo
    void closeInterruptsSlowConnect() throws Exception {
        // Pina a dança closeRequested + check pós-publicação em openSocket. Sem ela, um
        // close() que caísse antes de openSocket publicar o socket no campo volátil veria
        // null no snapshot, viraria no-op, e o connect() seguiria bloqueando até
        // CONNECTION_TIMEOUT_MS com o close esperando o lock esse tempo todo.
        //
        // O socket aceito não é referenciado no corpo de propósito: aceitar e NÃO escrever
        // o header do OOS é exatamente o que trava o cliente no handshake, que é a condição
        // deste teste. O try-with-resources só garante o fechamento no fim.
        serverThread = Thread.ofVirtual().start(() -> {
            try (Socket s = fakeServer.accept()) {
                Thread.sleep(60_000);
            } catch (Exception ignored) {}
        });

        connection = new Connection();

        Thread connectThread = Thread.ofVirtual().start(() -> {
            try {
                connection.connect("localhost", fakeServer.getLocalPort(), new User("tester"));
            } catch (Exception ignored) {}
        });

        Thread.sleep(300); // dá tempo do connect entrar no read do STREAM_HEADER

        long start = System.currentTimeMillis();
        connection.close();
        long elapsed = System.currentTimeMillis() - start;

        connectThread.join(2000);

        // Tolerância generosa: 2000ms cobre ruído de scheduling sem mascarar a
        // regressão que este teste pega (um close esperando ~5000ms).
        assertTrue(elapsed < 2000,
                "close() should not wait for CONNECTION_TIMEOUT_MS; took " + elapsed + "ms");
        assertFalse(connection.isConnected(), "connection should be closed");
    }

    @Test
    @DisplayName("send() after close() throws IOException — race-safe shutdown path")
    @Timeout(value = 5, unit = TimeUnit.SECONDS)
    void sendAfterCloseThrowsIOException() throws Exception {
        // ChatController.shutdown (registrado em setStage como onCloseRequest)
        // chama close ao fechar a janela. Se um onSend pendente disparar entre
        // close e destroy da JVM, send deve falhar limpo (IOException) — não NPE
        // em socket/output nulos.
        startFakeServer((in, out) -> {
            FakeServer.consumeHandshake(in);
            FakeServer.writeMessage(out, "Authenticated.", MessageType.AUTH_SUCCESS);
            FakeServer.writeMessage(out, "You joined the chat as alice", MessageType.SYSTEM);
            Thread.sleep(2000);
        });

        connection = new Connection();
        connection.connect("localhost", fakeServer.getLocalPort(), new User("alice"));
        assertTrue(connection.isConnected(), "connection should be active before close()");

        connection.close();
        assertFalse(connection.isConnected(), "connection should be inactive after close()");

        Message message = new Message(new User("alice"), "Anyone still there?", MessageType.CHAT);
        IOException thrown = assertThrows(IOException.class, () -> connection.send(message));
        assertTrue(thrown.getMessage() != null && thrown.getMessage().contains("Not connected"),
                "expected diagnostic 'Not connected', got: " + thrown.getMessage());
    }

    @FunctionalInterface
    private interface ServerHandler {
        void handle(ObjectInputStream in, ObjectOutputStream out) throws Exception;
    }

    /**
     * Sobe o fake server em virtual thread. Aceita uma conexão, configura
     * ObjectStreams na ordem esperada (output primeiro, igual ao real) e
     * delega o roteiro para o handler.
     */
    private void startFakeServer(ServerHandler handler) {
        serverThread = Thread.ofVirtual().start(() -> {
            try (Socket socket = fakeServer.accept();
                 ObjectOutputStream out = new ObjectOutputStream(socket.getOutputStream());
                 ObjectInputStream in = new ObjectInputStream(socket.getInputStream())) {
                handler.handle(in, out);
            } catch (Exception ignored) {
            }
        });
    }
}
