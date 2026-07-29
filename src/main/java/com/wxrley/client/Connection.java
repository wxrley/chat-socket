package com.wxrley.client;

import com.wxrley.config.Config;
import com.wxrley.enums.ConnectionStatus;
import com.wxrley.enums.MessageType;
import com.wxrley.exception.AuthenticationException;
import com.wxrley.model.Message;
import com.wxrley.model.User;
import com.wxrley.utils.IoUtils;
import com.wxrley.utils.UncaughtLogger;

import java.io.IOException;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.Objects;
import java.util.function.Consumer;

/**
 * Conexão TCP do cliente — autentica, envia e reconecta em background.
 *
 * Lifecycle: {@link #connect(String, int, User)} → {@link #setCallbacks}
 * → {@link #send(Message)} → {@link #close()}.
 *
 * Virtual thread única ({@code chat-listener}) para escuta; a reconexão roda
 * nela mesma (invocada de {@link #listenForMessages}) e, no sucesso, spawna
 * um novo listener — não há thread dedicada de reconexão. FX Thread nunca
 * bloqueia em I/O.
 *
 * Single-session: cada instância faz UM connect na vida — reconexão automática
 * usa {@link #connectToServer()} interno, não {@link #connect}.
 *
 * @see LoginController
 * @see ChatController
 */
public class Connection {

    /**
     * Volatile: {@link #close()} faz snapshot e fecha o socket FORA do {@link #ioLock}
     * para desbloquear virtual thread presa em {@code socket.connect()}
     * ou {@code readObject()}. {@link Socket#close()} é documentado garantindo
     * {@link java.net.SocketException} em thread bloqueada no socket.
     * Sem volatile, JLS §17.4.5 permite leitura stale do snapshot.
     */
    private volatile Socket socket;
    private ObjectOutputStream output;
    /**
     * Volatile: único stream lido fora do {@link #ioLock} — {@link #listenForMessages}
     * faz {@code readObject} sem adquiri-lo enquanto {@link #closeResources}
     * (sob o lock) pode setá-lo para {@code null}. Sem volatile, NPE silencioso
     * escaparia ao catch de {@code IOException}/{@code ClassNotFoundException}
     * e mataria a virtual thread sem disparar reconexão.
     *
     * {@link #output} não precisa volatile — acessos só sob o {@link #ioLock}, em
     * {@link #send}, {@link #connectToServer} e {@link #closeResources}.
     */
    private volatile ObjectInputStream input;

    private String serverIp;
    private int serverPort;
    private User user;

    /** Buffer de mensagens/status — encapsula entrega assíncrona (Facade + SRP). */
    private final MessageBuffer buffer = new MessageBuffer();

    private volatile boolean shouldReconnect = true;
    private volatile boolean isAuthenticationError = false;
    private volatile boolean isFirstConnection = true;

    /**
     * Serializa chamadas concorrentes de {@link #reconnect}: a reconexão #2 espera a #1
     * terminar e então re-checa o estado. A espera é o ponto — um gate que apenas
     * descartasse a #2 (bail-out por CAS, sem esperar) deixaria a sessão presa em
     * DISCONNECTED sem retry, porque o listener spawnado pela #1 pode morrer antes de
     * a #1 liberar o gate e ninguém tentaria de novo.
     *
     * Distinto do {@link #ioLock} de propósito: este é segurado através do
     * {@code sleep} de {@link Config#RECONNECTION_DELAY_MS} entre tentativas, e
     * unificar os dois faria um {@link #send} — ou o {@link #close} do fechamento da
     * janela — esperar esse intervalo inteiro. A espera não custa carrier pelo mesmo
     * motivo do {@link #ioLock}: a virtual thread desmonta enquanto dorme.
     */
    private final Object reconnectLock = new Object();

