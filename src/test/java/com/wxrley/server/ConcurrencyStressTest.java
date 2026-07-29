package com.wxrley.server;

import com.wxrley.enums.MessageType;
import com.wxrley.model.Message;
import com.wxrley.model.User;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.ObjectOutputStream;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Testes de STRESS/SOAK de concorrência do servidor — {@code @Tag("stress")}.
 *
 * EXCLUÍDOS do {@code mvn test} default (ver {@code pom.xml}: {@code excludedGroups});
 * rodam sob demanda com {@code mvn -Pstress test}. Escala via {@code -Dstress.*}.
 *
 * Complementam a análise ESTÁTICA do código com verificação DINÂMICA: leak,
 * deadlock/livelock, starvation e atomicidade sob contention real. O oráculo é
 * LIVENESS (o {@code @Timeout} pega deadlock/livelock) + invariantes + ausência de
 * leak — nunca latência. Sondas de leak/erro em {@link StressProbes}.
 *
 * @see StressProbes
 * @see FakeClient
 */
@Tag("stress")
@DisplayName("Concurrency stress/soak (server)")
class ConcurrencyStressTest {

    private Server server;
    private int port;
    private StressProbes.LogCounter log;

    @BeforeEach
    void setup() throws Exception {
        log = new StressProbes.LogCounter();
        try (ServerSocket probe = new ServerSocket(0)) {
            this.port = probe.getLocalPort();
        }
        server = new Server(port, log);
        server.start();
        assertTrue(server.isRunning(), "server failed to start");
    }

    @AfterEach
    void teardown() {
        if (server != null) server.stop();
    }

    /**
     * S3 — Tempestade de eviction last-wins (DETERMINÍSTICO, latch-aligned).
     *
     * {@code racers} threads conectam SIMULTANEAMENTE com o mesmo nome e
     * {@code isReconnection=true}: cada uma evicta a anterior via {@link Server#addClient}
     * ({@code compute()} atômico). Invariante sob contention máxima: o mapa converge para
     * EXATAMENTE um "racer" (sem split-brain, sem sessão órfã); o servidor segue saudável
     * (um prober novo difunde para o observer); e não há {@code [ERROR]} nem deadlock.
     *
     * Determinístico (todas as threads liberadas por um {@link CountDownLatch}) — mais
     * confiável que um storm probabilístico para um ponto de corrida CONHECIDO.
     */
    @Test
    @DisplayName("S3: simultaneous same-name reconnections leave exactly one survivor (no split-brain)")
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void evictionStormLeavesExactlyOneSurvivor() throws Exception {
        int racers = Integer.getInteger("stress.eviction.threads", 16);

        try (FakeClient observer = FakeClient.connect(port, "observer", false)) {
            observer.drainQuietly();

            CountDownLatch gate = new CountDownLatch(1);
            CountDownLatch done = new CountDownLatch(racers);
            AtomicInteger authOk = new AtomicInteger();

            for (int i = 0; i < racers; i++) {
                Thread.ofVirtual().start(() -> {
                    try {
                        gate.await();
                        // isReconnection=true → cada conexão evicta o "racer" anterior.
                        // NÃO fecha aqui: o vencedor deve permanecer no slot; os evictados
                        // são derrubados pelo servidor (forceDisconnect na política last-wins).
                        FakeClient racer = FakeClient.connect(port, "racer", true);
                        Message resp = racer.readMessage();
                        if (resp.type() == MessageType.AUTH_SUCCESS) {
                            authOk.incrementAndGet();
                        }
                    } catch (Exception ignored) {
                        // Um racer evictado mid-handshake vê EOF — esperado sob a tempestade.
                    } finally {
                        done.countDown();
                    }
                });
            }

            gate.countDown();
            assertTrue(done.await(20, TimeUnit.SECONDS),
                    "all eviction racers should finish their handshakes within budget (no deadlock)");

            // Settle: o mapa deve convergir para observer + EXATAMENTE 1 racer.
            long deadline = System.currentTimeMillis() + 5000;
            while (server.clientCount() != 2 && System.currentTimeMillis() < deadline) {
                Thread.sleep(50);
            }
            assertEquals(2, server.clientCount(),
                    "exactly one 'racer' must hold the slot (observer + 1) — no split-brain, no orphan; "
                            + "authOk=" + authOk.get());

            // Servidor saudável após a tempestade: um prober novo difunde ao observer.
            try (FakeClient prober = FakeClient.connect(port, "prober", false)) {
                prober.drainQuietly();
                prober.send(new Message(new User("prober"), "post-storm", MessageType.CHAT));
                assertEquals("post-storm", awaitContent(observer, "post-storm").content(),
                        "observer must receive a fresh broadcast after the storm — server is healthy");
            }

            assertTrue(log.errors.isEmpty(),
                    "no unexpected [ERROR] during the eviction storm; errors=" + log.errors);
        }
    }

