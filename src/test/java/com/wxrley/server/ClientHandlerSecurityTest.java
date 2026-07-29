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
import java.io.ObjectOutputStream;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Testes server-authoritative do {@link ClientHandler} — defesa contra
 * clientes maliciosos. Exercita o loop {@code ClientHandler.listenForMessages}
 * (re-broadcast autoritativo) e o handshake. Cobre:
 * 1. {@link User#validate} aplicado server-side (nome reservado "System")
 * 2. {@code sender} reescrito no broadcast (impede impersona)
 * 3. {@link MessageType} forçado para CHAT (impede injeção SYSTEM/AUTH_*)
 * 4. {@link Config#MAX_MESSAGE_LENGTH} enforcement (elegibilidade de broadcast checada
 *    pós-desserialização — descarta o re-broadcast, não é barreira anti-DoS de pré-alocação)
 * 5. {@link Config#WIRE_FILTER} instalado server-side (anti-gadget)
 * 6. {@code content} em branco rejeitado via {@code content.isBlank()} (o
 *    canonical de {@link Message} só barra null, não blank)
 * 7. payload não-{@link Message} rejeitado pelo {@code instanceof} no listener
 *    (defesa distinta do {@code WIRE_FILTER} do item 5: aqui é a String, que
 *    viaja por TC_STRING e bypassa o class filter)
 * 8. handshake malformado rejeitado quando o 1º objeto não é {@link User}
 * 9. bytes que não formam header válido de {@code ObjectInputStream} rejeitados como
 *    {@code [REJECTED]}, não {@code [ERROR]} — peer não-protocolo / port-scan
 *
 * Usa {@link Socket} bruto + ObjectStreams para forjar payloads que
 * {@link com.wxrley.client.Connection} legítimo nunca produziria. Pinning do
 * invariante server-authoritative.
 */
@DisplayName("ClientHandler (server-authoritative defenses)")
class ClientHandlerSecurityTest {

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
    @DisplayName("rejects reserved username 'System' even if client bypasses local validation")
    @Timeout(value = 5, unit = TimeUnit.SECONDS)
    void rejectsReservedName() throws Exception {
        try (FakeClient c = FakeClient.connect(port, "System", false)) {
            Message response = c.readMessage();
            assertEquals(MessageType.AUTH_ERROR, response.type());
            assertTrue(response.content().toLowerCase().contains("reserved"),
                    "expected reserved-name error, got: " + response.content());
        }
    }

    @Test
    @DisplayName("server rewrites sender in broadcast — client cannot impersonate other users")
    @Timeout(value = 10, unit = TimeUnit.SECONDS)
    void serverRewritesSender() throws Exception {
        try (FakeClient alice = FakeClient.connect(port, "alice", false);
             FakeClient bob = FakeClient.connect(port, "bob", false)) {

            alice.drainQuietly();
            bob.drainQuietly();

            alice.send(new Message(new User("bob"), "hijack attempt", MessageType.CHAT));

            Message received = bob.readMessage();
            assertEquals(MessageType.CHAT, received.type());
            assertEquals("alice", received.sender().name(),
                    "server must rewrite sender to authenticated user");
            assertEquals("hijack attempt", received.content());
        }
    }

    @Test
    @DisplayName("server forces MessageType.CHAT — client cannot inject SYSTEM/AUTH_*")
    @Timeout(value = 10, unit = TimeUnit.SECONDS)
    void serverForcesChatType() throws Exception {
        try (FakeClient alice = FakeClient.connect(port, "alice", false);
             FakeClient bob = FakeClient.connect(port, "bob", false)) {

            alice.drainQuietly();
            bob.drainQuietly();

            alice.send(new Message(new User("alice"), "FAKE server announcement", MessageType.SYSTEM));

            Message received = bob.readMessage();
            assertEquals(MessageType.CHAT, received.type(),
                    "server must force type to CHAT regardless of client claim");
        }
    }

    @Test
    @DisplayName("server drops messages exceeding MAX_MESSAGE_LENGTH and logs [REJECTED]")
    @Timeout(value = 10, unit = TimeUnit.SECONDS)
    void dropsOversizedMessage() throws Exception {
        try (FakeClient alice = FakeClient.connect(port, "alice", false);
             FakeClient bob = FakeClient.connect(port, "bob", false)) {

            alice.drainQuietly();
            bob.drainQuietly();

            String oversized = "x".repeat(Config.MAX_MESSAGE_LENGTH + 1);
            alice.send(new Message(new User("alice"), oversized, MessageType.CHAT));
            alice.send(new Message(new User("alice"), "marker", MessageType.CHAT));

            Message received = bob.readMessage();
            assertEquals("marker", received.content(),
                    "oversized message must be dropped; marker should arrive instead");

            boolean logged = logBuffer.stream()
                    .anyMatch(l -> l.contains("REJECTED") && l.contains("Oversized"));
            assertTrue(logged, "server should log [REJECTED] for oversized; logs=" + logBuffer);
        }
    }

    @Test
    @DisplayName("message exactly at MAX_MESSAGE_LENGTH is accepted (boundary, not dropped)")
    @Timeout(value = 10, unit = TimeUnit.SECONDS)
    void acceptsMessageExactlyAtMaxLength() throws Exception {
        try (FakeClient alice = FakeClient.connect(port, "alice", false);
             FakeClient bob = FakeClient.connect(port, "bob", false)) {

            alice.drainQuietly();
            bob.drainQuietly();

            // Boundary: EXATAMENTE MAX_MESSAGE_LENGTH deve PASSAR — o check é `>`, não `>=`.
            // Uma regressão `>`→`>=` dropa silenciosamente a maior mensagem legítima, e
            // dropsOversizedMessage não a acusaria: aquele teste usa MAX+1, rejeitado nos
            // dois casos.
            String atLimit = "x".repeat(Config.MAX_MESSAGE_LENGTH);
            alice.send(new Message(new User("alice"), atLimit, MessageType.CHAT));

            Message received = bob.readMessage();
            assertEquals(Config.MAX_MESSAGE_LENGTH, received.content().length(),
                    "a message exactly at the limit must be broadcast, not dropped");
        }
    }

    @Test
    @DisplayName("WIRE_FILTER is installed server-side: a non-whitelisted class (ArrayList) is rejected pre-cast")
    @Timeout(value = 10, unit = TimeUnit.SECONDS)
    void wireFilterRejectsNonWhitelistedClassOnServer() throws Exception {
        try (FakeClient alice = FakeClient.connect(port, "alice", false)) {
            alice.drainQuietly();

            // ArrayList NÃO está na whitelist → o ObjectInputFilter (SE instalado em
            // ClientHandler.initializeStreams) lança InvalidClassException ANTES de qualquer
            // construtor — defesa anti-gadget (CVE-2015-4852). Diferente de uma String, que
            // viaja por TC_STRING e bypassa o class filter; por isso é a ArrayList que PROVA
            // a instalação. Sem o filtro, a ArrayList desserializaria e cairia em
            // [REJECTED] Non-Message (no instanceof), não no caminho de erro de leitura.
            //
            // O write tolera IOException: o filtro rejeita já no CLASS DESCRIPTOR, que sai no
            // primeiro dos vários write() de um writeObject, então o servidor pode fechar o
            // socket no meio da escrita — o broken pipe é a defesa disparando, não falha.
            // Quem prova o comportamento é o log abaixo; sem bytes chegando não há log e a
            // asserção falha. O catch fica aqui, não em FakeClient.sendRaw, onde uma escrita
            // que falha ainda é defeito real (dropsNonMessagePayload).
            try {
                alice.sendRaw(new java.util.ArrayList<>());
            } catch (IOException expected) {
                // socket derrubado pelo próprio filtro antes de a escrita terminar
            }

            boolean readError = false;
            long deadline = System.currentTimeMillis() + 3000;
            while (System.currentTimeMillis() < deadline) {
                if (logBuffer.stream().anyMatch(l -> l.contains("Error reading from client"))) {
                    readError = true;
                    break;
                }
                Thread.sleep(50);
            }
            assertTrue(readError,
                    "installed filter must reject ArrayList with InvalidClassException "
                            + "([ERROR] Error reading from client); logs=" + logBuffer);
            assertTrue(logBuffer.stream().noneMatch(l -> l.contains("Non-Message")),
                    "with the filter, the ArrayList never reaches instanceof — there is no [REJECTED] Non-Message");
        }
    }

    @Test
    @DisplayName("server drops blank-content message and logs [REJECTED] Blank")
    @Timeout(value = 10, unit = TimeUnit.SECONDS)
    void dropsBlankMessage() throws Exception {
        try (FakeClient alice = FakeClient.connect(port, "alice", false);
             FakeClient bob = FakeClient.connect(port, "bob", false)) {

            alice.drainQuietly();
            bob.drainQuietly();

            // Forjado por socket cru: o canonical de Message só rejeita content null,
            // NÃO blank — então new Message(user, "   ", CHAT) é construível e
            // serializável. O servidor deve descartá-la na camada de elegibilidade
            // (content.isBlank() em ClientHandler.listenForMessages) e nunca difundir
            // bolha vazia. (F6)
            alice.send(new Message(new User("alice"), "   ", MessageType.CHAT));
            alice.send(new Message(new User("alice"), "marker", MessageType.CHAT));

            Message received = bob.readMessage();
            assertEquals("marker", received.content(),
                    "blank message must be dropped; marker should arrive instead");

            boolean logged = logBuffer.stream()
                    .anyMatch(l -> l.contains("REJECTED") && l.contains("Blank"));
            assertTrue(logged, "server should log [REJECTED] Blank; logs=" + logBuffer);
        }
    }

    @Test
    @DisplayName("server drops non-Message payload from the wire and logs [REJECTED]")
    @Timeout(value = 10, unit = TimeUnit.SECONDS)
    void dropsNonMessagePayload() throws Exception {
        try (FakeClient alice = FakeClient.connect(port, "alice", false);
             FakeClient bob = FakeClient.connect(port, "bob", false)) {

            alice.drainQuietly();
            bob.drainQuietly();

            // String solta no wire — instanceof do listener rejeita.
            alice.sendRaw("not a message");

            // Marker subsequente prova que a sessão sobreviveu (continue, não return).
            alice.send(new Message(new User("alice"), "marker", MessageType.CHAT));

            Message received = bob.readMessage();
            assertEquals("marker", received.content(),
                    "session must survive non-Message payload");

            boolean logged = logBuffer.stream()
                    .anyMatch(l -> l.contains("REJECTED") && l.contains("Non-Message"));
            assertTrue(logged, "server should log [REJECTED] Non-Message; logs=" + logBuffer);
        }
    }

    @Test
    @DisplayName("server rejects malformed handshake (non-User as first object) and logs [REJECTED]")
    @Timeout(value = 5, unit = TimeUnit.SECONDS)
    void rejectsMalformedHandshake() throws Exception {
        // Socket bruto: String em vez de User no slot de userPayload do handshake.
        try (Socket socket = new Socket("localhost", port);
             ObjectOutputStream out = new ObjectOutputStream(socket.getOutputStream())) {
            socket.setSoTimeout(3000);
            out.flush();

            out.writeObject("not a user");
            out.flush();
            out.reset();
            out.writeObject(Boolean.FALSE);
            out.flush();
            out.reset();

            // Handler async — aguarda log aparecer.
            long deadline = System.currentTimeMillis() + 3000;
            boolean logged = false;
            while (System.currentTimeMillis() < deadline) {
                if (logBuffer.stream()
                        .anyMatch(l -> l.contains("REJECTED") && l.contains("Malformed handshake"))) {
                    logged = true;
                    break;
                }
                Thread.sleep(50);
            }
            assertTrue(logged, "server should log [REJECTED] Malformed handshake; logs=" + logBuffer);
        }
    }

    @Test
    @DisplayName("server rejects a malformed serialization stream header (non-protocol peer) as [REJECTED], not [ERROR]")
    @Timeout(value = 5, unit = TimeUnit.SECONDS)
    void rejectsMalformedStreamHeader() throws Exception {
        // Peer não-protocolo (ex.: port scanner): bytes que NÃO formam o STREAM_HEADER
        // do ObjectInputStream. O construtor do OIS em initializeStreams lança
        // StreamCorruptedException ("invalid stream header"); run() a classifica como
        // [REJECTED] quieto, não [ERROR] Unexpected — consistente com os demais peers
        // malformados (readHandshake). Escreve bytes crus (não um OOS, que emitiria
        // um STREAM_HEADER válido).
        try (Socket socket = new Socket("localhost", port)) {
            socket.setSoTimeout(3000);
            OutputStream raw = socket.getOutputStream();
            raw.write(new byte[]{0, 1, 2, 3, 4, 5, 6, 7}); // magic != 0xACED → StreamCorruptedException
            raw.flush();

            long deadline = System.currentTimeMillis() + 3000;
            boolean rejected = false;
            while (System.currentTimeMillis() < deadline) {
                if (logBuffer.stream().anyMatch(
                        l -> l.contains("REJECTED") && l.contains("Malformed serialization stream"))) {
                    rejected = true;
                    break;
                }
                Thread.sleep(50);
            }
            assertTrue(rejected,
                    "malformed OIS header must be logged as [REJECTED] Malformed serialization stream; logs="
                            + logBuffer);
            assertTrue(logBuffer.stream().noneMatch(l -> l.contains("Unexpected error")),
                    "a malformed header must NOT be logged as [ERROR] Unexpected; logs=" + logBuffer);
        }
    }

}