    /**
     * Exclusão mútua sobre os recursos de I/O da sessão: {@link #socket},
     * {@link #input}, {@link #output} e o flag {@link #connected}. Adquirido por
     * {@link #send}, {@link #connectToServer} e {@link #closeResources} — os helpers
     * de fase ({@link #openSocket}, {@link #sendHandshake}, {@link #readAuthResponse},
     * {@link #readWelcomeOrEmitReconnected}) já rodam sob ele, por serem chamados
     * exclusivamente de {@code connectToServer}, e por isso não o adquirem de novo.
     *
     * Os três métodos seguram este monitor ATRAVÉS de I/O bloqueante — o
     * {@code connect()} e os {@code readObject} do handshake, o {@code flush} do
     * envio. Isso não custa uma carrier: no JDK 25 a virtual thread bloqueada
     * dentro de um {@code synchronized} desmonta do carrier enquanto espera
     * (JEP 491), e o scheduler segue livre para rodar as outras.
     *
     * Monitor dedicado em vez de {@code this}: o lock fica privado à instância e
     * ninguém de fora consegue sincronizar nele. É REENTRANTE
     * ({@code connectToServer} chama {@code closeResources}, ambos sob ele) e é
     * NÃO-JUSTO — a ordem de entrada é indefinida —, e é por isso que a ordem FIFO
     * de envio cabe à fila única de {@code ChatController}, não a este monitor.
     *
     * Ordem de aquisição contra {@link #reconnectLock}: sempre reconnectLock → ioLock,
     * porque {@link #reconnect} adquire o seu e só então chama
     * {@code connectToServer}. A aresta inversa não existe — nenhum caminho sob este
     * monitor chama {@code reconnect} —, logo não há ciclo.
     */
    private final Object ioLock = new Object();

    /**
     * Sinaliza {@link #close} em andamento. Lido por {@link #openSocket}
     * imediatamente após publicar o {@code socket} no campo volátil —
     * sem essa checagem, {@link #close} pode snapshot ANTES da atribuição,
     * fechar o socket antigo (no-op) e deixar o novo {@code connect()}
     * bloqueando até {@link Config#CONNECTION_TIMEOUT_MS}.
     */
    private volatile boolean closeRequested = false;

    /**
     * Snapshot do estado de sessão para leitores fora do {@link #ioLock}.
     * Atualizado por {@link #connectToServer} (true) e {@link #closeResources}
     * (false), ambos sob o lock. {@link #isConnected()} lê sem adquiri-lo para
     * que a FX Thread não fique presa atrás de I/O bloqueante; aceita-se
     * leitura eventualmente stale — antes de qualquer escrita {@link #send}
     * revalida socket/output sob o lock via {@code checkConnection}, então
     * um envio nunca prossegue sobre um stream já fechado mesmo que
     * {@link #isConnected()} tenha lido um {@code connected} obsoleto.
     */
    private volatile boolean connected = false;

    /**
     * Estabelece conexão e inicia escuta. Callbacks são registrados depois
     * via {@link #setCallbacks} — mensagens recebidas no intervalo ficam no
     * {@link MessageBuffer} e são drenadas no registro.
     *
     * Single-session: cada instância faz UM connect na vida. O caller
     * ({@code LoginController.connectAsync}) já cria {@code new Connection()}
     * por tentativa de login; o guard explicita o contrato e bloqueia uso
     * indevido — sem ele, um segundo {@code connect()} abriria sessão paralela,
     * o listener antigo leria de socket reciclado e dispararia reconnect em
     * loop contra o novo (corrupção de leitura garantida). Reconexão automática
     * usa {@link #connectToServer} interno, não este método.
     *
     * @param ip   host de destino — literal IPv4/IPv6 ou {@code "localhost"}
     * @param port porta TCP do servidor, em [1, 65535]
     * @param user identidade da sessão; a MESMA instância segue para o {@code ChatController}
     * @throws AuthenticationException   se o username já estiver em uso
     * @throws IOException               se houver falha de rede ou timeout no handshake
     * @throws IllegalStateException     se a instância já conectou ou foi fechada —
     *                                   cada {@code Connection} é single-session
     * @throws IllegalArgumentException  se {@code port} estiver fora de [1, 65535]
     * @throws NullPointerException      se {@code ip} ou {@code user} for {@code null}
     */
    public void connect(String ip, int port, User user) throws IOException, AuthenticationException {
        // Mensagens discriminadas por estado (Effective Java Item 75): identificar
        // se o caller reusou após close() ou chamou connect() duas vezes muda
        // o diagnóstico no log do operador.
        if (connected) {
            throw new IllegalStateException(
                    "Connection is single-session: connect() already invoked on this instance");
        }
        if (closeRequested) {
            throw new IllegalStateException(
                    "Connection has been closed: create a new instance to reconnect");
        }

        // Effective Java Item 49: valida todos os parâmetros ANTES de mutar
        // estado — falha de validação não deve deixar a instância parcialmente
        // inicializada (ex.: serverIp setado mas serverPort rejeitado).
        Objects.requireNonNull(ip, "ip");
        Objects.requireNonNull(user, "user");
        // RFC 793 + IANA: 1–65535. 0 é "ephemeral assignment", não destino válido.
        // Sem este check, IllegalArgumentException sairia fundo em InetSocketAddress
        // e LoginController reportaria como "Network Error" genérico.
        if (port < 1 || port > 65535) {
            throw new IllegalArgumentException("port out of range [1, 65535]: " + port);
        }

        this.serverIp = ip;
        this.serverPort = port;
        this.user = user;

        connectToServer();
        startListening();
    }

