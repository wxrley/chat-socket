package com.wxrley.client;

import com.wxrley.config.Config;
import com.wxrley.enums.ConnectionStatus;
import com.wxrley.enums.MessageType;
import com.wxrley.model.Message;
import com.wxrley.model.User;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * SOAK do ciclo de reconexão do {@link Connection} — {@code @Tag("stress")}.
 *
 * EXCLUÍDO do {@code mvn test} default (ver {@code pom.xml}); roda sob demanda com
 * {@code mvn -Pstress test}. Escala via {@code -Dstress.reconnect.cycles}.
 *
 * Um fake server aceita+autentica e DERRUBA repetidamente, por {@code cycles} vezes,
 * e então mantém uma conexão estável. Cada queda deve produzir
 * {@code DISCONNECTED → RECONNECTED} — prova de que o {@code reconnectLock} serializa
 * e o listener é respawnado a cada reconexão, SEM ficar preso — um gate que descartasse
 * a reconexão concorrente deixaria o listener morto e a sessão presa em DISCONNECTED.
 * Liveness é o oráculo:
 * um listener preso = ausência de RECONNECTED = {@code @Timeout}. Após {@link Connection#close()},
 * nenhum status novo e {@link Connection#send} falha — encerramento limpo, sem leak de listener.
 *
 * Versão soak do {@code ConnectionIntegrationTest.multipleReconnectsAllSucceed} (que faz 2 ciclos).
 */
@Tag("stress")
@DisplayName("Connection reconnect soak (client)")
class ConnectionReconnectSoakTest {

    private ServerSocket fakeServer;
    private Thread serverThread;
    private Connection connection;

    @AfterEach
    void teardown() throws Exception {
        if (connection != null) connection.close();
        if (fakeServer != null && !fakeServer.isClosed()) fakeServer.close();
        if (serverThread != null) serverThread.interrupt();
    }

    @Test
    @DisplayName("S5: many consecutive server drops each yield DISCONNECTED -> RECONNECTED (no stuck listener)")
    @Timeout(value = 300, unit = TimeUnit.SECONDS)
    void repeatedDropsAlwaysReconnect() throws Exception {
        int cycles = Integer.getInteger("stress.reconnect.cycles", 6);
        fakeServer = new ServerSocket(0);

        serverThread = Thread.ofVirtual().start(() -> {
            try {
                // 'cycles' conexões que caem (close ao sair do try → cliente vê EOF).
                for (int i = 0; i < cycles; i++) {
                    try (Socket socket = fakeServer.accept();
                         ObjectOutputStream out = new ObjectOutputStream(socket.getOutputStream());
                         ObjectInputStream in = new ObjectInputStream(socket.getInputStream())) {
                        FakeServer.consumeHandshake(in);
                        FakeServer.writeMessage(out, "Authenticated.", MessageType.AUTH_SUCCESS);
                        if (i == 0) {
                            FakeServer.writeMessage(out, "welcome", MessageType.SYSTEM); // só 1ª conexão
                        }
                        Thread.sleep(150); // janela p/ o listener iniciar antes da queda
                    }
                }
                // Conexão final ESTÁVEL: mantém viva até o teardown (close() do teste encerra limpo).
                try (Socket socket = fakeServer.accept();
                     ObjectOutputStream out = new ObjectOutputStream(socket.getOutputStream());
                     ObjectInputStream in = new ObjectInputStream(socket.getInputStream())) {
                    FakeServer.consumeHandshake(in);
                    FakeServer.writeMessage(out, "Authenticated.", MessageType.AUTH_SUCCESS);
                    Thread.sleep(60_000);
                }
            } catch (Exception ignored) {
            }
        });

        BlockingQueue<ConnectionStatus> statuses = new LinkedBlockingQueue<>();
        connection = new Connection();
        connection.connect("localhost", fakeServer.getLocalPort(), new User("tester"));
        connection.setCallbacks(m -> { }, statuses::offer);

        // Cada queda → DISCONNECTED; cada reconexão bem-sucedida → RECONNECTED.
        long budget = Config.RECONNECTION_DELAY_MS + 8000L;
        for (int i = 0; i < cycles; i++) {
            assertEquals(ConnectionStatus.DISCONNECTED, statuses.poll(budget, TimeUnit.MILLISECONDS),
                    "cycle " + (i + 1) + "/" + cycles + ": expected DISCONNECTED after the server drop");
            assertEquals(ConnectionStatus.RECONNECTED, statuses.poll(budget, TimeUnit.MILLISECONDS),
                    "cycle " + (i + 1) + "/" + cycles + ": expected RECONNECTED — listener stuck if the "
                            + "reconnect serialization/respawn invariant regressed");
        }

        // Agora a sessão está estável. Encerramento limpo:
        connection.close();
        assertFalse(connection.isConnected(), "connection must report closed after close()");
        assertThrows(IOException.class,
                () -> connection.send(new Message(new User("tester"), "after-close", MessageType.CHAT)),
                "send() after close() must fail cleanly (IOException), not NPE");
        assertNull(statuses.poll(1, TimeUnit.SECONDS),
                "no status event must be emitted after close() — clean shutdown, no stuck/leaked listener");
    }
}