    /**
     * S2 — Churn connect/disconnect sustentado (SOAK): detector de leak.
     *
     * {@code cycles} ciclos × {@code batch} clientes concorrentes; cada cliente faz
     * handshake, envia 3 CHAT (carga de broadcast) e desconecta (metade FIN graceful,
     * metade RST abrupto via {@code SO_LINGER 0}). Após warm-up (settle de FD/JIT) e, no
     * fim, quiescência, verifica que NADA vazou:
     * <ul>
     *   <li>{@code clientCount()==0} — nenhuma sessão órfã no mapa;</li>
     *   <li>{@code recentlyDisconnectedSize() <= RECENT_DISCONNECT_CAP} — poda sob churn;</li>
     *   <li>ΔFD ≤ folga (Linux) — nenhum socket vazado (oráculo PRIMÁRIO);</li>
     *   <li>Δheap ≤ teto grosso — nenhum leak grosseiro de handler/thread parada;</li>
     *   <li>zero {@code [ERROR]}.</li>
     * </ul>
     * Liveness coberta pelo {@code @Timeout}. Escala: {@code -Dstress.cycles}/{@code -Dstress.batch}.
     */
    @Test
    @DisplayName("S2: sustained connect/disconnect churn leaks no FDs/handlers (soak)")
    @Timeout(value = 600, unit = TimeUnit.SECONDS)
    void connectDisconnectChurnDoesNotLeak() throws Exception {
        int cycles = Integer.getInteger("stress.cycles", 200);
        int batch = Integer.getInteger("stress.batch", 20);
        boolean fdSupported = StressProbes.fdCountSupported();

        // Warm-up: estabiliza baseline de classloading/JIT/FD antes de medir.
        runChurnCycles(50, batch, 0);
        awaitQuiescence();
        int fdBaseline = fdSupported ? StressProbes.fdCount() : -1;
        long heapBaseline = StressProbes.heapUsedAfterGc();

        // Soak.
        runChurnCycles(cycles, batch, 50 * batch);
        awaitQuiescence();

        int fdAfter = fdSupported ? StressProbes.fdCount() : -1;
        long heapAfter = StressProbes.heapUsedAfterGc();
        long heapDeltaMb = (heapAfter - heapBaseline) / 1_000_000;

        assertEquals(0, server.clientCount(),
                "all churned sessions must be removed from the map after quiescence");
        assertTrue(server.recentlyDisconnectedSize() <= Server.RECENT_DISCONNECT_CAP,
                "recentlyDisconnected must stay bounded under churn; size="
                        + server.recentlyDisconnectedSize());
        if (fdSupported) {
            assertTrue(fdAfter - fdBaseline <= 32,
                    "FD leak across " + (cycles * batch) + " sessions: "
                            + fdBaseline + " -> " + fdAfter + " (delta " + (fdAfter - fdBaseline) + ")");
        }
        assertTrue(heapAfter - heapBaseline <= 64_000_000L,
                "gross heap growth (possible leaked handler/sender thread): " + heapDeltaMb + "MB delta");
        assertTrue(log.errors.isEmpty(),
                "no unexpected [ERROR] during churn; errors=" + log.errors);
    }

    /**
     * Roda {@code cycles} ciclos; cada ciclo abre {@code batch} clientes em paralelo que
     * fazem handshake, enviam 3 CHAT e desconectam — ids pares com RST ({@code SO_LINGER 0},
     * reduz TIME_WAIT), ímpares com FIN graceful. {@code idBase} torna os nomes únicos entre
     * fases (sem colisão/eviction). Aguarda o batch terminar (client-side) por ciclo.
     */
    private void runChurnCycles(int cycles, int batch, int idBase) throws InterruptedException {
        for (int c = 0; c < cycles; c++) {
            CountDownLatch done = new CountDownLatch(batch);
            for (int b = 0; b < batch; b++) {
                final int id = idBase + c * batch + b;
                final boolean abrupt = (id % 2 == 0);
                Thread.ofVirtual().start(() -> {
                    try {
                        FakeClient client = FakeClient.connect(port, "churn-" + id, false);
                        for (int k = 0; k < 3; k++) {
                            client.send(new Message(new User("churn-" + id), "m" + k, MessageType.CHAT));
                        }
                        if (abrupt) {
                            client.socket.setSoLinger(true, 0); // RST em vez de FIN
                        }
                        client.close();
                    } catch (Exception ignored) {
                        // Conexão recusada sob saturação momentânea / RST — tolerado no churn.
                    } finally {
                        done.countDown();
                    }
                });
            }
            done.await();
        }
    }