    /**
     * Registra callbacks de mensagens e status. Delega a
     * {@link MessageBuffer#setCallbacks} — todo o buffering acontece lá.
     *
     * Chamado por {@code LoginController.loadChatScreen}.
     *
     * @param onMessage consumidor de cada mensagem entregue pelo buffer
     * @param onStatus  consumidor de cada {@link ConnectionStatus} publicado
     * @throws NullPointerException se {@code onMessage} ou {@code onStatus} for {@code null}
     */
    public void setCallbacks(Consumer<Message> onMessage, Consumer<ConnectionStatus> onStatus) {
        buffer.setCallbacks(onMessage, onStatus);
    }

    /**
     * Envia uma mensagem ao servidor.
     * O {@link #ioLock} exclui escritas simultâneas no {@code ObjectOutputStream} —
     * que não é thread-safe — e o teardown concorrente de {@link #closeResources}.
     *
     * Chamado por {@code ChatController.processSendQueue}.
     *
     * O lock cobre o {@code flush()} bloqueante, e tem de cobrir: soltá-lo antes de o
     * frame sair permitiria outra escrita intercalar bytes no mesmo stream. O custo é
     * head-of-line — num socket meio-morto (sem RST, janela TCP cheia)
     * {@link #closeResources}/{@link #connectToServer} esperam atrás do envio até o
     * write estourar no kernel, atrasando a detecção de queda. É tolerável porque
     * (a) só a única {@code chat-send} chama {@code send}, então não há contenção real
     * de escrita, e (b) {@link #close} fecha o socket FORA do lock, quebrando qualquer
     * stall imediatamente no fechamento da janela. O que a espera não custa é o
     * carrier: a virtual thread bloqueada no monitor desmonta em vez de pinar.
     *
     * A validação do argumento fica FORA do lock — falhar cedo não precisa de
     * exclusão mútua, e mantê-la fora encurta a seção crítica.
     *
     * @param message mensagem a enviar; não pode ser {@code null}
     * @throws IOException se a conexão estiver encerrada ou ocorrer erro de I/O
     */
    public void send(Message message) throws IOException {
        Objects.requireNonNull(message, "message");

        synchronized (ioLock) {
            if (!checkConnection()) {
                throw new IOException("Not connected to the server");
            }

            IoUtils.writeFramed(output, message);
        }
    }

    /**
     * Retorna {@code true} se houve handshake bem-sucedido sem fechamento posterior.
     *
     * Leitura volatile sem lock para não bloquear a FX Thread atrás de um
     * handshake de reconexão em andamento.
     *
     * Chamado por {@code ChatController.onSend} como pré-check antes do enqueue.
     *
     * @return {@code true} se a sessão está conectada
     */
    public boolean isConnected() {
        return connected;
    }

    /**
     * Encerra a conexão permanentemente — suprime reconexão automática.
     * Chamado por {@code ChatController.shutdown} (handler de onCloseRequest
     * registrado em {@code ChatController.setStage}) e por
     * {@code LoginController.loadChatScreen} (falha pós-conexão).
     *
     * Síncrono — quando retorna, recursos estão liberados (convenção
     * {@link java.io.Closeable#close()}).
     *
     * Snapshot + {@link Socket#close()} FORA do {@link #ioLock}, antes de adquiri-lo:
     * necessário para desbloquear a virtual thread de reconexão
     * presa em {@code Socket.connect} ou {@code readObject}. Sem isso,
     * {@link #closeResources} ficaria presa atrás do lock
     * segurado por {@link #connectToServer} até {@link Config#CONNECTION_TIMEOUT_MS}
     * — congelando a FX Thread no fechamento da janela durante reconexão. O
     * monitor não dispensa essa dança: quem espera por ele desmonta o carrier em vez
     * de piná-lo, mas continua esperando — o que quebra o stall é o socket fechado.
     *
     * {@link Socket#close()} é idempotente — o close duplicado em
     * {@link #closeResources} é seguro.
     */
    public void close() {
        shouldReconnect = false;
        // closeRequested DEVE preceder o snapshot — mesmo que openSocket ainda
        // não tenha publicado seu socket, o check pós-publicação verá true
        // e abortará antes do connect() bloqueante.
        closeRequested = true;

        Socket snapshot = socket;
        if (snapshot != null && !snapshot.isClosed()) {
            try {
                snapshot.close();
            } catch (IOException ignored) {
            }
        }

        closeResources();
    }

