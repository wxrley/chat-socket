package com.wxrley.client;

import com.wxrley.enums.ConnectionStatus;
import com.wxrley.model.Message;

import java.util.Objects;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.function.Consumer;

/**
 * Buffer assíncrono entre o listener de socket e a FX Thread.
 * Entrega mensagens e status mesmo quando os callbacks ainda não foram
 * registrados — sem este intermediário, eventos chegados entre o retorno
 * de {@link Connection#connect(String, int, User)} e {@link #setCallbacks} sumiriam.
 *
 * Composição via campo {@code final} em {@link Connection} (Facade +
 * Single Responsibility).
 *
 * @see Connection
 */
class MessageBuffer {

    /**
     * Volatile como defesa-em-profundidade. A FX Thread ESCREVE estes campos
     * FORA do monitor (em {@link #setCallbacks}, antes do bloco {@code synchronized})
     * e só então publica {@code callbacksReady=true}. As leituras pelo listener
     * ocorrem DENTRO do monitor ({@code messageCallback} em {@link #drainPending},
     * {@code statusCallback} em {@link #emitStatus}), logo o happens-before já viria
     * do par volatile {@code callbacksReady} + monitor; o volatile aqui blinda contra
     * qualquer leitura futura que venha a ser adicionada fora de lock. Sem ele,
     * JLS §17.4.5 permitiria leitura obsoleta.
     */
    private volatile Consumer<Message> messageCallback;
    private volatile Consumer<ConnectionStatus> statusCallback;

    /** Fila atômica para mensagens recebidas antes dos callbacks. Thread-safe por contrato. */
    private final Queue<Message> pendingMessages = new ConcurrentLinkedQueue<>();

    /**
     * Último status pendente — só o atual importa para a UI.
     * Sem este buffer, um DISCONNECTED entre {@link Connection#connect(String, int, User)}
     * retornar e o tick FX que registra os callbacks seria silenciosamente
     * perdido, deixando a UI sem "Reconnecting...".
     */
    private volatile ConnectionStatus pendingStatus;

    private volatile boolean callbacksReady = false;

    /**
     * Registra callbacks de mensagens e status e drena o que estava bufferizado.
     * Chamado por {@link Connection#setCallbacks} (delegação fina), que por sua
     * vez é invocado por {@code LoginController.loadChatScreen} na FX Thread,
     * durante a montagem da cena de chat (antes do {@code stage.setScene}
     * irreversível). Depois desta chamada, {@code callbacksReady}
     * fica {@code true} e novas entregas são imediatas.
     *
     * Drena status ANTES das mensagens: se foi DISCONNECTED, a UI deve
     * desabilitar o input antes de renderizar quaisquer mensagens em backlog
     * (caso contrário o usuário poderia tentar enviar enquanto o controller
     * já sabe que a sessão caiu).
     *
     * Toda a sequência — flip de {@code callbacksReady}, entrega do
     * {@link #pendingStatus} bufferizado e {@link #drainPending} — roda DENTRO
     * do {@code synchronized}, tornando a ENTREGA (não só a decisão) ordenada
     * por aquisição do monitor em relação a {@link #emitStatus}. Sem isso, com
     * a entrega FORA do lock, um {@code emitStatus(RECONNECTED)} concorrente
     * poderia enfileirar no event-loop ANTES do DISCONNECTED bufferizado aqui —
     * UI presa em "desconectado" com a sessão viva. Segurar o monitor durante
     * o callback é seguro: os callbacks de produção são {@code Platform.runLater}
     * (enfileiram e retornam, não bloqueiam) e {@code drainPending} é reentrante
     * no mesmo monitor.
     */
    void setCallbacks(Consumer<Message> onMessage, Consumer<ConnectionStatus> onStatus) {
        this.messageCallback = Objects.requireNonNull(onMessage, "onMessage");
        this.statusCallback = Objects.requireNonNull(onStatus, "onStatus");

        synchronized (this) {
            this.callbacksReady = true;
            if (pendingStatus != null) {
                onStatus.accept(pendingStatus);
                pendingStatus = null;
            }
            drainPending();
        }
    }

