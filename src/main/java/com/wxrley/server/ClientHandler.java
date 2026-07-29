package com.wxrley.server;

import com.wxrley.config.Config;
import com.wxrley.enums.MessageType;
import com.wxrley.model.Message;
import com.wxrley.model.User;
import com.wxrley.utils.IoUtils;

import java.io.EOFException;
import java.io.IOException;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.io.StreamCorruptedException;
import java.net.Socket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Sessão de um cliente conectado — uma virtual thread por instância, construída
 * e iniciada por {@code Server.acceptLoop} (alcançado a partir de
 * {@link Server#start()}). Autentica, escuta e desconecta.
 *
 * Envio assíncrono via {@link #outbox}: {@link #sendMessage(Message)} enfileira
 * non-blocking e uma virtual thread dedicada drena no socket. Cliente lento
 * NÃO bloqueia broadcast para os demais.
 *
 * A superfície pública é só a criação e o {@link #run()} que a virtual thread executa
 * — {@code run} por contrato de {@link Runnable}. O que o {@link Server} chama de volta
 * ({@link #sendMessage}, {@link #forceDisconnect}) é pacote-privado: é o protocolo
 * interno entre os dois, não superfície para fora de {@code com.wxrley.server}.
 *
 * @see Server
 */
public class ClientHandler implements Runnable {

    private final Socket socket;
    private final Server server;
    private final AtomicBoolean disconnected = new AtomicBoolean(false);
    private final BlockingQueue<Message> outbox = new LinkedBlockingQueue<>(Config.OUTBOX_CAPACITY);

    private ObjectOutputStream output;
    private ObjectInputStream input;
    /**
     * Volatile + write-once. Escrito uma única vez por {@link #authenticate}
     * (handler thread) APÓS {@link Server#addClient} publicar {@code this} no
     * mapa — a publicação via {@code compute()} cria happens-before só para o
     * que foi escrito ANTES do put, não para esta atribuição posterior. É lido
     * por {@link #disconnect(boolean)} a partir de OUTRA thread quando chega via
     * {@link #forceDisconnect} ({@link Server#stop}/eviction last-wins). Sem
     * volatile, JLS §17.4.5 permitiria leitura {@code null} pós-escrita →
     * {@code deregister} e o broadcast "X left." pulados (sessão órfã no mapa)
     * ou NPE espúrio no broadcast CHAT. Nunca reatribuído após {@code authenticate}.
     */
    private volatile User user;
    /**
     * Volatile porque {@link #startSenderThread} escreve (handler thread) e
     * {@link #acknowledgeEarlyDisconnect}/{@link #disconnect(boolean)} leem
     * (handler OU {@link #forceDisconnect} de outra thread). Sem volatile,
     * JLS §17.4.5 permite leitura {@code null} pós-escrita — sender thread vazaria.
     */
    private volatile Thread senderThread;

    /**
     * Cria o handler de uma sessão sobre o socket já aceito.
     *
     * Assume a POSSE do {@code socket}: fechá-lo passa a ser responsabilidade de
     * {@link #disconnect(boolean)}, e o accept loop do {@link Server} conta com isso para
     * não fechar duas vezes nem vazar o FD.
     *
     * @param socket socket já aceito, cuja posse passa a este handler
     * @param server servidor que registra a sessão e recebe os broadcasts
     * @throws NullPointerException se {@code socket} ou {@code server} for {@code null}
     */
    public ClientHandler(Socket socket, Server server) {
        this.socket = Objects.requireNonNull(socket, "socket");
        this.server = Objects.requireNonNull(server, "server");
    }

    /**
     * Entrypoint da virtual thread do cliente — orquestra o ciclo da sessão em fases:
     *
     * 1. {@link #initializeStreams} — timeout de handshake + streams + {@link Config#WIRE_FILTER}
     * 2. {@link #readHandshake} — lê {@code User} + {@code Boolean isReconnection}
     * 3. {@link #authenticate} — valida, registra no {@link Server} e responde AUTH_* (síncrono)
     * 4. {@link #sendWelcomeIfFirstTime} — welcome síncrono ao próprio cliente (1ª conexão), ANTES da sender thread
     * 5. {@code socket.setSoTimeout(0)} — listener loop usa read sem deadline
     * 6. {@link #startSenderThread} — spawn da virtual thread de envio
     * 7. {@link #acknowledgeEarlyDisconnect} — honra disconnect concorrente com {@link Server#stop}
     * 8. {@link #announceJoinIfFirstTime} — "X joined." aos demais (assíncrono, 1ª conexão)
     * 9. {@link #listenForMessages} — loop principal de leitura
     *
     * {@code EOFException}/{@code SocketException} são esperados (cliente desconectou normalmente).
     * {@code SocketTimeoutException} cobre TCP aberto mas handshake nunca completado dentro
     * de {@link Config#CONNECTION_TIMEOUT_MS}. {@code StreamCorruptedException} (header de
     * serialização inválido — peer não-protocolo/port-scan) é logado como {@code [REJECTED]},
     * não {@code [ERROR]}.
     *
     * O {@code finally} sempre chama {@link #disconnect(boolean)} — protegido pelo CAS em
     * {@code disconnected} contra dupla execução em concorrência com {@link #forceDisconnect}.
     */
    @Override
    public void run() {
        try {
            initializeStreams();
            HandshakeRequest request = readHandshake();
            if (request == null) return;
            if (!authenticate(request.user(), request.isReconnection())) return;
            sendWelcomeIfFirstTime(request.isReconnection());
            socket.setSoTimeout(0);
            startSenderThread();
            if (acknowledgeEarlyDisconnect()) return;
            announceJoinIfFirstTime(request.isReconnection());
            listenForMessages();
        } catch (EOFException | SocketException | SocketTimeoutException ignored) {
        } catch (StreamCorruptedException e) {
            // Peer não-protocolo: bytes que não formam um header válido de
            // ObjectInputStream (em initializeStreams) ou stream corrompido durante o
            // handshake (readHandshake). Mesma natureza de "peer malformado" que
            // readHandshake já trata como [REJECTED]; classifica quieto aqui também,
            // em vez de [ERROR] — não é erro do servidor e evita poluir o log com
            // port-scan/cliente não-protocolo. (Subtipo de IOException → precede o
            // catch genérico abaixo.)
            server.log("[REJECTED] Malformed serialization stream from " + socket.getRemoteSocketAddress());
        } catch (IOException | ClassNotFoundException e) {
            server.log("[ERROR] Unexpected error handling client: " + e.getMessage());
        } finally {
            disconnect(false);
        }
    }

    /**
     * Aplica timeout de handshake, cria streams e instala {@link Config#WIRE_FILTER}.
     *
     * {@code setSoTimeout} ANTES do {@link ObjectInputStream}: o construtor
     * bloqueia lendo {@code STREAM_HEADER} do peer; sem timeout, cliente que
     * abriu TCP sem escrever travaria indefinidamente.
     */
    private void initializeStreams() throws IOException {
        socket.setSoTimeout(Config.CONNECTION_TIMEOUT_MS);
        output = new ObjectOutputStream(socket.getOutputStream());
        input = new ObjectInputStream(socket.getInputStream());
        input.setObjectInputFilter(Config.WIRE_FILTER);
    }

    /** Par {@code (User, isReconnection)} do handshake — privado a este handler. */
    private record HandshakeRequest(User user, boolean isReconnection) {}

    /**
     * Lê {@code User} e {@code Boolean isReconnection} nesta ordem.
     * Retorna {@code null} se algum payload não casar com o tipo esperado;
     * caller usa {@code null} como sinal de "abortar sem autenticar".
     *
     * {@code IllegalArgumentException}/{@code NullPointerException} podem
     * escapar do canonical de {@link User} (JEP 359) em payload forjado.
     * Sem este catch, escapariam ao {@code catch} de {@link #run()} (cobre
     * só {@code IOException}/{@code ClassNotFoundException}) e matariam a
     * virtual thread via uncaughtHandler — o log {@code [REJECTED]} se perde.
     */
    private HandshakeRequest readHandshake() throws IOException, ClassNotFoundException {
        Object userPayload;
        Object reconnectionPayload;
        try {
            userPayload = input.readObject();
            reconnectionPayload = input.readObject();
        } catch (IllegalArgumentException | NullPointerException e) {
            server.log("[REJECTED] Malformed handshake from "
                    + socket.getRemoteSocketAddress() + " (" + e.getMessage() + ")");
            return null;
        }
        if (!(userPayload instanceof User requestedUser)
                || !(reconnectionPayload instanceof Boolean isReconnection)) {
            server.log("[REJECTED] Malformed handshake from " + socket.getRemoteSocketAddress());
            return null;
        }
        return new HandshakeRequest(requestedUser, isReconnection);
    }

    /**
     * Cria e publica {@link #senderThread} para drenar {@link #outbox}.
     *
     * Pattern {@code unstarted() + start()} em vez de {@code .start()} direto:
     * garante que a referência seja gravada no campo volátil ANTES da thread
     * começar a rodar. Sem essa ordem, uma eviction concorrente em
     * {@link Server#addClient} → {@link #forceDisconnect(boolean)} poderia ler
     * {@code senderThread == null} e pular o {@code interrupt()} — a thread
     * ficaria presa em {@code outbox.take()} indefinidamente mesmo após o
     * socket ser fechado, vazando uma virtual thread por sessão evictada.
     *
     * Package-private (não private) para que o teste de lifecycle possa
     * sobrescrevê-lo e injetar de forma determinística a corrida
     * {@code forceDisconnect}-antes-da-publicação que {@link #acknowledgeEarlyDisconnect}
     * cobre (F12). Produção chama o método normalmente.
     */
    void startSenderThread() {
        senderThread = Thread.ofVirtual()
                .name("chat-sender-" + user.name())
                .uncaughtExceptionHandler(server::logUncaught)
                .unstarted(this::processSendQueue);
        senderThread.start();
    }

    /**
     * Acessor package-private da {@link #senderThread} para o teste de lifecycle
     * verificar que a sender foi interrompida (não vazou) após a corrida de
     * desconexão antecipada. Não usado em produção.
     */
    Thread senderThreadForTest() {
        return senderThread;
    }

    /**
     * Recheck pós-{@code start()} para honrar um {@link #disconnect} concorrente
     * que tenha acontecido entre a autenticação e a publicação da sender thread.
     *
     * Cenário detalhado: {@link Server#stop()} dispara {@link #forceDisconnect}
     * neste handler logo após {@link #authenticate} retornar com sucesso, mas
     * ANTES de {@link #startSenderThread} publicar o campo volátil. O
     * {@code disconnect} concorrente pode ter visto {@code senderThread == null}
     * e pulado o {@code interrupt()}. Sem este recheck, a sender thread —
     * agora publicada — ficaria bloqueada em {@code outbox.take()} para sempre.
     *
     * @return {@code true} se desconexão antecipada foi detectada (caller aborta o {@link #run}).
     */
    private boolean acknowledgeEarlyDisconnect() {
        if (disconnected.get()) {
            senderThread.interrupt();
            return true;
        }
        return false;
    }

    /**
     * Envia o welcome ao próprio cliente — SÍNCRONO (via {@link #writeHandshakeResponse},
     * como as respostas AUTH_*) e apenas na primeira conexão.
     *
     * Síncrono e ANTES de {@link #startSenderThread} de propósito: o cliente trata
     * o welcome como frame de handshake OBRIGATÓRIO e ORDENADO — {@code Connection.readWelcomeOrEmitReconnected}
     * faz UM {@code readObject} logo após o AUTH_SUCCESS e o classifica como welcome.
     * Enfileirar o welcome no {@link #outbox} não serviria: ele só sairia DEPOIS de
     * {@link #authenticate} publicar este handler em {@link Server#addClient} — a partir
     * daí já alvo de broadcast — e com a sender thread já drenando, de modo que um
     * CHAT/SYSTEM de outro cliente poderia ULTRAPASSAR o welcome no wire (o cliente leria
     * a mensagem errada no lugar dele) e, com o {@link #outbox} cheio, seria DESCARTADO
     * ({@code [DROP]}), travando o read do cliente até {@link Config#CONNECTION_TIMEOUT_MS}
     * e falhando a 1ª conexão. A escrita síncrona antes de a sender thread existir
     * garante (a) a ordem {@code AUTH_SUCCESS → welcome} no wire e (b) ausência de
     * contenção sobre o {@code ObjectOutputStream} — a mesma invariante já aplicada às
     * respostas de handshake em {@link #authenticate}.
     *
     * Reconexão suprime o welcome: {@code Connection} emite RECONNECTED localmente e
     * NÃO lê welcome; o retorno é anunciado como {@code "X reconnected."} em
     * {@link Server#addClient}.
     */
    private void sendWelcomeIfFirstTime(boolean isReconnection) {
        if (!isReconnection) {
            writeHandshakeResponse(Message.system("You joined the chat as " + user.name()));
        }
    }

    /**
     * Anuncia {@code "X joined."} aos DEMAIS clientes — assíncrono (via
     * {@link Server#broadcastExcept} → {@link #outbox} dos outros handlers) e apenas na
     * primeira conexão. Diferente do welcome ({@link #sendWelcomeIfFirstTime}), NÃO faz
     * parte do handshake deste cliente, então o caminho assíncrono best-effort é
     * adequado. Roda APÓS {@link #acknowledgeEarlyDisconnect} para não anunciar a
     * entrada de um cliente que já está desconectando (corrida com {@link Server#stop}).
     * Reconexão suprime {@code "joined"}; o retorno vira {@code "X reconnected."} em
     * {@link Server#addClient}.
     */
    private void announceJoinIfFirstTime(boolean isReconnection) {
        if (!isReconnection) {
            server.broadcastExcept(Message.system(user.name() + " joined."), this);
        }
    }

    /**
     * Enfileira uma mensagem para envio — non-blocking.
     *
     * Fila cheia (cliente lento) → mensagem descartada com {@code [DROP]} no
     * log. Frames de handshake (AUTH_* e welcome) NÃO passam por aqui: usam
     * {@link #writeHandshakeResponse} direto, de forma síncrona, antes da sender
     * thread iniciar.
     *
     * Chamado por {@link Server#broadcastExcept} (e, indiretamente,
     * {@link Server#broadcast}, que delega a ele) no fan-out de CHAT/SYSTEM —
     * incluindo o {@code "X joined."} de {@link #announceJoinIfFirstTime}.
     */
    void sendMessage(Message message) {
        if (!outbox.offer(message)) {
            String who = user != null ? user.name() : socket.getRemoteSocketAddress().toString();
            server.log("[DROP] outbox full for " + who);
        }
    }

    /**
     * Encerra a sessão externamente sem suprimir o broadcast "X left." no nível
     * do flag (delega a {@code forceDisconnect(false)}). O "left" efetivo ainda
     * depende de o handler possuir o slot (o CAS-remove em {@link Server#deregister}
     * ter sucesso) e de o servidor estar rodando; chamado por {@link Server#stop()}
     * no shutdown, onde {@code running} já é false e o "left" é portanto suprimido.
     */
    void forceDisconnect() {
        forceDisconnect(false);
    }

    /**
     * Encerra a sessão externamente, opcionalmente sem broadcast de saída.
     * Variante silenciosa usada pela política "última-vence" em
     * {@link Server#addClient} — a sessão substituta já emite "X reconnected.".
     *
     * @param silent {@code true} suprime o "X left." desta saída; o broadcast ainda depende
     *               de o handler possuir o slot e de o servidor estar rodando
     */
    void forceDisconnect(boolean silent) {
        disconnect(silent);
    }

    /**
     * Drena {@link #outbox} para o socket em virtual thread dedicada.
     * Encerra por interrupt (via {@link #disconnect}) ou {@link IOException}
     * (socket fechado).
     */
    private void processSendQueue() {
        try {
            while (!Thread.currentThread().isInterrupted()) {
                IoUtils.writeFramed(output, outbox.take());
            }
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        } catch (IOException ignored) {
            // Swallow deliberado (Effective Java Item 77 "explique por que ignora"):
            // no servidor uma falha de escrita é TERMINAL — não há reconexão por
            // instância como no cliente, então não há retry a tentar; encerrar a
            // sender thread é a resposta correta. O teardown do socket/streams é
            // garantido pelo finally de run() → disconnect (interrupt +
            // closeQuietly), e a queda já aparece no log via
            // Server.deregister ([DISCONNECTION]) e/ou listenForMessages
            // ([ERROR]). Logar aqui só duplicaria esse rastro com o EOF que o read
            // loop observa em paralelo. Difere de writeHandshakeResponse,
            // que loga [WARN] porque lá a falha ocorre ANTES de existir qualquer
            // outro sinal ao operador (só [CONNECTION] seguido de [DISCONNECTION]).
        }
    }

    /**
     * Valida o nome e registra a sessão no {@link Server}.
     *
     * Fluxo:
     * 1. {@link User#validate} server-authoritative — bloqueia nomes nulos/blank/
     *    oversized/reservados que tenham burlado a validação local do cliente.
     * 2. {@link Server#addClient} aplica a política "última-vence-com-isReconnection":
     *    {@code isReconnection==true} e slot ocupado → eviction silenciosa da
     *    sessão antiga; {@code isReconnection==false} e slot ocupado → rejeita.
     *
     * Ambas as respostas — AUTH_SUCCESS e AUTH_ERROR — são escritas síncronas
     * via {@link #writeHandshakeResponse}, ANTES da sender thread iniciar (sem
     * contenção sobre o {@code ObjectOutputStream}). Entrega síncrona evita a
     * janela em que o cliente poderia estourar {@link Config#CONNECTION_TIMEOUT_MS}
     * aguardando uma resposta que ainda está na fila esperando a sender thread.
     *
     * @return {@code true} se autenticado, {@code false} se rejeitado.
     */
    private boolean authenticate(User requestedUser, boolean isReconnection) {
        Optional<String> validationError = User.validate(requestedUser.name());
        if (validationError.isPresent()) {
            sendAuthError(validationError.get());
            return false;
        }

        if (!server.addClient(requestedUser.name(), this, isReconnection)) {
            sendAuthError("The username '" + requestedUser.name() + "' is already in use.");
            return false;
        }

        this.user = requestedUser;
        sendAuthSuccess();
        return true;
    }

    /** Escreve {@link MessageType#AUTH_SUCCESS} de forma síncrona. Pareado com {@link #sendAuthError}. */
    private void sendAuthSuccess() {
        writeHandshakeResponse(new Message(User.SYSTEM, "Authenticated.", MessageType.AUTH_SUCCESS));
    }

    /** Escreve {@link MessageType#AUTH_ERROR} de forma síncrona. Chamado por {@link #authenticate} em rejeição. */
    private void sendAuthError(String message) {
        writeHandshakeResponse(new Message(User.SYSTEM, message, MessageType.AUTH_ERROR));
    }

    /**
     * Escreve um frame de handshake de forma síncrona, antes da sender thread
     * iniciar. Compartilhado por {@link #sendAuthSuccess}, {@link #sendAuthError}
     * e {@link #sendWelcomeIfFirstTime} (welcome da 1ª conexão) — todos os frames
     * que o cliente lê em lockstep no handshake, e que por isso são escritos sem
     * contenção sobre o {@code ObjectOutputStream} (a sender thread ainda não existe).
     *
     * O {@link IOException} é logado e suprimido — não propagado. O socket
     * é liberado pelo {@code finally} de {@link #run()} via {@link #disconnect(boolean)},
     * que cobre os erros subsequentes em qualquer leitura/escrita.
     *
     * Effective Java Item 77 ("Don't ignore exceptions"): a falha aqui
     * sinaliza que um frame de handshake não chegou ao cliente — sem o
     * log, o operador veria {@code [CONNECTION] X} seguido de
     * {@code [DISCONNECTION] X} sem pista de que o AUTH_SUCCESS/AUTH_ERROR
     * ou o welcome foi perdido.
     *
     * @param message frame de handshake a enviar (AUTH_SUCCESS, AUTH_ERROR ou welcome)
     */
    private void writeHandshakeResponse(Message message) {
        try {
            IoUtils.writeFramed(output, message);
        } catch (IOException e) {
            server.log("[WARN] Failed to send handshake response to "
                    + socket.getRemoteSocketAddress() + ": " + e.getMessage());
        }
    }

    /**
     * Loop principal — recebe mensagens do cliente e re-broadcast via
     * {@link Server#broadcast}.
     *
     * Server-authoritative: {@code sender} e {@code type} vindos do wire são
     * ignorados; broadcast é sempre {@code (this.user, content, CHAT)}.
     * Bloqueia impersona e abuso de protocolo (cliente forjando SYSTEM/AUTH_*).
     *
     * Mensagens acima de {@link Config#MAX_MESSAGE_LENGTH} caem com
     * {@code [REJECTED]} — regra de elegibilidade de broadcast no nível da
     * aplicação, checada APÓS a desserialização (não é barreira de pré-alocação;
     * ver {@link Config#MAX_MESSAGE_LENGTH} e {@link Config#WIRE_FILTER}).
     * Payloads não-{@link Message} idem. Conteúdo em branco ({@code isBlank()})
     * também cai com {@code [REJECTED]} — mesma camada de elegibilidade.
     * {@code content==null} não é checado aqui: o canonical de {@link Message}
     * (JEP 359) já rejeita na desserialização.
     */
    private void listenForMessages() {
        try {
            while (true) {
                Object payload;
                try {
                    payload = input.readObject();
                } catch (IllegalArgumentException | NullPointerException e) {
                    // Canonical de Message (JEP 359) rejeita campos null/blank.
                    // Sem este catch, runtime exception escaparia ao try externo
                    // (cobre só IOException/ClassNotFoundException) e mataria
                    // a sessão silenciosamente — preferimos drop + continue.
                    server.log("[REJECTED] Malformed Message from " + user.name()
                            + " (" + e.getMessage() + ")");
                    continue;
                }
                if (!(payload instanceof Message incoming)) {
                    server.log("[REJECTED] Non-Message payload from " + user.name());
                    continue;
                }
                String content = incoming.content();
                if (content.isBlank()) {
                    // Cliente forjado (socket cru) poderia enviar new Message(user, "", CHAT):
                    // instanceof passa e length()==0 não estoura MAX_MESSAGE_LENGTH, então o
                    // broadcast pintaria uma bolha vazia que nenhum cliente legítimo produz
                    // (onSend bloqueia via text.isEmpty()). Rejeita na camada de elegibilidade. (F6)
                    server.log("[REJECTED] Blank message from " + user.name());
                    continue;
                }
                if (content.length() > Config.MAX_MESSAGE_LENGTH) {
                    server.log("[REJECTED] Oversized message from " + user.name()
                            + " (" + content.length() + " > " + Config.MAX_MESSAGE_LENGTH + ")");
                    continue;
                }
                server.broadcast(new Message(this.user, content, MessageType.CHAT));
            }
        } catch (EOFException | SocketException ignored) {
        } catch (IOException | ClassNotFoundException e) {
            server.log("[ERROR] Error reading from client: " + e.getMessage());
        }
    }

    /**
     * Encerra a sessão e notifica os demais usuários. Único ponto de saída —
     * {@link #run()} (via finally) chama {@code disconnect(false)} diretamente e
     * {@link #forceDisconnect}/{@link #forceDisconnect(boolean)} são os aliases
     * externos.
     *
     * O {@link AtomicBoolean} {@code disconnected} garante execução única —
     * {@link #run()} (via finally) e {@link #forceDisconnect} podem chamar
     * este método simultaneamente. {@code compareAndSet(false, true)} assegura
     * que apenas uma execução processe a desconexão, evitando broadcast duplicado
     * de "X left." e double-close de FDs.
     *
     * O broadcast "X left." NÃO é decidido aqui: este método delega a
     * {@link Server#deregister(String, ClientHandler, boolean)}, que sob o lock
     * por-nome do {@link Server} faz, na MESMA seção crítica, o CAS-remove do slot
     * E a decisão do anúncio. Se este handler já foi substituído por uma reconexão
     * last-wins o CAS-remove falha e o "left" é suprimido (emiti-lo contradiria o
     * "X reconnected." já disparado por {@link Server#addClient}); {@code silent} e o
     * {@code running} do servidor são os outros gates (no shutdown {@link Server#stop()}
     * zera {@code running} antes de derrubar os handlers, então ninguém receberia o
     * "left"). Por que posse-do-slot e anúncio ficam na MESMA seção crítica em vez de
     * serem gatados aqui pelo retorno do remove: ver o Javadoc de
     * {@link Server#deregister(String, ClientHandler, boolean)}.
     *
     * Liberação de I/O: fecha APENAS o {@code socket} (ver o porquê no corpo).
     * Fechar o socket desbloqueia a sender/listener paradas em I/O e já fecha os
     * streams subjacentes; fechar os {@code ObjectStream}s aqui seria redundante E
     * inseguro — correria com a I/O em andamento dessas threads, e OOS/OIS não são
     * thread-safe.
     *
     * @param silent {@code true} suprime o broadcast "X left." — usado pela
     *               política "última-vence" em {@link Server#addClient} quando
     *               uma reconexão evicta a sessão antiga; a sessão substituta
     *               já dispara "X reconnected." no lugar.
     */
    private void disconnect(boolean silent) {
        if (!disconnected.compareAndSet(false, true)) return;

        if (user != null) {
            // Posse-do-slot + broadcast "X left." são decididos atomicamente sob o
            // lock por-nome dentro de deregister, não pelo retorno desta chamada.
            server.deregister(user.name(), this, silent);
        }

        if (senderThread != null) {
            senderThread.interrupt();
        }

        // Fecha APENAS o socket — nunca os ObjectStreams. O teardown vem de outra
        // thread (run() via finally, Server.stop, eviction last-wins) enquanto a
        // sender pode estar em IoUtils.writeFramed e a listener em readObject; como
        // ObjectOutputStream/ObjectInputStream não são thread-safe, fechá-los aqui
        // correria com essa I/O em andamento. Fechar o socket resolve o teardown
        // sem essa corrida: desbloqueia as threads paradas em I/O (que saem por
        // exceção) e já fecha os streams subjacentes, liberando o FD — os wrappers
        // OOS/OIS não seguram outro recurso e são coletados pelo GC. A sender sai
        // por interrupt (parada em take()) ou pela IOException do socket fechado
        // (parada em IoUtils.writeFramed); a listener, pela exceção do read. O CAS em
        // disconnected garante um único close. Difere do cliente, que anula os
        // streams sob lock porque REUSA a Connection entre reconexões; este
        // handler é single-use.
        IoUtils.closeQuietly(socket);
    }
}