    /**
     * Orquestra a conexão completa nas fases 1–4 dos helpers privados:
     * {@link #openSocket}, {@link #sendHandshake}, {@link #readAuthResponse},
     * {@link #readWelcomeOrEmitReconnected}.
     * Chamado por {@link #connect} (conexão inicial) e {@link #reconnect} (após queda).
     *
     * O {@link #ioLock} evita que {@link #reconnect} e {@link #closeResources}
     * operem nos streams simultaneamente em threads diferentes. Como os
     * helpers privados são chamados exclusivamente daqui, todos rodam sob
     * ele — não o adquirem de novo.
     *
     * É a maior janela de posse do lock no cliente: ele é mantido através de I/O
     * BLOQUEANTE — o {@code s.connect()} de {@link #openSocket} e os
     * {@code readObject} do handshake (incluindo o read implícito do header pelo
     * construtor do {@link ObjectInputStream}), cada fase limitada por
     * {@link Config#CONNECTION_TIMEOUT_MS}, até ~4× no pior caso da primeira conexão
     * (connect + header + AUTH + welcome). A virtual thread desmonta do carrier
     * durante essas esperas em vez de piná-lo (ver o Javadoc de {@link #ioLock}).
     * O que a posse longa custa é o pretendido: {@link #send} e {@link #closeResources} esperam o
     * handshake terminar — e {@link #close} continua fechando o socket FORA do lock,
     * fazendo o {@code connect}/{@code readObject} estourar {@code SocketException}
     * imediato em vez de consumir o timeout inteiro.
     *
     * Em caso de falha parcial (timeout durante handshake, erro de I/O após
     * {@code new Socket()}), o catch libera os recursos abertos antes de
     * propagar — sem isso, o {@link Socket} criado vazaria.
     *
     * @throws AuthenticationException se o username já estiver em uso
     * @throws IOException             se houver falha de rede, timeout no handshake
     *                                 ou tipo de mensagem desconhecido no protocolo
     */
    private void connectToServer() throws IOException, AuthenticationException {
        synchronized (ioLock) {
            try {
                closeResources();
                openSocket();
                sendHandshake();
                readAuthResponse();
                readWelcomeOrEmitReconnected();

                // Timeout 0 só após handshake — listener usa read bloqueante sem
                // deadline durante a sessão; socket.close() é o canal de cancelamento.
                socket.setSoTimeout(0);
                isFirstConnection = false;
                connected = true;
            } catch (ClassNotFoundException e) {
                closeResources();
                throw new IOException("Protocol error: unknown message type", e);
            } catch (IOException | AuthenticationException e) {
                closeResources();
                throw e;
            }
        }
    }