    /**
     * Emite um status — direto se os callbacks já foram registrados, senão
     * bufferiza em {@link #pendingStatus}. Chamado por
     * {@code Connection.readWelcomeOrEmitReconnected} (RECONNECTED),
     * {@code Connection.notifyDisconnected} (DISCONNECTED) e
     * {@code Connection.reconnect} (FAILED).
     *
     * Decisão E entrega acontecem DENTRO do {@code synchronized}, mutuamente
     * exclusivas com {@link #setCallbacks}: a ordem de entrega passa a ser a
     * ordem de aquisição do monitor. Se este {@code emitStatus} adquire antes
     * do {@code setCallbacks}, ou entrega direto (callbacks prontos) ou
     * sobrescreve o {@code pendingStatus} (o status mais recente vence); se
     * adquire depois, entrega após o status bufferizado já ter sido drenado.
     * É a entrega DENTRO do monitor que impede a inversão "status novo antes do
     * bufferizado antigo" — a mesma razão pela qual {@link #setCallbacks} drena sob
     * o monitor, detalhada no Javadoc de lá.
     *
     * @param status status de conexão a emitir
     */
    void emitStatus(ConnectionStatus status) {
        synchronized (this) {
            if (callbacksReady) {
                statusCallback.accept(status);
            } else {
                pendingStatus = status;
            }
        }
    }

    /**
     * Enfileira e drena se os callbacks já estão prontos.
     * Chamado por {@code Connection.listenForMessages} a cada {@code readObject}.
     *
     * Pattern enqueue-then-drain elimina a corrida em que o listener leria
     * {@code callbacksReady==false} antes do {@link #setCallbacks} drenar e
     * depois enfileirar — a mensagem chega independente da ordem das duas.
     */
    void offer(Message message) {
        pendingMessages.offer(message);
        if (callbacksReady) drainPending();
    }

    /**
     * Enfileira SEM drenar. Usado por {@code Connection.readWelcomeOrEmitReconnected}
     * para o welcome da primeira conexão (chega ANTES de {@link #setCallbacks}).
     * Método separado de {@link #offer(Message)} evita comentário "lembrar de
     * não chamar drainPending aqui" sujeito a esquecimento futuro.
     */
    void offerSilent(Message message) {
        pendingMessages.offer(message);
    }

    /**
     * Drena mensagens pendentes para o callback ativo.
     *
     * Synchronized para serializar drenagens concorrentes da virtual thread
     * de escuta (via {@link #offer}) e da FX Thread (via {@link #setCallbacks}).
     * {@link ConcurrentLinkedQueue#poll} já é atômico e lock-free (algoritmo
     * não-bloqueante de Michael &amp; Scott): nunca retorna o mesmo elemento a
     * dois chamadores, logo entrega DUPLA por duplo-poll é impossível com ou
     * sem o lock. O que o lock impede é a INTERCALAÇÃO das chamadas
     * {@code messageCallback.accept} entre os dois drenadores — sem ele a UI
     * receberia mensagens FORA DE ORDEM (não duplicadas).
     *
     * Sem ciclo de lock com o {@code ioLock} da {@link Connection}: embora
     * {@code Connection.connectToServer} (segurando esse lock) chame
     * {@link #emitStatus} (que adquire este monitor) e {@link #offerSilent}
     * (que apenas enfileira na {@code ConcurrentLinkedQueue}, sem adquirir
     * monitor), a aresta inversa nunca se forma — os callbacks despacham via
     * {@code Platform.runLater} (assíncrono) e não reentram sincronamente na
     * {@link Connection}.
     */
    synchronized void drainPending() {
        if (!callbacksReady) return;

        Message message;
        while ((message = pendingMessages.poll()) != null) {
            messageCallback.accept(message);
        }
    }
}