    /** Espera o servidor drenar todas as desconexões (mapa volta a 0) + folga p/ teardown das senders. */
    private void awaitQuiescence() throws InterruptedException {
        long deadline = System.currentTimeMillis() + 20_000;
        while (server.clientCount() != 0 && System.currentTimeMillis() < deadline) {
            Thread.sleep(50);
        }
        Thread.sleep(200);
    }

    /**
     * S1 — Fan-out sob flood com um cliente TRAVADO (drop isolation + responsividade).
     *
     * Um "stalled" faz handshake e nunca mais lê (seu outbox satura). M senders despejam
     * K CHAT concorrentes. Invariante ("cliente lento NÃO bloqueia broadcast"):
     * o "stalled" gera {@code [DROP]}, mas um "canary" saudável segue recebendo e — prova
     * end-to-end — recebe um marker enviado APÓS o flood. Sem {@code [ERROR]}, sem deadlock.
     */
    @Test
    @DisplayName("S1: a stalled client triggers [DROP] but never starves broadcast to a healthy client")
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void stalledClientDoesNotStarveBroadcast() throws Exception {
        int senders = Integer.getInteger("stress.senders", 8);
        int perSender = Integer.getInteger("stress.persender", 500);

        try (FakeClient canary = FakeClient.connect(port, "canary", false);
             FakeClient stalled = FakeClient.connect(port, "stalled", false)) {
            canary.drainQuietly();
            stalled.drainQuietly(); // após isto, 'stalled' NUNCA mais lê

            AtomicInteger canaryReceived = new AtomicInteger();
            AtomicBoolean markerSeen = new AtomicBoolean(false);
            // ÚNICA leitora do canary (não pode haver duas threads lendo o mesmo OIS).
            Thread canaryReader = Thread.ofVirtual().start(() -> {
                while (!markerSeen.get()) {
                    try {
                        Message m = canary.readMessage();
                        canaryReceived.incrementAndGet();
                        if (m.content().contains("FINAL-MARKER")) markerSeen.set(true);
                    } catch (SocketTimeoutException e) {
                        // sem mensagem no instante — segue tentando até o marker
                    } catch (Exception e) {
                        break; // canary fechado no teardown do try → encerra
                    }
                }
            });

            CountDownLatch gate = new CountDownLatch(1);
            CountDownLatch floodDone = new CountDownLatch(senders);
            for (int s = 0; s < senders; s++) {
                final int sid = s;
                Thread.ofVirtual().start(() -> {
                    try (FakeClient sender = FakeClient.connect(port, "sender-" + sid, false)) {
                        sender.drainQuietly();
                        gate.await();
                        for (int k = 0; k < perSender; k++) {
                            sender.send(new Message(new User("sender-" + sid), "f" + k, MessageType.CHAT));
                        }
                    } catch (Exception ignored) {
                    } finally {
                        floodDone.countDown();
                    }
                });
            }
            gate.countDown();
            assertTrue(floodDone.await(40, TimeUnit.SECONDS), "senders should finish flooding within budget");

            // Marker pós-flood por um cliente separado — liveness end-to-end do broadcast.
            try (FakeClient marker = FakeClient.connect(port, "marker", false)) {
                marker.drainQuietly();
                marker.send(new Message(new User("marker"), "FINAL-MARKER", MessageType.CHAT));
                long deadline = System.currentTimeMillis() + 5000;
                while (!markerSeen.get() && System.currentTimeMillis() < deadline) {
                    Thread.sleep(50);
                }
            }
            canaryReader.interrupt();

            assertTrue(markerSeen.get(),
                    "canary must receive the post-flood FINAL-MARKER — broadcast not starved by the stalled client");
            assertTrue(canaryReceived.get() > 0, "canary must keep receiving during the flood");
            assertTrue(log.count("[DROP]") > 0,
                    "the stalled client should trigger [DROP] under the flood; drops=" + log.count("[DROP]"));
            assertTrue(log.errors.isEmpty(), "no unexpected [ERROR] during the flood; errors=" + log.errors);
        }
    }

