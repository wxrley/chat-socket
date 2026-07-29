package com.wxrley.server;

import com.wxrley.config.Config;
import com.wxrley.enums.MessageType;
import com.wxrley.model.Message;
import com.wxrley.model.User;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Testes do lifecycle do {@link Server}:
 * política "última-vence-com-isReconnection" em {@link Server#addClient},
 * broadcast "X reconnected." vs "X left." na eviction, {@link Server#stop()}
 * fechando todas as sessões ativas.
 */
@DisplayName("Server lifecycle (eviction & shutdown)")
class ServerLifecycleIntegrationTest {

    private Server server;
    private int port;
    private CopyOnWriteArrayList<String> logBuffer;

    @BeforeEach
    void setup() throws Exception {
        logBuffer = new CopyOnWriteArrayList<>();
        try (ServerSocket probe = new ServerSocket(0)) {
            this.port = probe.getLocalPort();
        }
        server = new Server(port, logBuffer::add);
        server.start();
        assertTrue(server.isRunning(), "server failed to start");
    }

    @AfterEach
    void teardown() {
        if (server != null) server.stop();
    }

    @Test
    @DisplayName("reconnection with same name and isReconnection=true evicts old session")
    @Timeout(value = 10, unit = TimeUnit.SECONDS)
    void reconnectionEvictsOldSession() throws Exception {
        // aliceOld em try-with-resources: uma falha na asserção do AUTH_SUCCESS
        // não pode pular o close e vazar um socket conectado pelo resto do run. (F16)
        try (FakeClient aliceOld = FakeClient.connect(port, "alice", false)) {
            aliceOld.drainQuietly();

            // Nova sessão com mesmo nome + isReconnection=true → server evicta a antiga.
            try (FakeClient aliceNew = FakeClient.connect(port, "alice", true)) {
                Message authResp = aliceNew.readMessage();
                assertEquals(MessageType.AUTH_SUCCESS, authResp.type(),
                        "reconnection must succeed; got: " + authResp.content());

                // Sessão antiga: socket FECHADO (não apenas expirado) pela eviction.
                // assertThrows largo + exclusão explícita de SocketTimeoutException —
                // um timeout (socket ainda aberto) não pode passar como "fechado". (F16)
                IOException thrown = assertThrows(IOException.class, aliceOld::readMessage,
                        "evicted session should have its socket closed");
                assertFalse(thrown instanceof SocketTimeoutException,
                        "eviction must CLOSE the socket (EOF/reset), not let it time out; got: " + thrown);
            }
        }
    }

    @Test
    @DisplayName("reconnection eviction broadcasts 'X reconnected.' to other clients")
    @Timeout(value = 10, unit = TimeUnit.SECONDS)
    void reconnectionBroadcastsReconnectedMessage() throws Exception {
        try (FakeClient observer = FakeClient.connect(port, "observer", false);
             FakeClient aliceOld = FakeClient.connect(port, "alice", false)) {

            observer.drainQuietly();
            aliceOld.drainQuietly();

            try (FakeClient aliceNew = FakeClient.connect(port, "alice", true)) {
                aliceNew.drainQuietly();

                // drainAllReceived (não findLastReceived): a asserção NEGATIVA "não
                // difunde 'left'" precisa varrer TODOS os frames — uma eviction regredida
                // que emitisse 'left' E 'reconnected' (nessa ordem) passaria verde se só
                // a ÚLTIMA fosse inspecionada (o 'left' anterior escaparia).
                List<Message> received = drainAllReceived(observer);
                assertTrue(received.stream().anyMatch(m -> m.content().contains("reconnected")),
                        "observer should see 'reconnected', got: " + received);
                assertFalse(received.stream().anyMatch(m -> m.content().contains("left")),
                        "reconnection eviction must NOT broadcast 'left' (scans all frames, not just the last)");
            }
        }
    }

    @Test
    @DisplayName("duplicate name without isReconnection — old session is kept, new is rejected")
    @Timeout(value = 5, unit = TimeUnit.SECONDS)
    void duplicateWithoutReconnectionKeepsOld() throws Exception {
        try (FakeClient aliceOld = FakeClient.connect(port, "alice", false)) {
            aliceOld.drainQuietly();

            try (FakeClient aliceNew = FakeClient.connect(port, "alice", false)) {
                Message authResp = aliceNew.readMessage();
                assertEquals(MessageType.AUTH_ERROR, authResp.type());
                assertTrue(authResp.content().contains("already in use"));
            }

            // aliceOld continua viva — marker confirma.
            aliceOld.send(new Message(new User("alice"), "still here", MessageType.CHAT));
            Message echo = aliceOld.readMessage();
            assertEquals(MessageType.CHAT, echo.type());
            assertEquals("still here", echo.content());
        }
    }

    @Test
    @DisplayName("server.start() with a busy port leaves isRunning() false and logs [ERROR]")
    @Timeout(value = 5, unit = TimeUnit.SECONDS)
    void startFailsWhenPortBusy() throws Exception {
        // Porta efêmera dedicada — evita TIME_WAIT do server.stop interferir.
        try (ServerSocket blocker = new ServerSocket(0)) {
            int busyPort = blocker.getLocalPort();

            Server secondServer = new Server(busyPort, logBuffer::add);
            secondServer.start();

            assertFalse(secondServer.isRunning(),
                    "Server.start should NOT mark running when bind fails");

            boolean errorLogged = logBuffer.stream()
                    .anyMatch(l -> l.contains("[ERROR]") && l.contains("Failed to start"));
            assertTrue(errorLogged,
                    "Server should log [ERROR] Failed to start; logs=" + logBuffer);
        }
    }

    @Test
    @DisplayName("server.stop() closes all connected client sockets")
    @Timeout(value = 5, unit = TimeUnit.SECONDS)
    void stopClosesAllClients() throws Exception {
        try (FakeClient alice = FakeClient.connect(port, "alice", false);
             FakeClient bob = FakeClient.connect(port, "bob", false)) {

            alice.drainQuietly();
            bob.drainQuietly();

            server.stop();
            assertFalse(server.isRunning());

            assertThrows(IOException.class, alice::readMessage);
            assertThrows(IOException.class, bob::readMessage);
        }
    }

    @Test
    @DisplayName("start() is idempotent — second call while running is a silent no-op")
    @Timeout(value = 5, unit = TimeUnit.SECONDS)
    void startIsIdempotent() {
        // Early-return em `if (running.get()) return;` protege duplo-click do
        // toggle UI. Regressão (remover o early-return) faria rebind, lançaria
        // BindException e derrubaria o estado saudável.
        int logCountBefore = logBuffer.size();

        server.start();
        server.start();

        assertTrue(server.isRunning(), "server should remain running after duplicate start()");

        long startedLogs = logBuffer.stream()
                .filter(l -> l.contains("[SERVER] Started"))
                .count();
        assertEquals(1, startedLogs,
                "duplicate start() must NOT emit a second [SERVER] Started log; logs=" + logBuffer);
        boolean anyError = logBuffer.subList(logCountBefore, logBuffer.size()).stream()
                .anyMatch(l -> l.contains("[ERROR]"));
        assertFalse(anyError, "no [ERROR] should be logged on duplicate start()");
    }

    @Test
    @DisplayName("back-to-back stop()/start() rebinds the port and keeps accepting clients")
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void restartCyclesRebindWithoutAddressInUse() throws Exception {
        // ServerSocket.close() não libera o descritor enquanto a accept thread está dentro
        // de accept(), então stop() espera essa thread terminar (mecanismo documentado em
        // Server.awaitAcceptTermination). Sem essa espera o bind falha com "Address already
        // in use" em poucos ciclos.
        //
        // O intervalo entre stop() e start() precisa ser ZERO — é ele que expõe a janela;
        // qualquer sleep aqui mascara justamente o defeito que este teste existe para pegar.
        for (int cycle = 1; cycle <= 5; cycle++) {
            server.stop();
            assertFalse(server.isRunning(), "server should be stopped on cycle " + cycle);

            server.start();
            assertTrue(server.isRunning(),
                    "restart must rebind the port on cycle " + cycle + "; logs=" + logBuffer);

            // A porta não só religou como volta a servir o protocolo inteiro.
            try (FakeClient alice = FakeClient.connect(port, "alice", false)) {
                Message authResp = alice.readMessage();
                assertEquals(MessageType.AUTH_SUCCESS, authResp.type(),
                        "restarted server must authenticate on cycle " + cycle
                                + "; got: " + authResp.content());
                alice.drainQuietly();
            }
        }

        boolean startError = logBuffer.stream()
                .anyMatch(l -> l.contains("[ERROR]") && l.contains("Failed to start"));
        assertFalse(startError, "no bind failure should be logged across restarts; logs=" + logBuffer);

        // Um accept loop órfão (regressão da guarda !listeningSocket.isClosed() em
        // Server.acceptLoop) apareceria como spin de erro no back-off de 200ms; a
        // margem cobre o suficiente para ele se manifestar.
        Thread.sleep(500);
        boolean acceptError = logBuffer.stream()
                .anyMatch(l -> l.contains("[ERROR]") && l.contains("Failed to accept"));
        assertFalse(acceptError,
                "restart must not leave an orphan accept loop logging errors; logs=" + logBuffer);
    }

    @Test
    @DisplayName("stop() is idempotent — second call after shutdown is a silent no-op")
    @Timeout(value = 5, unit = TimeUnit.SECONDS)
    void stopIsIdempotent() {
        // CAS em running.compareAndSet protege contra duplo-stop. Regressão
        // (trocar CAS por if-then-set) dispararia snapshot+clear+forceDisconnect
        // em loop sobre estado já zerado.
        server.stop();
        assertFalse(server.isRunning(), "server should be stopped after first stop()");

        int logsAfterFirstStop = logBuffer.size();

        server.stop();

        assertEquals(logsAfterFirstStop, logBuffer.size(),
                "duplicate stop() must NOT emit additional logs; new logs=" +
                        logBuffer.subList(logsAfterFirstStop, logBuffer.size()));
    }

    @Test
    @DisplayName("first connect broadcasts 'X joined.' to others and sends welcome to self")
    @Timeout(value = 5, unit = TimeUnit.SECONDS)
    void firstConnectBroadcastsJoinAndWelcome() throws Exception {
        // Happy path crítico: Bob conecta com Alice já online.
        // Bob recebe "You joined..." (SYSTEM self-targeted).
        // Alice recebe "bob joined." (SYSTEM broadcast aos outros).
        // Bob NÃO recebe "bob joined." (broadcastExcept exclui o próprio).
        try (FakeClient alice = FakeClient.connect(port, "alice", false)) {
            alice.drainQuietly();

            try (FakeClient bob = FakeClient.connect(port, "bob", false)) {
                Message authResp = bob.readMessage();
                assertEquals(MessageType.AUTH_SUCCESS, authResp.type());

                Message welcome = bob.readMessage();
                assertEquals(MessageType.SYSTEM, welcome.type(),
                        "welcome should be SYSTEM type");
                assertEquals(User.SYSTEM, welcome.sender(),
                        "welcome sender should be User.SYSTEM");
                assertTrue(welcome.content().contains("You joined"),
                        "welcome should say 'You joined ...'; got: " + welcome.content());
                assertTrue(welcome.content().contains("bob"),
                        "welcome should name the user; got: " + welcome.content());

                Message aliceLastReceived = findLastReceived(alice);
                assertEquals(MessageType.SYSTEM, aliceLastReceived.type());
                assertTrue(aliceLastReceived.content().contains("bob")
                                && aliceLastReceived.content().contains("joined"),
                        "alice should receive 'bob joined.'; got: " + aliceLastReceived.content());

                // Bob NÃO pode receber seu próprio "bob joined." — broadcastExcept exclui o
                // próprio. Se regredisse para broadcast(...), o eco apareceria aqui. Varre
                // TODOS os frames pendentes de bob e asserta ausência de "joined" — um drain
                // mudo apenas os descartaria, deixando a regressão passar verde.
                List<Message> bobExtras = drainAllReceived(bob);
                assertFalse(bobExtras.stream().anyMatch(m -> m.content().contains("joined")),
                        "bob must NOT receive its own 'joined' broadcast; got: " + bobExtras);
            }
        }
    }

    @Test
    @DisplayName("broadcast() / broadcastExcept() are no-ops when no clients are connected")
    @Timeout(value = 3, unit = TimeUnit.SECONDS)
    void broadcastWithNoClientsIsNoOp() {
        // Stream sobre values() vazio deve ser silencioso. Protege contra
        // regressão que assuma pelo menos um cliente (ex: divisão por size).
        assertDoesNotThrow(() ->
                server.broadcast(Message.system("nobody to hear")));
        assertDoesNotThrow(() ->
                server.broadcastExcept(Message.system("nobody"), null));

        boolean anyError = logBuffer.stream().anyMatch(l -> l.contains("[ERROR]"));
        assertFalse(anyError, "broadcast with no clients should not log errors");
    }

    @Test
    @DisplayName("isReconnection=true without prior session still authenticates — LAN trust-based behavior")
    @Timeout(value = 5, unit = TimeUnit.SECONDS)
    void reconnectionFlagWithoutPriorSessionAuthenticates() throws Exception {
        // AUTH permanece trust-based: server não verifica se existia sessão
        // anterior — qualquer nome livre é aceito com isReconnection=true.
        // O broadcast "X reconnected.", porém, é gatado por recentlyDisconnected
        // — coberto em reconnectedBroadcastGatedOnPriorSession.
        try (FakeClient fresh = FakeClient.connect(port, "alice", true)) {
            Message authResp = fresh.readMessage();
            assertEquals(MessageType.AUTH_SUCCESS, authResp.type(),
                    "reconnection flag should not require a prior session in LAN mode");

            // Welcome SUPRIMIDO em reconexão (sendWelcomeIfFirstTime). alice é único
            // cliente — ninguém recebe "alice reconnected." tampouco. Drena: nada chega.
            assertThrows(java.net.SocketTimeoutException.class,
                    () -> { fresh.readMessage(); },
                    "no welcome should be sent when isReconnection=true");
        }
    }

    @Test
    @DisplayName("'reconnected' broadcast gated on prior session — present via recent disconnect, absent when forged")
    @Timeout(value = 10, unit = TimeUnit.SECONDS)
    void reconnectedBroadcastGatedOnPriorSession() throws Exception {
        // Cobre os dois caminhos do gate em Server.addClient — eviction
        // já é coberta por reconnectionBroadcastsReconnectedMessage.
        //
        // Caminho A (positivo): desconexão natural + reconexão →
        //   recentlyDisconnected.remove() devolve true → broadcast.
        // Caminho B (negativo): cliente forjado com isReconnection=true sem
        //   precedente → recentlyDisconnected vazio → broadcast suprimido.
        try (FakeClient observer = FakeClient.connect(port, "observer", false)) {
            observer.drainQuietly();

            // --- Caminho A: alice conecta first-time, sai natural, volta.
            FakeClient alice = FakeClient.connect(port, "alice", false);
            alice.drainQuietly();
            alice.close();
            observer.drainQuietly(); // drena "joined" e "left"

            try (FakeClient aliceBack = FakeClient.connect(port, "alice", true)) {
                aliceBack.drainQuietly();

                Message last = findLastReceived(observer);
                assertTrue(last.content().contains("alice")
                                && last.content().contains("reconnected"),
                        "natural disconnect + reconnect must broadcast 'reconnected'; got: "
                                + last.content());
            }
            observer.drainQuietly();

            // --- Caminho B: ghost nunca esteve aqui antes.
            try (FakeClient forged = FakeClient.connect(port, "ghost", true)) {
                forged.drainQuietly();

                // Drena TODOS os frames recebidos pelo observer (não só o último):
                // se o servidor emitisse "ghost reconnected." seguido de qualquer
                // outro SYSTEM, um check last-only passaria verde mascarando a
                // regressão do anti-spoof. Lista vazia também satisfaz. (F15)
                List<Message> received = drainAllReceived(observer);
                boolean anyGhostReconnected = received.stream().anyMatch(m ->
                        m.content().contains("ghost") && m.content().contains("reconnected"));
                assertFalse(anyGhostReconnected,
                        "forged isReconnection without history must NOT broadcast 'reconnected'; got: "
                                + received.stream().map(Message::content).toList());
            }
        }
    }

    @Test
    @DisplayName("ClientHandler.outbox overflow drops messages with [DROP] log — stalled client isolation")
    @Timeout(value = 15, unit = TimeUnit.SECONDS)
    void outboxDropsWhenClientStalls() throws Exception {
        // Invariante de OUTBOX_CAPACITY: cliente lento NÃO pode
        // bloquear broadcast aos demais. Outbox cheia → drop com [DROP].
        // Regressão que trocasse offer() por put() (blocking) faria broadcast travar.
        try (FakeClient stalled = FakeClient.connect(port, "stalled", false)) {
            // Drena AUTH_SUCCESS + welcome para autenticar; depois NUNCA mais lê.
            stalled.drainQuietly();

            // OUTBOX_CAPACITY (100) + buffer TCP (~64KB) → spam de OUTBOX_CAPACITY*20
            // deve estourar e disparar [DROP]. Multiplicador em termos da constante
            // para o comentário não driftar se o valor mudar.
            int spam = Config.OUTBOX_CAPACITY * 20;
            for (int i = 0; i < spam; i++) {
                server.broadcast(new Message(new User("alice"), "x", MessageType.CHAT));
            }

            long deadline = System.currentTimeMillis() + 8000;
            boolean dropped = false;
            while (System.currentTimeMillis() < deadline) {
                if (logBuffer.stream().anyMatch(l -> l.contains("[DROP]") && l.contains("stalled"))) {
                    dropped = true;
                    break;
                }
                Thread.sleep(100);
            }

            assertTrue(dropped, "expected [DROP] log naming 'stalled' client after "
                    + spam + " broadcasts to a non-reading socket; logs sample="
                    + logBuffer.subList(Math.max(0, logBuffer.size() - 5), logBuffer.size()));
        }
    }

    @Test
    @DisplayName("normal client disconnect broadcasts 'X left.' to the others")
    @Timeout(value = 5, unit = TimeUnit.SECONDS)
    void normalDisconnectBroadcastsLeft() throws Exception {
        // UX crítico: alice fecha (não eviction, não shutdown) — bob vê "alice left.".
        // Regressão em Server.deregister (trocar `!silent` por `silent` no guard
        // `if (!silent && running.get())`, ou pular o broadcast no CAS-remove
        // bem-sucedido) passaria silenciosamente sem este teste.
        try (FakeClient bob = FakeClient.connect(port, "bob", false)) {
            FakeClient alice = FakeClient.connect(port, "alice", false);
            bob.drainQuietly();
            alice.drainQuietly();

            // Server detecta EOF → disconnect(false).
            alice.close();

            Message leftMsg = findLastReceived(bob);
            assertEquals(MessageType.SYSTEM, leftMsg.type());
            assertEquals(User.SYSTEM, leftMsg.sender());
            assertTrue(leftMsg.content().contains("alice")
                            && leftMsg.content().contains("left"),
                    "bob should receive 'alice left.'; got: " + leftMsg.content());
        }
    }

    @Test
    @DisplayName("addClient after stop() removes the orphan handler and rejects (TOCTOU recheck)")
    @Timeout(value = 5, unit = TimeUnit.SECONDS)
    void addClientAfterStopRemovesOrphanAndRejects() throws Exception {
        // O recheck running.get() pós-compute em addClient impede que uma sessão
        // sobreviva no mapa após stop() (sessão órfã aceitando/broadcastando depois
        // do shutdown). Determinístico: stop ANTES do addClient exercita o MESMO
        // branch do recheck (running==false → remove o handler colocado, rejeita). (F13)
        server.stop();
        assertFalse(server.isRunning(), "precondition: server stopped");

        try (Socket dummy = new Socket()) { // não-conectado: addClient não faz I/O no handler
            ClientHandler orphan = new ClientHandler(dummy, server);
            boolean accepted = server.addClient("alice", orphan, false);

            assertFalse(accepted, "addClient after stop() must reject");
            assertEquals(0, server.clientCount(),
                    "the recheck must remove the just-placed handler — no orphan session");
        }
    }

    @Test
    @DisplayName("acknowledgeEarlyDisconnect interrupts a sender thread published after a concurrent disconnect")
    @Timeout(value = 15, unit = TimeUnit.SECONDS)
    @SuppressWarnings("try") // o FakeClient abaixo existe só para destravar o accept(); ver lá
    void earlyDisconnectInterruptsPublishedSenderThread() throws Exception {
        // Corrida coberta por acknowledgeEarlyDisconnect: um forceDisconnect concorrente
        // (Server.stop/eviction) pode rodar ANTES de senderThread ser publicada — vê
        // null e pula o interrupt. Sem o recheck pós-publicação, a sender ficaria
        // parada em outbox.take() para sempre. Reproduzido de forma determinística
        // sobrescrevendo startSenderThread para injetar forceDisconnect(true) (quando
        // senderThread==null) imediatamente antes da publicação real. (F12)
        try (ServerSocket acceptor = new ServerSocket(0)) {
            int handlerPort = acceptor.getLocalPort();
            AtomicReference<ClientHandler> handlerRef = new AtomicReference<>();
            CountDownLatch handlerReturned = new CountDownLatch(1);

            Thread.ofVirtual().start(() -> {
                try {
                    Socket serverSide = acceptor.accept();
                    ClientHandler handler = new ClientHandler(serverSide, server) {
                        @Override
                        void startSenderThread() {
                            forceDisconnect(true);     // senderThread ainda null → interrupt pulado
                            super.startSenderThread();  // publica a sender (que para em take())
                        }
                    };
                    handlerRef.set(handler);
                    handler.run();
                } catch (IOException ignored) {
                } finally {
                    handlerReturned.countDown();
                }
            });

            // O client não é referenciado no corpo de propósito: ele existe para destravar
            // o accept() da thread acima e para ser fechado no fim; quem o teste inspeciona
            // é o handler do lado servidor. O try-with-resources garante o close mesmo se
            // uma asserção falhar — daí o @SuppressWarnings("try") no método.
            try (FakeClient client = FakeClient.connect(handlerPort, "alice", false)) {
                assertTrue(handlerReturned.await(8, TimeUnit.SECONDS),
                        "handler.run() should return after the early-disconnect guard fires");

                ClientHandler handler = handlerRef.get();
                assertNotNull(handler, "handler should have been constructed");

                Thread sender = handler.senderThreadForTest();
                assertNotNull(sender, "the sender thread should have been published before the guard ran");
                sender.join(3000);
                assertFalse(sender.isAlive(),
                        "acknowledgeEarlyDisconnect must interrupt the early-published sender thread");
            }
        }
    }

    @Test
    @DisplayName("recentlyDisconnected stays bounded at RECENT_DISCONNECT_CAP under churn")
    @Timeout(value = 5, unit = TimeUnit.SECONDS)
    void recentlyDisconnectedIsBounded() {
        // A poda de recentlyDisconnected (guard anti-spoof) deve manter o conjunto
        // <= CAP mesmo sob muitos ciclos distintos de join/leave — senão um servidor
        // de longa duração vaza memória. Drive direto pelo seam package-private,
        // sem sockets (determinístico e rápido). Regressão removendo/quebrando a
        // poda em recordRecentDisconnect deixaria o tamanho ultrapassar o cap. (F14)
        int churn = Server.RECENT_DISCONNECT_CAP * 3;
        for (int i = 0; i < churn; i++) {
            server.recordRecentDisconnect("user-" + i);
        }
        assertTrue(server.recentlyDisconnectedSize() <= Server.RECENT_DISCONNECT_CAP,
                "pruning must keep recentlyDisconnected <= " + Server.RECENT_DISCONNECT_CAP
                        + "; size=" + server.recentlyDisconnectedSize());
    }

    @Test
    @DisplayName("concurrent natural disconnect + same-name reconnect never emits 'reconnected' before 'left' (Order-A)")
    @Timeout(value = 15, unit = TimeUnit.SECONDS)
    void concurrentDisconnectAndReconnectAnnounceCoherently() throws Exception {
        // Corrida Order-A: a sessão antiga de "alice" cai por EOF natural (deregister)
        // ao mesmo tempo que uma nova "alice" reconecta (addClient,
        // isReconnection=true). Sem o lock por-nome, o deregister do antigo poderia
        // remover o slot ANTES do compute da nova e os anúncios sairiam intercalados
        // — "reconnected" seguido de "left" para um usuário online, ou um "left" órfão.
        // Com deregister e addClient sob o MESMO nameLock, quem adquire primeiro completa
        // {slot + recentlyDisconnected + anúncio} antes do outro começar.
        //
        // Determinístico por CONSTRUÇÃO, não por escalonamento: a OLD sobe primeiro e
        // onDeregisterCriticalSection (seam, DENTRO do nameLock) a PARA segurando o lock;
        // só depois de o latch provar que ela está lá dentro é que a NEW sobe, e aí seu
        // addClient fica bloqueado no nameLock (provado por !newDone durante a pausa). Ao
        // liberar, sai "left" e SÓ ENTÃO "reconnected". Uma regressão removendo o lock
        // deixaria a nova completar durante a pausa (newDone=true) e o observer veria
        // "reconnected" antes de "left" — a barreira ordena o CENÁRIO, sem enfraquecer a
        // detecção da regressão.
        CountDownLatch oldInCriticalSection = new CountDownLatch(1);
        CountDownLatch releaseOld = new CountDownLatch(1);
        AtomicBoolean hookFired = new AtomicBoolean(false);

        int racePort;
        try (ServerSocket probe = new ServerSocket(0)) {
            racePort = probe.getLocalPort();
        }
        Server raceServer = new Server(racePort, logBuffer::add) {
            @Override
            void onDeregisterCriticalSection(String userName) {
                if ("alice".equals(userName) && hookFired.compareAndSet(false, true)) {
                    oldInCriticalSection.countDown();
                    try {
                        releaseOld.await(10, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
            }
        };
        raceServer.start();
        assertTrue(raceServer.isRunning(), "race server failed to start");

        Socket oldSock = new Socket();
        Socket newSock = new Socket();
        try (FakeClient observer = FakeClient.connect(racePort, "observer", false)) {
            observer.drainQuietly();

            ClientHandler oldAlice = new ClientHandler(oldSock, raceServer);
            ClientHandler newAlice = new ClientHandler(newSock, raceServer);

            // Pré-condição: a sessão antiga de alice está registrada. addClient de 1ª
            // conexão (não-reconnection) não anuncia nada, então o observer fica quieto.
            assertTrue(raceServer.addClient("alice", oldAlice, false), "old alice should register");
            observer.drainQuietly();

            AtomicBoolean newDone = new AtomicBoolean(false);
            CountDownLatch newStarted = new CountDownLatch(1);

            // OLD: desconexão natural → deregister, que para no hook segurando o nameLock.
            Thread old = Thread.ofVirtual().start(() ->
                    raceServer.deregister("alice", oldAlice, false));

            // Barreira que ORDENA o cenário: só solta a NEW depois que a OLD provou estar
            // DENTRO da seção crítica. Pelo contrato do CountDownLatch ("actions in a
            // thread prior to calling countDown() happen-before actions following a
            // successful return from a corresponding await()"), o retorno deste await
            // garante que o hook — invocado por deregister DENTRO do synchronized(nameLock)
            // — já rodou, logo a OLD detém o monitor. A barreira é essencial: com as duas
            // threads soltas ao mesmo tempo, a NEW pode vencer o nameLock, evictar oldAlice
            // e fazer o CAS-remove do deregister falhar, e aí o hook nunca dispara. O Server
            // está correto nas duas ordens; é o cenário Order-A que precisa ser forçado,
            // não sorteado.
            assertTrue(oldInCriticalSection.await(5, TimeUnit.SECONDS),
                    "old deregister should reach the critical section");

            // NEW: reconexão → addClient, que deve BLOQUEAR no nameLock até OLD liberar.
            Thread neu = Thread.ofVirtual().start(() -> {
                newStarted.countDown();
                raceServer.addClient("alice", newAlice, true);
                newDone.set(true);
            });

            assertTrue(newStarted.await(5, TimeUnit.SECONDS), "new addClient thread should start");

            // Com o lock, addClient continua BLOQUEADO durante toda a janela — é a
            // serialização que impede o anúncio intercalado.
            Thread.sleep(500);
            assertFalse(newDone.get(),
                    "addClient must block on the per-name lock while deregister holds it");

            releaseOld.countDown();
            old.join(5000);
            neu.join(5000);
            assertFalse(old.isAlive(), "old deregister should finish");
            assertFalse(neu.isAlive(), "new addClient should finish");

            // Observer deve ver "left" e DEPOIS "reconnected" — nunca o inverso, nunca
            // um "left" sem o "reconnected" de correção.
            List<String> contents = drainAllReceived(observer).stream()
                    .map(Message::content).toList();
            int leftIdx = indexOfContaining(contents, "left");
            int reconnectedIdx = indexOfContaining(contents, "reconnected");
            assertTrue(leftIdx >= 0, "observer should see 'alice left.'; got: " + contents);
            assertTrue(reconnectedIdx >= 0, "observer should see 'alice reconnected.'; got: " + contents);
            assertTrue(leftIdx < reconnectedIdx,
                    "'reconnected' must never precede 'left' for an online user; got: " + contents);
        } finally {
            raceServer.stop();
            try { oldSock.close(); } catch (IOException ignored) {}
            try { newSock.close(); } catch (IOException ignored) {}
        }
    }

    @Test
    @DisplayName("concurrent addClient during stop() never orphans a session or deadlocks (HB fence liveness)")
    @Timeout(value = 15, unit = TimeUnit.SECONDS)
    void concurrentAddClientDuringStopLeavesNoOrphan() throws Exception {
        // Guarda o fence de happens-before de stop() (TOCTOU addClient × stop): roda
        // addClient concorrente com stop() em várias rodadas. O fence (adquire+libera
        // cada nameLock entre o CAS running=false e o snapshot) NÃO pode introduzir
        // deadlock — pego pelo @Timeout — e nenhuma sessão pode sobrar no mapa após o
        // stop (clientCount==0): ou o handler entra no snapshot e é derrubado, ou o
        // recheck running.get() vê false e se auto-remove. (A leitura stale do JMM que
        // o fence corrige é inobservável em hardware real, então isto trava a MECÂNICA
        // — liveness + ausência de órfão — não o edge formal em si.)
        int rounds = 10;
        int registrars = 16;
        for (int r = 0; r < rounds; r++) {
            int rport;
            try (ServerSocket probe = new ServerSocket(0)) {
                rport = probe.getLocalPort();
            }
            Server s = new Server(rport, logBuffer::add);
            s.start();

            CountDownLatch gate = new CountDownLatch(1);
            CountDownLatch done = new CountDownLatch(registrars);
            CopyOnWriteArrayList<Socket> dummies = new CopyOnWriteArrayList<>();
            for (int i = 0; i < registrars; i++) {
                final String name = "u" + r + "-" + i;
                Thread.ofVirtual().start(() -> {
                    Socket sock = new Socket();
                    dummies.add(sock);
                    try {
                        gate.await();
                        s.addClient(name, new ClientHandler(sock, s), false);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    } finally {
                        done.countDown();
                    }
                });
            }

            gate.countDown();   // libera os registrars
            s.stop();           // concorre com eles

            assertTrue(done.await(5, TimeUnit.SECONDS),
                    "all concurrent addClient calls must finish — no deadlock from the stop() fence");
            assertFalse(s.isRunning(), "server should be stopped");
            assertEquals(0, s.clientCount(),
                    "no session may survive in the map after stop(): the running recheck + HB fence "
                            + "reject (or tear down) every concurrent registration");

            for (Socket d : dummies) {
                try { d.close(); } catch (IOException ignored) {}
            }
        }
    }

    /** Índice do 1º conteúdo que contém {@code needle}, ou -1. */
    private static int indexOfContaining(List<String> contents, String needle) {
        for (int i = 0; i < contents.size(); i++) {
            if (contents.get(i).contains(needle)) return i;
        }
        return -1;
    }

    /** Lê tudo pendente e retorna a última — usado para confirmar broadcast esperado ignorando ruído anterior. */
    private static Message findLastReceived(FakeClient client) throws IOException {
        int previousTimeout = client.socket.getSoTimeout();
        client.socket.setSoTimeout(FakeClient.DRAIN_QUIET_MILLIS);
        Message last = null;
        try {
            while (true) {
                last = (Message) client.in.readObject();
            }
        } catch (SocketTimeoutException expected) {
        } catch (ClassNotFoundException e) {
            throw new IOException("protocol error during read", e);
        } finally {
            client.socket.setSoTimeout(previousTimeout);
        }
        if (last == null) throw new IOException("no messages received");
        return last;
    }

    /**
     * Lê TODOS os frames pendentes até o quiet-timeout e devolve a lista completa.
     * Para asserções NEGATIVAS (ex.: "nenhuma mensagem contém X") que não podem
     * depender só da última recebida — uma mensagem indevida seguida de ruído
     * passaria despercebida por {@link #findLastReceived}. Lista vazia é válida.
     */
    private static List<Message> drainAllReceived(FakeClient client) throws IOException {
        int previousTimeout = client.socket.getSoTimeout();
        client.socket.setSoTimeout(FakeClient.DRAIN_QUIET_MILLIS);
        List<Message> all = new ArrayList<>();
        try {
            while (true) {
                all.add((Message) client.in.readObject());
            }
        } catch (SocketTimeoutException expected) {
        } catch (ClassNotFoundException e) {
            throw new IOException("protocol error during read", e);
        } finally {
            client.socket.setSoTimeout(previousTimeout);
        }
        return all;
    }

}
