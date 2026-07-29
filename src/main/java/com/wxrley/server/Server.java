package com.wxrley.server;

import com.wxrley.config.Config;
import com.wxrley.model.Message;
import com.wxrley.model.User;
import com.wxrley.utils.IoUtils;
import com.wxrley.utils.UncaughtLogger;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * Servidor TCP do chat. Cada cliente conectado roda em sua própria virtual
 * thread via {@link ClientHandler}.
 *
 * Lifecycle: {@link #start()} abre o {@code ServerSocket} e dispara o accept loop;
 * {@link #addClient}/{@link #deregister} gerenciam o mapa de sessões;
 * {@link #broadcast}/{@link #broadcastExcept} distribuem mensagens;
 * {@link #stop()} encerra tudo.
 *
 * A superfície pública é o que a UI dirige — construir, {@link #start()},
 * {@link #stop()} e {@link #isRunning()}. O registro de sessões e o fan-out
 * ({@link #addClient}, {@link #broadcast}, {@link #broadcastExcept}) são
 * pacote-privados porque só o {@link ClientHandler} os invoca: são o outro lado do
 * protocolo interno, não API de quem consome o servidor.
 *
 * @see ClientHandler
 * @see ServerController
 */
public class Server {

    /**
     * Cota de poda de {@link #recentlyDisconnected}, aplicada por
     * {@link #recordRecentDisconnect} para evitar crescimento ilimitado do
     * conjunto em servidor de longa duração. A eviction é arbitrária (FIFO de
     * iteração) porque um falso-negativo (não emitir "reconnected" para usuário
     * ausente há muito tempo) é aceitável. O anti-spoof contra cliente forjado
     * declarando {@code isReconnection=true} sem histórico é decidido por
     * {@link #addClient} ao consultar o próprio conjunto, não esta constante.
     */
    // Package-private (não private) para que ServerLifecycleIntegrationTest possa
    // fixar o bound da poda de recentlyDisconnected sem hard-codar o literal.
    static final int RECENT_DISCONNECT_CAP = 1024;

    private final int port;
    private final Consumer<String> logCallback;
    private final Map<String, ClientHandler> clients;

    /**
     * Registro de nomes desconectados recentemente — alimentado por
     * {@link #deregister} e consumido por {@link #addClient}. Consultado
     * para gatar o broadcast "X reconnected.": só emitido se houve eviction
     * OU o nome estava aqui. Sem este registro, qualquer cliente forjado
     * com {@code isReconnection=true} dispararia "reconnected" para um
     * usuário que nunca esteve no servidor.
     *
     * {@link ConcurrentHashMap#newKeySet} para acesso concorrente sem lock
     * externo. Limpo em {@link #stop()}.
     */
    private final Set<String> recentlyDisconnected;

    /**
     * Número de stripes de {@link #nameLocks}. Potência de 2 não é exigida —
     * {@link #nameLock} usa {@link Math#floorMod(int, int)}, cujo resultado tem
     * o sinal do divisor (positivo) e cai em {@code [0, NAME_LOCK_STRIPES)} para
     * QUALQUER {@code hashCode()} (inclusive {@code Integer.MIN_VALUE}; o único
     * overflow documentado de {@code floorDiv} é com divisor {@code -1}, que não
     * ocorre aqui). 64 dá folga: nomes distintos quase nunca colidem na mesma
     * stripe, e uma colisão eventual apenas serializa dois nomes diferentes
     * (correto, só um pouco menos concorrente) — nunca incorreto.
     */
    private static final int NAME_LOCK_STRIPES = 64;

    /**
     * Locks striped por nome de usuário. Cada nome mapeia deterministicamente
     * (via {@link #nameLock}) para UMA stripe, então TODAS as operações de
     * registro/desregistro do MESMO nome — {@link #addClient} e {@link #deregister}
     * — são mutuamente exclusivas. É o que torna ATÔMICA, por nome, a decisão
     * conjunta "quem é dono do slot" + "qual anúncio dispara" (joined/reconnected
     * vs left): sem isso, uma desconexão natural do handler antigo e uma reconexão
     * de mesmo nome poderiam cada uma passar seu próprio gate e emitir anúncios
     * contraditórios ("reconnected" seguido de "left" para um usuário que está
     * online, ou um "left" sem correção). O array é imutável e cada elemento é um
     * monitor dedicado — nomes distintos (stripes distintas) não contendem.
     */
    private final Object[] nameLocks;

    /**
     * Socket de escuta da sessão ATUAL do servidor. Confinado ao monitor
     * {@code this}: escrito por {@link #start()} e lido por {@link #stop()},
     * ambos {@code synchronized}, então dispensa {@code volatile} — não há
     * leitor fora do monitor. O {@link #acceptLoop(ServerSocket)} NÃO lê este
     * campo; recebe por parâmetro o socket que ele próprio deve servir (ver o
     * Javadoc de {@link #acceptLoop(ServerSocket)} para o porquê).
     */
    private ServerSocket serverSocket;

    /**
     * Accept thread da sessão atual — publicada por {@link #start()} e aguardada por
     * {@link #stop()} via {@link #awaitAcceptTermination}. Como {@link #serverSocket},
     * é confinada ao monitor {@code this} (só esses dois métodos, ambos
     * {@code synchronized}), então dispensa {@code volatile}.
     */
    private Thread acceptThread;

    private final AtomicBoolean running = new AtomicBoolean(false);

    /**
     * Cria um servidor parado, ligado à porta e ao sink de log informados.
     *
     * Não faz bind — o socket só é ligado em {@link #start()}. O {@code logCallback} é
     * invocado das threads de rede, nunca da FX Thread: se o destino for um componente
     * JavaFX, cabe ao caller reagendar (é o que {@code ServerController} faz, com
     * {@code Platform.runLater}).
     *
     * @param port        porta TCP em que {@link #start()} fará bind
     * @param logCallback sink das linhas de log, chamado de threads de rede
     * @throws NullPointerException se {@code logCallback} for {@code null}
     */
    public Server(int port, Consumer<String> logCallback) {
        this.port = port;
        this.logCallback = Objects.requireNonNull(logCallback, "logCallback");
        this.clients = new ConcurrentHashMap<>();
        this.recentlyDisconnected = ConcurrentHashMap.newKeySet();
        this.nameLocks = new Object[NAME_LOCK_STRIPES];
        for (int i = 0; i < NAME_LOCK_STRIPES; i++) {
            this.nameLocks[i] = new Object();
        }
    }

    /**
     * Monitor striped do {@code userName} — mesma instância para o mesmo nome
     * em toda a vida do servidor, então serializa {@link #addClient} e
     * {@link #deregister} do mesmo usuário. {@link Math#floorMod(int, int)}
     * (não {@code %}) garante índice não-negativo mesmo para {@code hashCode()}
     * negativo; o contrato oficial fixa o resultado em {@code [0, NAME_LOCK_STRIPES)}
     * para divisor positivo.
     */
    private Object nameLock(String userName) {
        return nameLocks[Math.floorMod(userName.hashCode(), NAME_LOCK_STRIPES)];
    }

    /**
     * Faz bind e dispara o accept loop em virtual thread.
     * Chamado por {@code ServerController.onToggleServer}.
     *
     * Bind síncrono ANTES de {@code running.set(true)} garante que (1) erros
     * de bind sejam visíveis via {@link #isRunning()} e (2) um {@link #stop()}
     * imediato não corra contra um bind ainda em curso (o que vazaria o socket).
     *
     * {@code synchronized} serializa contra {@link #stop()} concorrente — sem
     * isso, um Stop disparado durante o bind veria {@code running == false}
     * e seria silenciosamente ignorado, deixando o servidor subir contra a
     * vontade do usuário. O early-return em {@code running.get()} mantém
     * idempotência contra duplo-clique de Start.
     *
     * {@code setReuseAddress(true)} evita {@code BindException} por TIME_WAIT ao
     * reiniciar logo após {@link #stop()} — cobre SÓ o TIME_WAIT; o descritor ainda
     * retido pela accept thread da sessão anterior é o outro motivo de bind falho num
     * restart, e quem trata dele é {@link #awaitAcceptTermination}.
     *
     * O socket recém-ligado vai POR PARÂMETRO ao {@link #acceptLoop(ServerSocket)} em vez
     * de ser lido do campo {@link #serverSocket} (o porquê está no Javadoc de lá). A cópia
     * {@code boundSocket} existe só para dar ao lambda uma variável effectively-final
     * (JLS §15.27.2), já que {@code socket} é reatribuída no bloco de bind.
     *
     * As duas formas de falha — bind e spawn da accept thread — convergem para o mesmo
     * estado: nada publicado, {@link #isRunning()} falso, socket fechado e um
     * {@code [ERROR]} no log. A do spawn precisa desfazer explicitamente o que já
     * publicou, porque {@code running=true} tem de preceder a thread que o lê.
     */
    public synchronized void start() {
        if (running.get()) return;

        ServerSocket socket = null;
        try {
            socket = new ServerSocket();
            socket.setReuseAddress(true);
            socket.bind(new InetSocketAddress(port));
        } catch (Exception e) {
            // new ServerSocket() já aloca FD mesmo sem bind — close evita leak.
            IoUtils.closeQuietly(socket);
            log("[ERROR] Failed to start server: " + e.getMessage());
            return;
        }

        ServerSocket boundSocket = socket;
        this.serverSocket = boundSocket;
        // running=true PRECISA preceder o spawn: é a guarda do while de acceptLoop, que
        // sairia na primeira iteração se lesse false.
        running.set(true);

        // Atribuir DEPOIS de start() é seguro: stop() é o único leitor e não interleava,
        // pois start() e stop() compartilham o monitor this.
        try {
            this.acceptThread = Thread.ofVirtual()
                    .name("chat-server-accept")
                    .uncaughtExceptionHandler(this::logUncaught)
                    .start(() -> acceptLoop(boundSocket));
        } catch (RuntimeException spawnFailure) {
            // Mesmo risco que acceptLoop trata no spawn por-cliente: start() não declara
            // checked exception mas pode lançar RuntimeException (ex.: RejectedExecutionException
            // sob shutdown da carrier pool). Aqui o estrago passa de um FD vazado para um
            // estado publicado incoerente — running==true e socket ligado SEM accept loop,
            // um servidor que se declara no ar e não aceita ninguém. Desfaz a publicação
            // inteira e reporta como falha de start, igual ao bind.
            running.set(false);
            this.serverSocket = null;
            IoUtils.closeQuietly(boundSocket);
            log("[ERROR] Failed to start server: " + spawnFailure.getMessage());
            return;
        }

        log("[SERVER] Started on port " + port);
    }

    /**
     * Aceita conexões no {@code listeningSocket} da sua sessão enquanto
     * {@link #running}. {@link #stop()} fecha o socket → {@code accept()} lança
     * {@code SocketException} ({@link ServerSocket#close()} garante isso para
     * thread bloqueada em {@code accept()}) → loop sai.
     *
     * O socket vem por PARÂMETRO, não do campo {@link #serverSocket}: cada loop serve o
     * socket com que nasceu, publicado pelo edge de {@code Thread.start()} (JLS §17.4.4),
     * então ninguém lê o campo sem happens-before com a escrita de um {@link #start()}
     * posterior (JLS §17.4.5). A guarda {@code !listeningSocket.isClosed()} — no
     * {@code while} e no catch — encerra o loop pelo estado do SEU socket, não só por
     * {@link #running}, que um restart pode ter devolvido a {@code true}.
     *
     * No fluxo normal nenhum loop sobrevive à sua sessão, porque {@link #stop()} aguarda o
     * término dele em {@link #awaitAcceptTermination} antes que um {@link #start()} possa
     * rodar. Parâmetro e guarda cobrem o caso residual de essa espera estourar o timeout:
     * o loop remanescente sai no próprio socket fechado, em vez de servir o socket novo em
     * paralelo ao loop novo ou girar no back-off sobre leitura stale.
     *
     * Erros de accept com o socket ainda aberto aplicam back-off de 200ms:
     * sob falhas recorrentes (ex: EMFILE por FD exhaustion), sem o sleep o
     * loop reentra em accept imediato, satura CPU e inunda log.
     *
     * @param listeningSocket socket de escuta desta sessão, já ligado por {@link #start()}
     */
    private void acceptLoop(ServerSocket listeningSocket) {
        while (running.get() && !listeningSocket.isClosed()) {
            Socket socket = null;
            try {
                socket = listeningSocket.accept();
                socket.setKeepAlive(true);
                Socket accepted = socket;
                try {
                    Thread.ofVirtual()
                            .name("chat-client-" + accepted.getRemoteSocketAddress())
                            .uncaughtExceptionHandler(this::logUncaught)
                            .start(new ClientHandler(accepted, this));
                    socket = null; // ownership transferida ao handler
                } catch (RuntimeException spawnFailure) {
                    // start() não declara IOException mas pode lançar RuntimeException
                    // (ex: RejectedExecutionException sob shutdown da carrier pool).
                    // Sem este catch, o socket aceito vazaria — IOException abaixo
                    // não cobre runtime e o accept morre via uncaughtHandler.
                    log("[ERROR] Failed to spawn client handler: " + spawnFailure.getMessage());
                }
            } catch (IOException e) {
                if (running.get() && !listeningSocket.isClosed()) {
                    log("[ERROR] Failed to accept connection: " + e.getMessage());
                    try {
                        Thread.sleep(200);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            } finally {
                // socket != null → ownership NÃO foi transferida (setKeepAlive
                // ou spawn falhou). Único ponto de cleanup; closeQuietly ignora o null
                // do caminho em que a posse JÁ passou ao handler.
                IoUtils.closeQuietly(socket);
            }
        }
    }

    /**
     * Encerra o servidor e desconecta todos os clientes ativos.
     * Chamado por {@code ServerController.stopServer} (toggle manual + close
     * request da janela em {@code ServerFXMain}).
     *
     * Pareado com {@link #start()} via {@code synchronized}: garante que Stop
     * espere um Start em curso terminar antes de derrubá-lo. Snapshot do mapa
     * ANTES do {@code clear()}: a cópia preserva a lista de handlers através do
     * próprio {@code clear()} (abaixo) e a desacopla dos {@code deregister}
     * disparados por cada {@link ClientHandler#forceDisconnect} no teardown — não
     * é proteção contra {@code ConcurrentModificationException}, que o iterador
     * weakly-consistent do {@code ConcurrentHashMap} nunca lança. {@link #recentlyDisconnected}
     * também é limpado — lifecycle do registro pareado com lifecycle do servidor,
     * para que nomes "recentes" no fim de uma sessão não influenciem a próxima.
     *
     * Invariante de thread (o que torna o monitor seguro aqui): o par
     * {@link #start()}/{@code stop()} é sempre acionado por uma ÚNICA thread — em
     * produção a JavaFX Application Thread, via {@code ServerController.onToggleServer}
     * e o {@code onCloseRequest} de {@code ServerFXMain}. Não existindo dois chamadores
     * concorrentes, o monitor {@code this} é NÃO-CONTENDIDO na prática e a garantia
     * "Stop espera Start" do {@code synchronized} acima é defensiva. É também
     * o que torna aceitável segurar o monitor durante o teardown: cada
     * {@link ClientHandler#forceDisconnect} → {@code ClientHandler.disconnect}
     * fecha APENAS o {@code socket} ({@code Socket.close()}) — sem {@code SO_LINGER}
     * configurado, retorna sem bloquear em escrita/flush. O único ponto de espera do
     * teardown é o {@link #awaitAcceptTermination} no fim — limitado por
     * {@link Config#ACCEPT_SHUTDOWN_TIMEOUT_MS}, e tipicamente da ordem de
     * microssegundos porque só aguarda a accept thread desenrolar (ver lá o porquê de
     * a espera ser necessária, e por que não pode deadlockar contra este monitor).
     * A aceitação é condicional a essa invariante: um caminho de teardown FORA da FX
     * thread (admin/timeout) exigiria mover o loop de {@code forceDisconnect} para FORA
     * do {@code synchronized} (snapshot sob o monitor, close depois) — exatamente o padrão
     * já usado na eviction de {@link #addClient}.
     *
     * Fechar o {@link ServerSocket} faz o {@code accept()} em
     * {@link #acceptLoop(ServerSocket)} lançar {@code SocketException} — o loop sai
     * porque {@code running == false} E porque o socket que ele serve está fechado
     * (a segunda guarda é o que o encerra mesmo se um {@link #start()} imediato
     * devolver {@code running} a {@code true}). O {@link #awaitAcceptTermination}
     * logo abaixo espera essa saída acontecer: é ela que libera o descritor do
     * {@link ServerSocket} e, com ele, a porta.
     * Como {@code running} é setado false ANTES das iterações de
     * {@code forceDisconnect}, o {@code ClientHandler.disconnect} de cada
     * handler vê {@code isRunning() == false} e suprime o broadcast "X left."
     * (não há mais quem receber).
     *
     * Entre o CAS {@code running=false} e o snapshot há um FENCE de happens-before
     * sobre as stripes de {@link #nameLocks} (ver comentário inline): publica o
     * {@code running=false} ao recheck {@code running.get()} de {@link #addClient}
     * — que roda sob o nameLock do nome — fechando o TOCTOU em que um registro
     * concorrente, não visto pelo snapshot mas anterior ao {@code clear()}, ficaria
     * órfão por uma leitura volátil stale (JLS §17.4.4/§17.4.5).
     */
    public synchronized void stop() {
        if (!running.compareAndSet(true, false)) return;

        // Fence de happens-before INTENCIONAL — NÃO remover (não é no-op). Adquirir+
        // liberar cada nameLock ENTRE o CAS acima e o snapshot abaixo publica
        // running=false a TODO addClient pela regra "um unlock de m synchronizes-with
        // todo lock subsequente de m" (JLS §17.4.4) → happens-before (§17.4.5).
        // Para QUALQUER escalonamento:
        //  (a) addClient que adquire seu nameLock DEPOIS do fence liberá-lo vê o CAS
        //      por hb → running.get() retorna false → ele se auto-remove e rejeita;
        //  (b) addClient que adquire ANTES tem seu compute (sob o mesmo nameLock)
        //      hb-precedendo este fence e, logo, o values() abaixo → o handler aparece
        //      no snapshot e é derrubado por forceDisconnect.
        // Em nenhuma ordem sobra sessão órfã. Sem o fence, running.get() é uma leitura
        // volátil ÚNICA sem hb com o CAS — o JMM (§17.4.5) permitiria observá-la stale
        // (true) e registrar uma sessão órfã pós-clear(). São NAME_LOCK_STRIPES
        // aquisições não-contendidas, só no shutdown (raro): custo desprezível. Mantém
        // a ordem de locks this → nameLock (a mesma de forceDisconnect→deregister),
        // então não há deadlock.
        for (Object nameLock : nameLocks) {
            synchronized (nameLock) { /* fence: adquire+libera só pelo edge happens-before */ }
        }

        List<ClientHandler> activeClientsSnapshot = new ArrayList<>(clients.values());
        clients.clear();
        recentlyDisconnected.clear();

        for (ClientHandler client : activeClientsSnapshot) {
            client.forceDisconnect();
        }

        try {
            if (serverSocket != null && !serverSocket.isClosed()) {
                serverSocket.close();
            }
        } catch (IOException e) {
            log("[ERROR] closing server socket: " + e.getMessage());
        }

        awaitAcceptTermination();

        log("[SERVER] Stopped");
        log("");
    }

    /**
     * Espera a accept thread terminar depois do {@code close()} do {@link #serverSocket}.
     *
     * É o que faz {@link #stop()} devolver o controle apenas com a PORTA de fato livre,
     * tornando um {@link #start()} imediato confiável.
     *
     * O {@code close()} sozinho não basta: {@link ServerSocket#close()} não libera o
     * descritor enquanto há I/O em curso — {@code sun.nio.ch.NioSocketImpl} apenas
     * PRÉ-fecha e sinaliza ("the socket will be closed when the last I/O operation
     * aborts"), pois {@code tryClose()} exige {@code readerThread == 0}, e a accept thread
     * é esse reader. Quem libera o FD é ela mesma, no {@code endAccept} do {@code finally}
     * de {@code accept()}, antes de lançar a {@code SocketException}. Logo o término dela
     * implica FD liberado — e como nenhuma API pública expõe o estado do descritor, é a
     * barreira disponível. Sem ela o bind de um {@link #start()} imediato falha com
     * "Address already in use".
     *
     * Esta é a única espera do teardown, e ocorre na FX thread segurando {@code this}. É
     * aceitável porque o que resta à accept thread é só CPU (retornar do {@code accept()},
     * reavaliar as guardas do loop e terminar), tipicamente microssegundos; o pior caso é
     * ela estar no back-off de 200ms de {@link #acceptLoop(ServerSocket)}, coberto com
     * folga por {@link Config#ACCEPT_SHUTDOWN_TIMEOUT_MS}. Não deadlocka: nenhum caminho
     * dessa thread pede o monitor {@code this} — usa {@code running}, {@code isClosed},
     * {@code log} (que só enfileira via {@code Platform.runLater}) e, nos handlers que
     * cria, os {@link #nameLocks}. Estourar o timeout loga {@code [WARN]} e segue: um
     * restart que talvez falhe o bind é preferível a uma UI travada.
     */
    private void awaitAcceptTermination() {
        Thread accept = acceptThread;
        if (accept == null) return;
        acceptThread = null;

        try {
            if (!accept.join(Duration.ofMillis(Config.ACCEPT_SHUTDOWN_TIMEOUT_MS))) {
                log("[WARN] accept thread still running after "
                        + Config.ACCEPT_SHUTDOWN_TIMEOUT_MS + "ms; port may not be free yet");
            }
        } catch (InterruptedException e) {
            // Restaura o status de interrupção para não engolir o cancelamento; a espera
            // é abandonada e o shutdown segue. No pior caso o próximo start() falha o
            // bind e reporta [ERROR].
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Retorna {@code true} se o servidor está aceitando conexões.
     *
     * @return {@code true} entre um {@link #start()} bem-sucedido e o {@link #stop()}
     */
    public boolean isRunning() {
        return running.get();
    }

    /**
     * Registra uma sessão no mapa — política "última-vence-com-isReconnection".
     * Chamado por {@code ClientHandler.authenticate} após {@link User#validate}.
     *
     * Decisão de slot:
     * - Slot livre → registra.
     * - Slot ocupado + {@code isReconnection==true} → evicta o antigo
     *   silenciosamente e ocupa (cliente declarou que está reconectando).
     * - Slot ocupado + {@code isReconnection==false} → rejeita ("nome em uso").
     *
     * Decisão do broadcast "X reconnected.":
     * - Disparado APENAS se {@code isReconnection==true} E (houve eviction OU
     *   o nome estava em {@link #recentlyDisconnected}).
     * - {@code recentlyDisconnected} é alimentado por {@link #deregister}
     *   após desconexão natural anterior — cobre o caso documentado em que
     *   o antigo caiu antes da reconexão (outros viram "X left." e precisam
     *   ver o retorno).
     * - Cliente forjado declarando {@code isReconnection=true} sem precedente
     *   no servidor NÃO dispara o broadcast — anti-spoof preserva o trust-based
     *   AUTH mas previne notificação enganosa de "reconnected" para um usuário
     *   que nunca esteve online.
     *
     * Concorrência:
     * - TODO o corpo roda sob o {@link #nameLock} do {@code userName}, que
     *   serializa este {@code addClient} contra o {@link #deregister} concorrente
     *   do MESMO nome. É esta exclusão mútua — não a atomicidade isolada do
     *   {@code compute} — que torna ATÔMICA a decisão conjunta "ocupar o slot" +
     *   "anunciar (reconnected)": quem adquire primeiro completa
     *   {map + recentlyDisconnected + anúncio} antes do outro começar, então só
     *   restam as ordens coerentes (eviction → só "reconnected"; desconexão-antes
     *   → "left" e depois "reconnected"). O que a exclusão mútua evita está no
     *   Javadoc de {@link #nameLocks} e de {@link #deregister}.
     * - {@link ConcurrentHashMap#compute} continua tornando a swap eviction+colocação
     *   atômica sob o lock do bucket (defesa-em-profundidade), mas o {@code compute}
     *   NÃO faz I/O nem broadcast — o contrato proíbe a função de remapeamento de
     *   modificar o mapa e pede que seja curta (Java SE 21 Javadoc); a decisão de
     *   eviction é só capturada no {@code evictedHolder} e executada fora do lambda.
     * - O {@link ClientHandler#forceDisconnect} do antigo é executado FORA do
     *   nameLock (e fora do lambda): o {@link #deregister} silencioso da sessão
     *   evictada apenas vê o CAS-remove falhar (o slot já é da nova) e não anuncia
     *   nada, então não precisa coordenar sob o lock — e mantê-lo fora evita
     *   reentrância e encurta a seção crítica (sem I/O de socket segurando o lock).
     * - O recheck de {@code running.get()} (sob o nameLock) fecha a janela TOCTOU
     *   contra {@link #stop()}: o fence de happens-before em {@code stop()}
     *   (adquire+libera cada nameLock após o CAS {@code running=false}) garante,
     *   por JLS §17.4.4/§17.4.5, que este recheck observe o {@code false} sempre que
     *   {@code stop()} já tiver limpado o mapa — sem o fence, uma leitura volátil
     *   ÚNICA poderia ficar stale e o handler viraria sessão órfã pós-{@code clear()}.
     * - {@code recentlyDisconnected.remove(userName)} acontece APÓS o
     *   {@code !running} check para não consumir o registro em vão se a
     *   conexão será rejeitada pelo shutdown.
     *
     * @param userName       nome já normalizado e validado, e chave do mapa de sessões
     * @param handler        sessão a registrar no slot
     * @param isReconnection declaração do cliente de que está voltando — trust-based, só
     *                       habilita a eviction (ver a política acima)
     * @return {@code true} se registrado; {@code false} se rejeitado ou se
     *         o servidor está sendo encerrado.
     */
    boolean addClient(String userName, ClientHandler handler, boolean isReconnection) {
        ClientHandler evicted = null;
        boolean accepted = false;

        synchronized (nameLock(userName)) {
            // Array de 1 posição como handle para vazar referência do lambda — o
            // lambda é invocado no máximo uma vez, sob o lock do bucket, então
            // não precisa ser thread-safe.
            ClientHandler[] evictedHolder = new ClientHandler[1];

            ClientHandler placed = clients.compute(userName, (key, existing) -> {
                if (existing == null) {
                    return handler;
                }
                if (isReconnection) {
                    evictedHolder[0] = existing;
                    return handler;
                }
                return existing;
            });

            if (placed == handler) {
                evicted = evictedHolder[0];
                if (!running.get()) {
                    // Recheck TOCTOU vs stop(): registrado após o clear() seria
                    // sessão órfã. O fence de nameLocks em stop() estabelece o
                    // happens-before (JLS §17.4.4) que torna esta leitura confiável.
                    // Desfaz a colocação e rejeita.
                    clients.remove(userName, handler);
                } else {
                    // Consome o nome se estava no registro de saídas recentes —
                    // sinaliza que esta sessão tem precedente no servidor. Combinado
                    // com evicted, distingue reconexão legítima (broadcast
                    // "reconnected") de cliente forjado declarando isReconnection=true
                    // sem histórico (broadcast suprimido — como o cliente declarou
                    // reconnection, ClientHandler.sendWelcomeIfFirstTime e
                    // announceJoinIfFirstTime também suprimem welcome e "joined";
                    // o forjado entra silenciosamente,
                    // sem nenhuma notificação: é o castigo da mentira).
                    boolean wasRecentlyHere = recentlyDisconnected.remove(userName);

                    log("[CONNECTION] " + userName + " | online: " + clients.size());

                    // Broadcast unificado em reconexão real — eviction prova que
                    // havia sessão ativa; wasRecentlyHere cobre o caso em que o
                    // antigo caiu naturalmente antes (outros viram "X left." e
                    // precisam ver o retorno). Sob o nameLock, este anúncio não
                    // pode intercalar com o "left" de um deregister de mesmo nome.
                    if (isReconnection && (evicted != null || wasRecentlyHere)) {
                        broadcastExcept(Message.system(userName + " reconnected."), handler);
                    }
                    accepted = true;
                }
            }
        }

        // Teardown da sessão evictada FORA do nameLock — silencioso (a nova já
        // anunciou "reconnected") e sem reentrância: o CAS-remove em
        // deregister falha porque o slot já é da nova, então a evictada
        // não loga [DISCONNECTION] nem anuncia "left"; só fecha o socket.
        if (evicted != null) {
            evicted.forceDisconnect(true);
        }
        return accepted;
    }

    /**
     * Desregistra o cliente do mapa e, na desconexão genuína, anuncia "X left.".
     * Chamado por {@code ClientHandler.disconnect} (único ponto de saída de uma
     * sessão), que delega aqui a decisão do broadcast em vez de gatá-la pelo
     * próprio retorno — assim a posse do slot E o anúncio ficam na MESMA seção
     * crítica do {@link #nameLock}, atômicos contra um {@link #addClient} de mesmo
     * nome.
     *
     * Tudo sob o {@link #nameLock} do {@code userName}:
     * 1. {@code clients.remove(userName, handler)} (CAS) — um handler só apaga a
     *    PRÓPRIA entrada. Falha (retorno {@code false}) se uma reconexão last-wins
     *    já tomou o slot: o handler foi SUPERADO, então retorna sem registrar saída
     *    recente nem anunciar nada (o "X reconnected." da sessão substituta já cobre
     *    o evento; emitir "left" o contradiria).
     * 2. CAS-remove bem-sucedido → registra o nome em {@link #recentlyDisconnected}
     *    via {@link #recordRecentDisconnect} (consumido por {@link #addClient} para
     *    gatar "reconnected" numa volta futura) e loga [DISCONNECTION].
     * 3. Se {@code !silent} e o servidor segue rodando, difunde "X left.".
     *
     * Por que tudo sob o nameLock: gatar o "left" pelo retorno booleano de um CAS-remove
     * SEM lock o deixaria fora de qualquer região atômica com {@code addClient}. Numa
     * reconexão concorrente em que o handler antigo cai por EOF natural, seu
     * {@code clients.remove} pode vencer o {@code compute} da nova sessão (slot visto
     * livre → a nova não evicta), e os dois anúncios sairiam sem ordem garantida pelo
     * JMM — "reconnected" depois de "left" para um usuário online, ou um "left" órfão.
     * Coordenando posse-do-slot e anúncio sob o mesmo lock por nome, só restam as ordens
     * coerentes.
     *
     * O {@code silent=true} (eviction last-wins, via {@code forceDisconnect(true)})
     * encurta este caminho: o CAS-remove falha (o slot já é da nova sessão), então
     * o método retorna no passo 1 — nem [DISCONNECTION], nem "left".
     *
     * @param userName nome da sessão que está saindo
     * @param handler  handler que está desconectando — só apaga o slot se ainda for o dono
     * @param silent   {@code true} suprime o "X left." mesmo quando o handler ainda é
     *                 o dono do slot. Em produção é passado pela eviction last-wins de
     *                 {@link #addClient} via {@code forceDisconnect(true)} — onde, porém,
     *                 o CAS-remove já costuma falhar (o slot virou da nova sessão e o
     *                 método retorna no passo 1), então o flag é defesa explícita de
     *                 intenção mais que o supressor efetivo. O shutdown NÃO usa {@code silent}:
     *                 {@link #stop()} derruba via {@code forceDisconnect(false)} e o "left"
     *                 é suprimido pelo gate {@code running == false}.
     */
    void deregister(String userName, ClientHandler handler, boolean silent) {
        synchronized (nameLock(userName)) {
            if (!clients.remove(userName, handler)) {
                // Superado por uma reconexão last-wins — slot já é de outro handler.
                return;
            }
            recordRecentDisconnect(userName);
            log("[DISCONNECTION] " + userName + " | online: " + clients.size());
            onDeregisterCriticalSection(userName);
            if (!silent && running.get()) {
                broadcast(Message.system(userName + " left."));
            }
        }
    }

    /**
     * Seam de teste invocado DENTRO da seção crítica do {@link #nameLock} em
     * {@link #deregister}, entre a remoção do slot e o broadcast "X left.".
     * No-op em produção. Sobrescrito por {@code ServerLifecycleIntegrationTest}
     * para parar o handler antigo segurando o lock e exercitar de forma
     * determinística a corrida desconexão-natural × reconexão de mesmo nome:
     * com o lock, o {@link #addClient} concorrente espera e os anúncios saem
     * coerentes; uma regressão que removesse o lock deixaria o anúncio intercalar.
     */
    void onDeregisterCriticalSection(String userName) {}

    /**
     * Registra o nome no conjunto {@link #recentlyDisconnected} e mantém-no
     * bounded em {@link #RECENT_DISCONNECT_CAP}. Chamado por
     * {@link #deregister} após CAS-remove bem-sucedido.
     *
     * Iteração sobre {@link ConcurrentHashMap#newKeySet} é weakly-consistent
     * — concorrência durante a poda não invalida o iterator, no máximo causa
     * pruning levemente impreciso (alguns elementos a mais ou a menos), o
     * que é aceitável para o propósito de bound de memória.
     *
     * @param userName nome do usuário cuja sessão acabou de ser desconectada
     */
    void recordRecentDisconnect(String userName) {
        recentlyDisconnected.add(userName);
        if (recentlyDisconnected.size() > RECENT_DISCONNECT_CAP) {
            Iterator<String> it = recentlyDisconnected.iterator();
            while (it.hasNext() && recentlyDisconnected.size() > RECENT_DISCONNECT_CAP) {
                it.next();
                it.remove();
            }
        }
    }

    /**
     * Tamanho atual de {@link #recentlyDisconnected}. Seam package-private para
     * {@code ServerLifecycleIntegrationTest} fixar o bound de
     * {@link #RECENT_DISCONNECT_CAP} sem expor o conjunto (preserva o
     * encapsulamento). Não usado em produção.
     */
    int recentlyDisconnectedSize() {
        return recentlyDisconnected.size();
    }

    /**
     * Número de sessões ativas no mapa. Seam package-private para o teste do
     * recheck TOCTOU de {@link #addClient} verificar que um handler colocado
     * após {@link #stop()} é removido (sem sessão órfã). Não usado em produção.
     */
    int clientCount() {
        return clients.size();
    }

    /**
     * Envia uma mensagem a todos os clientes conectados.
     * Chamado por {@code ClientHandler.listenForMessages} (CHAT recebido) e
     * por {@link #deregister} (broadcast "X left." na desconexão genuína).
     *
     * Delega a {@link #broadcastExcept} com {@code excluded == null}: nenhum
     * cliente no mapa é {@code null}, então o filtro {@code client != excluded}
     * sempre passa e o efeito é o fan-out para todos. Uma única implementação
     * de fan-out evita drift (ex.: um guard de erro por-destinatário adicionado
     * só num dos dois loops). Iteração sobre {@link ConcurrentHashMap#values}
     * é weakly-consistent.
     */
    void broadcast(Message message) {
        broadcastExcept(message, null);
    }

    /**
     * Envia a todos exceto {@code excluded}.
     * Chamado por {@code ClientHandler.announceJoinIfFirstTime} ("X joined."
     * sem eco — invocado por {@link ClientHandler#run}) e por {@link #addClient}
     * ("X reconnected." sem eco para a sessão reconectada).
     */
    void broadcastExcept(Message message, ClientHandler excluded) {
        clients.values().stream()
                .filter(client -> client != excluded)
                .forEach(client -> client.sendMessage(message));
    }

    /**
     * Roteia mensagem ao callback de log da UI. Pacote-privado para uso por
     * {@link ClientHandler}.
     */
    void log(String message) {
        logCallback.accept(message);
    }

    /**
     * Trata {@code uncaughtException} das virtual threads do servidor —
     * registrado no accept loop e nas threads por-cliente de {@link #start()}/
     * {@link #acceptLoop(ServerSocket)}, e na sender thread de {@link ClientHandler}.
     * Formato compacto compartilhado com o cliente via {@link UncaughtLogger#format} (stack
     * completo poluiria o ListView); o sink aqui é o {@code logCallback}/UI,
     * distinto do {@code System.err} de {@link UncaughtLogger#log}.
     */
    void logUncaught(Thread thread, Throwable e) {
        log(UncaughtLogger.format(thread, e));
    }
}