    /**
     * S4 — Handshakes malformados CONCORRENTES (fuzzing) não desestabilizam o servidor.
     *
     * G threads bombardeiam o handshake com lixo (header de OIS inválido → StreamCorrupted;
     * 1º objeto não-User → Malformed handshake; header truncado → EOF), em paralelo.
     * Invariante: um "canary" legítimo segue funcionando (difunde e recebe); o lixo vira
     * {@code [REJECTED]}, NUNCA {@code [ERROR] Unexpected}; o servidor segue up; e os sockets
     * de lixo não vazam FD.
     */
    @Test
    @DisplayName("S4: concurrent malformed handshakes are rejected without destabilizing the server")
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void concurrentGarbageHandshakesDoNotDestabilize() throws Exception {
        int garbageThreads = Integer.getInteger("stress.garbage.threads", 12);
        int rounds = Integer.getInteger("stress.garbage.rounds", 20);
        boolean fdSupported = StressProbes.fdCountSupported();

        try (FakeClient canary = FakeClient.connect(port, "canary", false)) {
            canary.drainQuietly();
            int fdBaseline = fdSupported ? StressProbes.fdCount() : -1;

            CountDownLatch gate = new CountDownLatch(1);
            CountDownLatch done = new CountDownLatch(garbageThreads);
            for (int g = 0; g < garbageThreads; g++) {
                final int gid = g;
                Thread.ofVirtual().start(() -> {
                    try {
                        gate.await();
                        for (int r = 0; r < rounds; r++) {
                            sendGarbageHandshake(gid + r);
                        }
                    } catch (Exception ignored) {
                    } finally {
                        done.countDown();
                    }
                });
            }
            gate.countDown();
            assertTrue(done.await(40, TimeUnit.SECONDS), "garbage senders should finish within budget");

            // Canary intacto: difunde a si mesmo e recebe de volta após o bombardeio de lixo.
            canary.send(new Message(new User("canary"), "STILL-ALIVE", MessageType.CHAT));
            assertEquals("STILL-ALIVE", awaitContent(canary, "STILL-ALIVE").content(),
                    "a legitimate client must be unaffected by concurrent garbage handshakes");

            assertTrue(log.count("[REJECTED]") > 0,
                    "garbage handshakes should be logged as [REJECTED]; count=" + log.count("[REJECTED]"));
            assertTrue(log.errors.isEmpty(),
                    "garbage must not produce [ERROR]/Unexpected; errors=" + log.errors);
            assertTrue(server.isRunning(), "server must stay running after the garbage storm");

            if (fdSupported) {
                Thread.sleep(500); // settle: sockets de lixo fecham dos dois lados
                int fdAfter = StressProbes.fdCount();
                assertTrue(fdAfter - fdBaseline <= 32,
                        "garbage sockets must not leak FDs: " + fdBaseline + " -> " + fdAfter);
            }
        }
    }

    /** Abre um socket cru e envia lixo na posição do handshake (3 variantes), depois fecha. */
    private void sendGarbageHandshake(int seed) {
        int variant = Math.floorMod(seed, 3);
        try (Socket s = new Socket("localhost", port)) {
            s.setSoTimeout(2000);
            OutputStream out = s.getOutputStream();
            if (variant == 0) {
                // Bytes que não formam STREAM_HEADER → StreamCorruptedException → [REJECTED].
                out.write(new byte[]{0, 1, 2, 3, 4, 5, 6, 7});
                out.flush();
            } else if (variant == 1) {
                // OIS válido, mas 1º objeto não é User → [REJECTED] Malformed handshake.
                ObjectOutputStream oos = new ObjectOutputStream(out);
                oos.writeObject("not-a-user");
                oos.flush();
            } else {
                // Header truncado (só o magic 0xACED, sem a version) e fecha → EOF no construtor do OIS do servidor.
                out.write(new byte[]{(byte) 0xAC, (byte) 0xED});
                out.flush();
            }
            Thread.sleep(20); // dá tempo do servidor reagir antes do close
        } catch (Exception ignored) {
        }
    }

    /** Lê de {@code client} até encontrar uma mensagem contendo {@code needle} (pula SYSTEM intermediárias). */
    private Message awaitContent(FakeClient client, String needle) throws Exception {
        long deadline = System.currentTimeMillis() + 3000;
        while (System.currentTimeMillis() < deadline) {
            Message m = client.readMessage();
            if (m.content().contains(needle)) {
                return m;
            }
        }
        throw new AssertionError("message containing '" + needle + "' not received in time");
    }
}