    /**
     * Fase 1 — abre socket TCP, configura flags e materializa ObjectStreams.
     *
     * {@code setSoTimeout} é aplicado ANTES do {@link ObjectInputStream}: o
     * construtor bloqueia lendo o STREAM_HEADER do peer — comportamento do próprio
     * {@link ObjectInputStream#ObjectInputStream(java.io.InputStream)}, não do
     * {@code setSoTimeout}.
     * O timeout precisa preceder a construção porque a opção
     * {@link Socket#setSoTimeout(int)} só tem efeito se habilitada ANTES da
     * operação bloqueante. Sem timeout aqui, um servidor que aceitou TCP mas
     * nunca criou seu OOS travaria indefinidamente.
     *
     * {@link Config#WIRE_FILTER} aplicado logo após — barra desserialização
     * fora da whitelist ANTES do construtor de um payload malicioso rodar.
     *
     * Ordering volatile + check de {@link #closeRequested}: a atribuição
     * {@code socket = s} acontece ANTES do {@code connect()} bloqueante e
     * a leitura de {@code closeRequested} ANTES de chamar {@code connect}.
     * Combinado com a escrita de {@code closeRequested=true} em {@link #close}
     * (que precede o snapshot de {@code socket}), isso garante:
     * (a) se {@code close()} rodar ANTES de openSocket atribuir, o check aqui
     *     vê {@code true} e aborta sem bloquear;
     * (b) se {@code close()} rodar DEPOIS, seu snapshot vê o novo {@code s}
     *     e o fecha, fazendo {@code connect} abaixo lançar SocketException
     *     imediato em vez de esperar {@link Config#CONNECTION_TIMEOUT_MS}.
     */
    private void openSocket() throws IOException {
        Socket s = new Socket();
        s.setTcpNoDelay(true);
        s.setKeepAlive(true);

        socket = s;
        if (closeRequested) {
            // close() já rodou — talvez nem viu 's' no snapshot. Fecha 's' aqui
            // (ainda detemos a referência local) e aborta antes do connect bloquear.
            try { s.close(); } catch (IOException ignored) {}
            throw new IOException("Connection closed before openSocket completed");
        }

        s.connect(new InetSocketAddress(serverIp, serverPort), Config.CONNECTION_TIMEOUT_MS);
        s.setSoTimeout(Config.CONNECTION_TIMEOUT_MS);

        output = new ObjectOutputStream(s.getOutputStream());
        input = new ObjectInputStream(s.getInputStream());
        input.setObjectInputFilter(Config.WIRE_FILTER);
    }

    /** Fase 2 — envia {@link User} e flag de reconexão. {@code ClientHandler.readHandshake} lê nessa ordem. */
    private void sendHandshake() throws IOException {
        IoUtils.writeFramed(output, user);
        IoUtils.writeFramed(output, !isFirstConnection);
    }

    /**
     * Fase 3 — lê resposta de autenticação.
     * AUTH_ERROR → marca {@code isAuthenticationError}, zera {@code shouldReconnect}
     * para impedir {@link #reconnect} de insistir, propaga {@link AuthenticationException}.
     * Qualquer tipo ≠ AUTH_SUCCESS é tratado como protocolo inválido — defesa
     * contra regressão server-side que esqueça de enviar AUTH_SUCCESS antes do welcome.
     *
     * {@code instanceof} ao invés de cast direto: payload fora do tipo esperado
     * lança {@link IOException} explícito ao invés de {@code ClassCastException}
     * (RuntimeException). Sem este check, o ClassCastException escaparia o
     * try/catch de {@link #connectToServer} (que cobre só checked exceptions)
     * sem chamar {@link #closeResources} — socket leak. Mesmo padrão usado
     * em {@code ClientHandler.readHandshake}.
     */
    private void readAuthResponse() throws IOException, ClassNotFoundException, AuthenticationException {
        Object payload = input.readObject();
        if (!(payload instanceof Message response)) {
            throw new IOException("Protocol error: expected Message in handshake response, got "
                    + (payload == null ? "null" : payload.getClass().getName()));
        }
        MessageType type = response.type();
        if (type == MessageType.AUTH_ERROR) {
            isAuthenticationError = true;
            shouldReconnect = false;
            throw new AuthenticationException(response.content());
        }
        if (type != MessageType.AUTH_SUCCESS) {
            throw new IOException("Unexpected handshake response type: " + type);
        }
        isAuthenticationError = false;
    }

    /**
     * Fase 4 — primeira conexão lê welcome e bufferiza via
     * {@link MessageBuffer#offerSilent}; reconexão emite RECONNECTED via
     * {@link MessageBuffer#emitStatus}. Servidor não envia welcome em reconexão.
     *
     * {@code instanceof} ao invés de cast direto pelo mesmo motivo de
     * {@link #readAuthResponse}: payload errado vira {@link IOException}
     * limpo, com {@link #closeResources} disparado pelo catch de
     * {@link #connectToServer}.
     */
    private void readWelcomeOrEmitReconnected() throws IOException, ClassNotFoundException {
        if (isFirstConnection) {
            Object payload = input.readObject();
            if (!(payload instanceof Message welcome)) {
                throw new IOException("Protocol error: expected Message in welcome payload, got "
                        + (payload == null ? "null" : payload.getClass().getName()));
            }
            buffer.offerSilent(welcome);
        } else {
            buffer.emitStatus(ConnectionStatus.RECONNECTED);
        }
    }

