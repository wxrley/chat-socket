package com.wxrley.client;

import com.wxrley.config.Config;
import com.wxrley.enums.ConnectionStatus;
import com.wxrley.model.Message;
import com.wxrley.model.User;
import com.wxrley.utils.ListViewUtils;
import com.wxrley.utils.UncaughtLogger;

import javafx.application.Platform;
import javafx.fxml.FXML;
import javafx.scene.control.Button;
import javafx.scene.control.ListView;
import javafx.scene.control.TextArea;
import javafx.scene.input.KeyCode;
import javafx.scene.input.KeyEvent;
import javafx.stage.Stage;

import java.io.IOException;
import java.util.Objects;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.regex.Pattern;

/**
 * Controller da tela de chat. Recebe a {@link Connection} já estabelecida
 * por {@link LoginController}; callbacks são registrados depois via
 * {@link Connection#setCallbacks}.
 *
 * @see Connection
 * @see LoginController
 * @see MessageCell
 */
public class ChatController {

    /** Linhas máximas que o {@code messageField} expande antes de ativar scroll interno. */
    private static final int MAX_INPUT_LINES = 3;

    /**
     * Teto do trecho citado no feedback de falha de envio. Curto de propósito: o trecho
     * serve para IDENTIFICAR qual mensagem se perdeu, não para reproduzi-la — o conteúdo
     * pode ir até {@link Config#MAX_MESSAGE_LENGTH} e a bolha SYSTEM é estreita.
     */
    private static final int PREVIEW_MAX_CHARS = 40;

    /**
     * Corridas de whitespace no trecho citado. Pré-compilado — como em
     * {@code IpValidator}, evita recompilar o padrão a cada uso — e com
     * {@link Pattern#UNICODE_CHARACTER_CLASS}, para acompanhar o {@code strip()}
     * Unicode-aware do resto do caminho de envio.
     */
    private static final Pattern WHITESPACE_RUN =
            Pattern.compile("\\s+", Pattern.UNICODE_CHARACTER_CLASS);

    @FXML
    private ListView<Message> chatList;
    @FXML
    private TextArea messageField;
    @FXML
    private Button sendButton;

    private User user;
    private Connection connection;

    /**
     * Fila FIFO drenada por uma única virtual thread em {@link #senderThread}.
     * Sem esta serialização, {@link #onSend()} teria de disparar uma virtual thread
     * por mensagem e múltiplas competiriam pelo monitor de
     * {@link Connection#send(Message)} — que é não-justo, como todo monitor, e
     * portanto não promete ordem alguma de entrada —, então mensagens em sequência
     * poderiam chegar fora de ordem.
     *
     * Bound em {@link Config#OUTBOX_CAPACITY} — sem teto, com o
     * {@link Connection#send} bloqueado por back-pressure TCP a fila cresceria
     * sem limite.
     * {@code offer()} non-blocking devolve {@code false} quando cheia;
     * caminho tratado em {@link #onSend()} via feedback SYSTEM.
     */
    private final BlockingQueue<Message> outbox = new LinkedBlockingQueue<>(Config.OUTBOX_CAPACITY);

    /**
     * Volatile porque o acesso é de fato cross-thread: {@link #startSender}
     * escreve o campo e {@link #shutdown} o lê, e {@code shutdown} pode rodar
     * fora da FX Thread — nos testes, {@link #startSenderForTest} e
     * {@link #shutdown} são invocados de uma thread JUnit comum. Publicar a
     * referência antes de a thread iniciar garante que esse leitor enxergue o
     * valor em vez de {@code null} e não pule o interrupt.
     */
    private volatile Thread senderThread;

    /** Liga auto-scroll, atalhos de teclado e redimensionamento dinâmico do input. */
    @FXML
    public void initialize() {
        ListViewUtils.autoScrollToLast(chatList);
        configureKeyboardShortcuts();
        configureDynamicRowCount();
    }

