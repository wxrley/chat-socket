package com.wxrley.server;

import com.wxrley.model.Message;
import com.wxrley.model.User;

import java.io.EOFException;
import java.io.IOException;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.net.Socket;
import java.net.SocketException;
import java.net.SocketTimeoutException;

/**
 * Cliente simulado dos testes do servidor — socket bruto + {@code ObjectStream}s
 * na ordem do protocolo, para forjar payloads que um {@code Connection} legítimo
 * nunca produziria. Fonte ÚNICA compartilhada por {@link ClientHandlerSecurityTest}
 * e {@link ServerLifecycleIntegrationTest} — uma cópia por suíte divergiria no
 * tratamento de exceção do {@link #drainQuietly} (tolerar ou não EOF/SocketException),
 * e é esse drift que o single-source evita.
 */
final class FakeClient implements AutoCloseable {

    /**
     * Janela de silêncio que define "nada mais pendente" para {@link #drainQuietly()}.
     * Fonte única das suítes de servidor, que também a usam como SoTimeout próprio ao
     * varrer TODOS os frames de uma asserção negativa.
     */
    static final int DRAIN_QUIET_MILLIS = 400;

    final Socket socket;
    final ObjectOutputStream out;
    final ObjectInputStream in;

    private FakeClient(Socket socket, ObjectOutputStream out, ObjectInputStream in) {
        this.socket = socket;
        this.out = out;
        this.in = in;
    }

    /** Conecta e envia o handshake (User + flag isReconnection) na ordem esperada por {@link ClientHandler}. */
    static FakeClient connect(int port, String userName, boolean isReconnection) throws IOException {
        Socket socket = new Socket("localhost", port);
        socket.setSoTimeout(3000);
        ObjectOutputStream out = new ObjectOutputStream(socket.getOutputStream());
        out.flush();
        ObjectInputStream in = new ObjectInputStream(socket.getInputStream());
        out.writeObject(new User(userName));
        out.flush();
        out.reset();
        out.writeObject(isReconnection);
        out.flush();
        out.reset();
        return new FakeClient(socket, out, in);
    }

    Message readMessage() throws IOException {
        try {
            return (Message) in.readObject();
        } catch (ClassNotFoundException e) {
            throw new IOException("protocol error", e);
        }
    }

    void send(Message message) throws IOException {
        out.writeObject(message);
        out.flush();
        out.reset();
    }

    /** Envia objeto qualquer (não necessariamente Message) — forja payloads não-protocolo. */
    void sendRaw(Object obj) throws IOException {
        out.writeObject(obj);
        out.flush();
        out.reset();
    }

    /**
     * Drena tudo o que estiver pendente até passar {@link #DRAIN_QUIET_MILLIS} sem
     * novidade. Descarta AUTH_SUCCESS/welcome/broadcasts de setup antes do teste
     * real. Tolera EOF/SocketException (o peer pode fechar durante o drain) e
     * restaura o SoTimeout no {@code finally}, tolerando socket já fechado — um
     * teardown best-effort no espírito do drop-and-continue do projeto (cf.
     * {@code IoUtils.closeQuietly}).
     */
    void drainQuietly() throws IOException {
        int previousTimeout = socket.getSoTimeout();
        socket.setSoTimeout(DRAIN_QUIET_MILLIS);
        try {
            while (true) {
                in.readObject();
            }
        } catch (SocketTimeoutException | EOFException | SocketException expected) {
        } catch (ClassNotFoundException e) {
            throw new IOException("protocol error during drain", e);
        } finally {
            try {
                socket.setSoTimeout(previousTimeout);
            } catch (SocketException ignored) {
            }
        }
    }

    @Override
    public void close() {
        try { out.close(); } catch (IOException ignored) {}
        try { in.close(); } catch (IOException ignored) {}
        try { socket.close(); } catch (IOException ignored) {}
    }
}