    /**
     * Spawna a virtual thread que executa {@link #listenForMessages}.
     * Chamado por {@link #connect} e {@link #reconnect} — sempre após
     * {@link #connectToServer} ter atribuído streams válidos.
     */
    private void startListening() {
        Thread.ofVirtual()
                .name("chat-listener")
                .uncaughtExceptionHandler(UncaughtLogger::log)
                .start(this::listenForMessages);
    }

    /**
     * Loop de escuta — virtual thread spawnada por {@link #startListening}.
     * Cada mensagem é delegada a {@link MessageBuffer#offer}; I/O exception
     * é interpretada como queda → dispara {@link #reconnect} e sai do loop
     * (o reconnect bem-sucedido spawna novo listener via {@link #startListening}).
     *
     * Snapshot do {@code input} antes do read: sem isso, uma chamada de
     * {@link #close} entre o while-check e o {@code readObject} poderia zerar
     * o campo {@code input} — a leitura veria {@code null} e dispararia NPE
     * FORA do catch externo (que só cobre IOException/ClassNotFoundException),
     * matando a virtual thread via uncaughtHandler sem reconnect.
     *
     * Catch interno para {@code IllegalArgumentException}/{@code NullPointerException}:
     * canonical constructor de {@link Message}/{@link User} (JEP 359) rejeita
     * campos null/blank na desserialização — payload forjado dispararia
     * runtime exception. Sem este catch dedicado, a exception escaparia ao
     * catch externo (que NÃO cobre runtime), mataria o listener via
     * uncaughtHandler sem fechar streams nem disparar reconnect. Drop + continue
     * mantém a sessão viva contra payloads que servidor legítimo nunca emite.
     *
     * Check {@code instanceof Message}: cast direto lançaria ClassCastException
     * (RuntimeException) com o mesmo problema acima — drop + continue.
     */
    private void listenForMessages() {
        while (shouldReconnect) {
            ObjectInputStream inputSnapshot = input;
            if (inputSnapshot == null) break;
            try {
                Object payload;
                try {
                    payload = inputSnapshot.readObject();
                } catch (IllegalArgumentException | NullPointerException e) {
                    logDropped("malformed payload: " + e.getMessage());
                    continue;
                }
                if (!(payload instanceof Message message)) {
                    logDropped("non-Message payload: "
                            + (payload == null ? "null" : payload.getClass().getName()));
                    continue;
                }
                buffer.offer(message);
            } catch (IOException | ClassNotFoundException ignored) {
                if (shouldReconnect && !isAuthenticationError) {
                    notifyDisconnected();
                    reconnect();
                    break;
                }
            }
        }
    }

    /**
     * Loga em {@code System.err} um payload descartado pelo {@link #listenForMessages}.
     *
     * Mesmo sink e mesma forma do {@code [ERROR]} de {@link UncaughtLogger#format} —
     * {@code [TAG] thread: detalhe} —, para que as duas origens de diagnóstico do
     * cliente leiam igual e a linha sozinha diga de qual thread veio. A tag é
     * {@code [WARN]} e não {@code [ERROR]} porque drop-and-continue não derruba a
     * sessão: o payload morre, o listener segue.
     *
     * @param detail o que foi descartado e por quê, já formatado pelo caller
     */
    private static void logDropped(String detail) {
        System.err.println("[WARN] " + Thread.currentThread().getName() + ": dropping " + detail);
    }

    /**
     * Emite DISCONNECTED e fecha streams. Chamado por {@link #listenForMessages}
     * antes do {@link #reconnect} — libera o socket morto antes de tentar novo.
     */
    private void notifyDisconnected() {
        buffer.emitStatus(ConnectionStatus.DISCONNECTED);
        closeResources();
    }