    /** Liga os atalhos do {@code messageField}: Enter envia, Shift+Enter quebra linha. Consome o evento para impedir o default do {@code TextArea}. */
    private void configureKeyboardShortcuts() {
        messageField.addEventFilter(KeyEvent.KEY_PRESSED, event -> {
            if (event.getCode() == KeyCode.ENTER) {
                if (event.isShiftDown()) {
                    int caretPosition = messageField.getCaretPosition();
                    messageField.insertText(caretPosition, "\n");
                    event.consume();
                } else {
                    event.consume();
                    onSend();
                }
            }
        });
    }

    /** Cresce o {@code messageField} até {@link #MAX_INPUT_LINES}; acima ativa scroll interno. */
    private void configureDynamicRowCount() {
        messageField.textProperty().addListener((observable, oldValue, newValue) -> {
            int lineCount = newValue.split("\n", -1).length;
            int visibleLines = Math.min(lineCount, MAX_INPUT_LINES);
            messageField.setPrefRowCount(visibleLines);
        });
    }

    /**
     * Recebe o usuário autenticado e a conexão estabelecida.
     * Chamado por {@code LoginController.loadChatScreen} na FX Thread após
     * o FXML carregar. Fixa o cellFactory de {@code chatList} e inicia a sender
     * thread única via {@link #startSender} — a partir daqui {@link #shutdown}
     * precisa ser chamado para não vazar a thread. Reutiliza a mesma instância
     * de {@link User} que {@link Connection#connect} usou.
     *
     * @param user       identidade autenticada da sessão
     * @param connection conexão já estabelecida, encerrada por {@link #shutdown}
     * @throws NullPointerException se {@code user} ou {@code connection} for {@code null}
     */
    public void initData(User user, Connection connection) {
        this.user = Objects.requireNonNull(user, "user");
        this.connection = Objects.requireNonNull(connection, "connection");
        chatList.setCellFactory(param -> new MessageCell(user.name()));
        startSender();
    }

    /**
     * Spawna a virtual thread única que drena {@link #outbox}.
     *
     * Pattern {@code unstarted()+start()}: atribui {@link #senderThread} ao
     * campo volátil ANTES de a thread iniciar, garantindo que qualquer leitor
     * — inclusive um {@link #shutdown} invocado fora da FX Thread, como nos
     * testes — enxergue a referência em vez de {@code null} e não pule o
     * interrupt, deixando a thread presa em {@code outbox.take()}.
     */
    private void startSender() {
        Thread t = Thread.ofVirtual()
                .name("chat-send")
                .uncaughtExceptionHandler(UncaughtLogger::log)
                .unstarted(this::processSendQueue);
        senderThread = t;
        t.start();
    }