    /**
     * Tenta reconectar até {@link Config#MAX_RECONNECTION_ATTEMPTS} vezes,
     * com {@link Config#RECONNECTION_DELAY_MS} entre tentativas.
     * Chamado por {@link #listenForMessages} ao detectar queda do socket.
     *
     * Serialização via {@link #reconnectLock}: se a reconexão #2 dispara enquanto a #1
     * está em curso, a #2 espera e re-checa o estado — se {@code connected==true} (#1 deu
     * certo e o listener velho saiu por outra razão), retorna; se ainda desconectado,
     * tenta de novo. Um gate que descartasse a #2 sem esperar deixaria a conexão presa em
     * DISCONNECTED sempre que o listener spawnado pela #1 morresse antes de a #1 liberar
     * o gate.
     *
     * Checks dentro do loop ({@code shouldReconnect} e {@code isAuthenticationError}
     * após cada {@code sleep} e cada {@code connectToServer} bem-sucedido)
     * cobrem o caso de o usuário fechar a janela durante a janela de espera —
     * sem eles, a reconexão completaria e abriria um socket que ninguém fecharia.
     *
     * AUTH_ERROR durante a reconexão (nome tomado por terceiro durante a queda)
     * é definitivo: {@link #readAuthResponse} já zerou {@code shouldReconnect}
     * antes de propagar; emite FAILED para a UI sair de "Reconnecting...".
     */
    private void reconnect() {
        synchronized (reconnectLock) {
            // Re-check pós-aquisição: outro reconnect pode ter restabelecido a
            // sessão enquanto esta thread esperava no monitor — o listener velho
            // já saiu por break, o listener novo está vivo. Sem este check,
            // dispararíamos reconnect espúrio que fecharia sessão saudável.
            if (connected || !shouldReconnect || isAuthenticationError) {
                return;
            }

            for (int attempt = 1; attempt <= Config.MAX_RECONNECTION_ATTEMPTS && shouldReconnect && !isAuthenticationError; attempt++) {
                try {
                    Thread.sleep(Config.RECONNECTION_DELAY_MS);

                    if (!shouldReconnect || isAuthenticationError) return;

                    connectToServer();

                    if (!shouldReconnect) {
                        closeResources();
                        return;
                    }

                    startListening();
                    return;
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                    return;
                } catch (AuthenticationException ignored) {
                    buffer.emitStatus(ConnectionStatus.FAILED);
                    return;
                } catch (IOException ignored) {
                    // Tentativa falhou — loop continua até esgotar MAX_RECONNECTION_ATTEMPTS.
                }
            }

            if (shouldReconnect) {
                buffer.emitStatus(ConnectionStatus.FAILED);
            }
            shouldReconnect = false;
        }
    }

    /**
     * Gatekeeper de {@link #send}.
     * Checagem composta — só {@code socket != null} é frágil porque
     * {@link #connectToServer} pode falhar entre {@code new Socket()} e
     * a construção do {@link ObjectOutputStream}, deixando socket válido
     * mas output nulo. NPE precisa virar IOException explícito aqui em
     * vez de explodir em {@code output.writeObject}.
     */
    private boolean checkConnection() {
        return socket != null && !socket.isClosed() && output != null;
    }

    /**
     * Libera os recursos de I/O e anula os refs. Sob o {@link #ioLock}, contra
     * {@link #close} e {@link #reconnect} concorrentes. Reentrante quando chamado de
     * dentro de {@link #connectToServer}, que já detém o lock.
     *
     * Fecha APENAS o {@code socket} — nunca os {@code ObjectStream}s. No caminho
     * {@link #close} (chamado da FX/shutdown thread) a {@code chat-listener} pode
     * estar em {@code readObject} sobre o {@code input} FORA do lock; como
     * {@code ObjectInputStream} não é thread-safe, fechá-lo aqui correria com essa
     * leitura. Fechar o socket resolve sem corrida: desbloqueia o read (que sai por
     * exceção) e fecha os streams subjacentes, liberando o FD — os wrappers OOS/OIS
     * não seguram outro recurso e são coletados pelo GC após o null. O {@code output}
     * já seria seguro ({@link #send} e este método rodam ambos sob o {@link #ioLock}),
     * mas fechar só o socket cobre os dois streams e espelha o teardown do servidor
     * em {@code ClientHandler.disconnect}. Os demais chamadores
     * ({@link #connectToServer}, {@link #notifyDisconnected}, {@link #reconnect})
     * rodam na própria thread listener, sem essa corrida. O null dos refs é mantido:
     * habilita o re-{@code openSocket} desta instância, reusada entre reconexões.
     */
    private void closeResources() {
        synchronized (ioLock) {
            connected = false;
            IoUtils.closeQuietly(socket);

            input = null;
            output = null;
            socket = null;
        }
    }
}