    /**
     * Drena o {@link #outbox}: bloqueia em {@code take()} quando vazio, envia
     * cada mensagem via {@link Connection#send(Message)} e encerra o loop ao ser
     * interrompido.
     * {@link IOException} de {@link Connection#send(Message)} adiciona feedback
     * SYSTEM na UI mas mantém a thread viva (próxima tentativa pode rodar
     * após reconexão).
     *
     * O feedback é POR MENSAGEM, não por rajada, e isso é deliberado: o {@code take()}
     * já retirou a mensagem da fila e este catch não a reenfileira, então cada falha é
     * uma perda DEFINITIVA e cada linha presta conta de uma. Coalescer as linhas numa
     * só — tentador porque uma queda com a fila cheia produz até
     * {@link Config#OUTBOX_CAPACITY} delas — trocaria ruído por perda silenciosa: o
     * usuário leria um aviso e não saberia das outras. Na prática a fila tem 1–3
     * mensagens quando a conexão cai, e a causa comum aparece uma vez só, no
     * {@code DISCONNECTED} tratado por {@link #handleConnectionStatus}.
     */
    private void processSendQueue() {
        try {
            while (!Thread.currentThread().isInterrupted()) {
                Message message = outbox.take();
                try {
                    connection.send(message);
                } catch (IOException ignored) {
                    // O trecho é montado AQUI, na sender thread, e só a String pronta
                    // atravessa para a FX Thread — o lambda não captura a Message.
                    String lost = preview(message.content());
                    Platform.runLater(() -> chatList.getItems().add(
                            Message.system("Failed to send: \"" + lost + "\"")));
                }
            }
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Reduz o conteúdo de uma mensagem ao trecho que o feedback de falha cita.
     *
     * É o que torna as linhas de falha DISTINGUÍVEIS entre si: como cada falha é uma
     * perda distinta, o feedback precisa dizer QUAL mensagem se perdeu, não repetir um
     * aviso genérico. Duas normalizações, ambas para o trecho caber numa bolha SYSTEM:
     * corridas de whitespace — inclusive as quebras de linha que {@code Message.content}
     * permite — colapsam num espaço só, e o resto é cortado em
     * {@link #PREVIEW_MAX_CHARS}.
     *
     * O corte recua um char quando cai no meio de um par surrogate: sem isso, um emoji
     * exatamente na fronteira viraria meio code point e a UI renderizaria o caractere de
     * substituição.
     *
     * Pacote-privado para teste direto — é função pura e não precisa do toolkit JavaFX.
     *
     * @param content conteúdo da mensagem que não foi enviada
     * @return o trecho normalizado, com {@code "..."} ao final quando truncado
     */
    static String preview(String content) {
        String singleLine = WHITESPACE_RUN.matcher(content.strip()).replaceAll(" ");
        if (singleLine.length() <= PREVIEW_MAX_CHARS) {
            return singleLine;
        }

        int end = PREVIEW_MAX_CHARS;
        if (Character.isHighSurrogate(singleLine.charAt(end - 1))) {
            end--;
        }
        return singleLine.substring(0, end) + "...";
    }

    /**
     * Registra o {@code onCloseRequest} da janela.
     * Chamado por {@code LoginController.loadChatScreen} na FX Thread.
     * Handler delega para {@link #shutdown} e então finaliza a JVM.
     *
     * @param stage janela do chat, cujo handler de fechamento passa a encerrar a sessão
     */
    public void setStage(Stage stage) {
        stage.setOnCloseRequest(event -> {
            shutdown();
            Platform.exit();
            System.exit(0);
        });
    }

    /**
     * Interrompe a sender thread e fecha a {@link Connection}. Idempotente
     * via null-checks — seguro chamar antes de {@link #initData} ou após
     * shutdown anterior.
     *
     * Chamado pelo {@code onCloseRequest} em {@link #setStage} (fechamento
     * normal) e por {@code LoginController.loadChatScreen} no catch quando
     * a inicialização da cena falha após {@link #initData} — sem este
     * cleanup, a sender thread spawnada em {@link #startSender} vazaria
     * presa em {@code outbox.take()}.
     *
     * Interrupt ANTES de close: se a sender estiver bloqueada em
     * {@code connection.send} por back-pressure TCP, o close fechará o
     * socket e o send retornará {@link IOException} — o interrupt
     * marca cancelamento antes para evitar consumir mais mensagens do outbox.
     */
    void shutdown() {
        if (senderThread != null) {
            senderThread.interrupt();
        }
        if (connection != null) {
            connection.close();
        }
    }

    /**
     * Envia a mensagem digitada. Callback do {@code sendButton} e do
     * handler de {@code KeyCode.ENTER} em {@link #configureKeyboardShortcuts}.
     *
     * Campo vazio ou só-whitespace (Unicode) → no-op silencioso. Sem conexão → feedback SYSTEM
     * ("Not connected…"), sem enviar. Acima de {@link Config#MAX_MESSAGE_LENGTH}
     * ou fila cheia → feedback SYSTEM, texto preservado no campo para retry.
     * Limpa o campo SÓ no caminho de sucesso (após {@code offer} == true);
     * mantido por último para que os early-returns (muito longa / fila cheia)
     * preservem o texto digitado para reenvio.
     */
    @FXML
    private void onSend() {
        if (connection == null || !connection.isConnected()) {
            // Feedback explícito em vez de clique morto silencioso: na janela de
            // 1 tick entre o drop detectado e o status DISCONNECTED chegar à FX
            // Thread, o input ainda aparece habilitado e o envio sumiria sem rastro.
            // Não faz spam — só dispara num Enter/clique intencional (durante o
            // estado DISCONNECTED o input fica desabilitado e não gera eventos). (F9)
            chatList.getItems().add(Message.system("Not connected — message not sent."));
            return;
        }

        // strip() (não trim()) alinha o gate de branco do cliente ao do servidor:
        // ClientHandler.listenForMessages rejeita com [REJECTED] via content.isBlank(),
        // Unicode-aware como o strip() do canonical de User. trim() é ASCII-only
        // (≤ U+0020): com ele, uma mensagem só com whitespace Unicode (ex.: U+2003)
        // passaria daqui, o campo seria limpo e a mensagem seguiria para o servidor,
        // que a descartaria em silêncio — sem eco e sem feedback. strip() fecha a
        // divergência e ainda remove bordas de whitespace Unicode do conteúdo enviado
        // (o servidor não dá strip() em content).
        String text = messageField.getText().strip();
        if (text.isEmpty()) {
            return;
        }

        if (text.length() > Config.MAX_MESSAGE_LENGTH) {
            // Pre-check: sem isso ClientHandler.listenForMessages descartaria
            // com [REJECTED] no log do servidor e o cliente nunca saberia.
            chatList.getItems().add(Message.system(
                    "Message too long (" + text.length() + " > "
                            + Config.MAX_MESSAGE_LENGTH + " chars). Trim and try again."));
            return;
        }

        Message message = new Message(user, text);
        if (!outbox.offer(message)) {
            // Fila cheia (send bloqueado por back-pressure TCP). Simétrico ao
            // pre-check de MAX_MESSAGE_LENGTH — descarta, preserva o texto.
            chatList.getItems().add(Message.system(
                    "Message queue full (" + Config.OUTBOX_CAPACITY + "). "
                            + "Wait for pending messages to drain."));
            return;
        }
        messageField.clear();
        messageField.requestFocus();
    }

    /**
     * Adiciona uma mensagem recebida à lista do chat.
     * Chamado pelo callback registrado em {@link Connection#setCallbacks},
     * sempre via {@code Platform.runLater} — já está na FX Thread.
     */
    void addMessage(Message message) {
        chatList.getItems().add(message);
    }

    /**
     * Atualiza UI com notificações de status.
     * Chamado pelo callback de {@link Connection#setCallbacks} via
     * {@code Platform.runLater}. É um switch STATEMENT (não expression), logo
     * NÃO há exaustividade em tempo de compilação; o {@code default} fail-fast
     * garante que um valor novo de {@link ConnectionStatus} não tratado falhe
     * imediatamente em runtime em vez de virar um no-op silencioso.
     */
    void handleConnectionStatus(ConnectionStatus status) {
        switch (status) {
            case DISCONNECTED -> {
                setInputEnabled(false);
                chatList.getItems().add(Message.system("Server disconnected. Reconnecting..."));
            }
            case RECONNECTED -> {
                setInputEnabled(true);
                chatList.getItems().add(Message.system("Server reconnected."));
            }
            case FAILED -> {
                setInputEnabled(false);
                chatList.getItems().add(Message.system("Failed to reconnect. Please close and try again."));
            }
            default -> throw new IllegalStateException("Unhandled ConnectionStatus: " + status);
        }
    }

    /** Habilita/desabilita controles de envio. Usado durante reconexão para impedir envios que seriam descartados. */
    private void setInputEnabled(boolean enabled) {
        messageField.setDisable(!enabled);
        sendButton.setDisable(!enabled);
    }

    // === Seams de teste (package-private) — não usados em produção ===

    /**
     * Injeta a {@link Connection} e inicia a sender thread SEM passar por
     * {@link #initData}, que chama {@code chatList.setCellFactory} e exigiria o
     * FXML carregado (toolkit JavaFX). Permite fixar sem o toolkit a invariante
     * FIFO do {@link #outbox} drenado por uma única sender thread. (F11)
     */
    void startSenderForTest(Connection connection) {
        this.connection = connection;
        startSender();
    }

    /**
     * Enfileira direto no {@link #outbox} — espelha o {@code offer} de {@link #onSend}.
     *
     * @return {@code true} se a mensagem coube; {@code false} se o outbox estava cheio
     */
    boolean enqueueForTest(Message message) {
        return outbox.offer(message);
    }
}
