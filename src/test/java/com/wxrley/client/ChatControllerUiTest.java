package com.wxrley.client;

import com.wxrley.config.Config;
import com.wxrley.enums.ConnectionStatus;
import com.wxrley.enums.MessageType;
import com.wxrley.model.Message;
import com.wxrley.model.User;

import javafx.fxml.FXMLLoader;
import javafx.scene.Node;
import javafx.scene.Parent;
import javafx.scene.control.Button;
import javafx.scene.control.ListView;
import javafx.scene.control.TextArea;
import javafx.stage.Stage;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.testfx.framework.junit5.ApplicationTest;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Testes da camada de UI do {@link ChatController} com o toolkit JavaFX ativo:
 * o gating do input por {@link ConnectionStatus} e o feedback de {@code onSend}.
 *
 * Por que vale: esses ramos são comportamento visível ao usuário que o
 * {@code ChatControllerTest} não alcança (lá o seam cobre só a ordem FIFO do outbox).
 * Invariantes fixadas:
 * <ul>
 *   <li>DISCONNECTED/FAILED desabilitam o input; RECONNECTED reabilita;</li>
 *   <li>{@code onSend} sem conexão, vazio, longo demais e válido produz o
 *       feedback/efeito certo (mensagem SYSTEM, limpeza do campo, ou no-op
 *       silencioso para o campo vazio);</li>
 *   <li>uma falha de envio NOMEIA a mensagem perdida, em vez de um aviso genérico —
 *       cada linha presta conta de uma perda distinta.</li>
 * </ul>
 *
 * Carrega o {@code chat.fxml} REAL e dispara {@code onSend} pelo {@code sendButton}
 * (o handler é {@code private}; o botão é a forma legítima de invocá-lo, e ainda
 * exercita o {@code onAction="#onSend"} do FXML). O feedback é observado inline —
 * mensagens SYSTEM no {@code chatList} e estado dos controles — sem hook de teste
 * na classe de produção. Toda mutação/leitura de nó acontece na FX Thread via
 * {@code interact}.
 *
 * @see ChatController#handleConnectionStatus(ConnectionStatus)
 * @see ChatControllerTest
 */
@DisplayName("ChatController UI (status gating + onSend feedback)")
class ChatControllerUiTest extends ApplicationTest {

    @Override
    public void start(Stage stage) {
        // Só precisa do toolkit ativo; o FXML é carregado por teste em loadChat().
    }

    // === Status gating ===

    @Test
    @DisplayName("DISCONNECTED disables the message field and send button")
    void disconnectedDisablesInput() {
        FXMLLoader loader = loadChat();
        boolean[] disabled = disabledStateAfter(loader.getController(), loader.getRoot(), ConnectionStatus.DISCONNECTED);
        assertTrue(disabled[0], "messageField should be disabled while reconnecting");
        assertTrue(disabled[1], "sendButton should be disabled while reconnecting");
    }

    @Test
    @DisplayName("RECONNECTED re-enables input after a disconnect")
    void reconnectedReEnablesInput() {
        FXMLLoader loader = loadChat();
        // DISCONNECTED primeiro: comprova a REABILITAÇÃO, não um estado default.
        boolean[] disabled = disabledStateAfter(loader.getController(), loader.getRoot(),
                ConnectionStatus.DISCONNECTED, ConnectionStatus.RECONNECTED);
        assertFalse(disabled[0], "messageField should be re-enabled after reconnecting");
        assertFalse(disabled[1], "sendButton should be re-enabled after reconnecting");
    }

    @Test
    @DisplayName("FAILED keeps input disabled")
    void failedDisablesInput() {
        FXMLLoader loader = loadChat();
        boolean[] disabled = disabledStateAfter(loader.getController(), loader.getRoot(), ConnectionStatus.FAILED);
        assertTrue(disabled[0], "messageField should stay disabled after reconnection fails");
        assertTrue(disabled[1], "sendButton should stay disabled after reconnection fails");
    }

    // === onSend feedback ===

    @Test
    @DisplayName("onSend with no connection shows a 'not connected' system message")
    void onSendWithoutConnectionWarns() {
        Parent root = loadChat().getRoot();
        // Sem initData → connection == null → ramo "not connected".
        List<Message> items = fireSend(root, "hello");
        assertEquals(1, items.size(), "exactly one feedback message");
        assertEquals(MessageType.SYSTEM, items.get(0).type());
        assertTrue(items.get(0).content().contains("Not connected"),
                "should warn the message was not sent");
    }

    @Test
    @DisplayName("onSend with a blank message is a no-op")
    void onSendBlankIsNoOp() {
        FXMLLoader loader = loadChat();
        ChatController controller = loader.getController();
        Parent root = loader.getRoot();
        connect(controller);
        String[] remaining = new String[1];
        List<Message> items = new ArrayList<>();
        interact(() -> {
            field(root).setText("   ");
            send(root).fire();
            items.addAll(chatItems(root));
            remaining[0] = field(root).getText();
        });
        controller.shutdown();
        assertTrue(items.isEmpty(), "blank message produces no feedback and is not sent");
        assertEquals("   ", remaining[0], "field is left untouched on a no-op");
    }

    @Test
    @DisplayName("onSend over the length limit shows a 'too long' system message")
    void onSendTooLongWarns() {
        FXMLLoader loader = loadChat();
        ChatController controller = loader.getController();
        Parent root = loader.getRoot();
        connect(controller);
        String oversized = "x".repeat(Config.MAX_MESSAGE_LENGTH + 1);
        List<Message> items = new ArrayList<>();
        interact(() -> {
            field(root).setText(oversized);
            send(root).fire();
            items.addAll(chatItems(root));
        });
        controller.shutdown();
        assertEquals(1, items.size(), "exactly one feedback message");
        assertEquals(MessageType.SYSTEM, items.get(0).type());
        assertTrue(items.get(0).content().contains("too long"),
                "should warn the message exceeds the limit");
    }

    @Test
    @DisplayName("onSend with a valid message clears the field and adds no error")
    void onSendValidClearsField() {
        FXMLLoader loader = loadChat();
        ChatController controller = loader.getController();
        Parent root = loader.getRoot();
        connect(controller);
        String[] remaining = new String[1];
        List<Message> items = new ArrayList<>();
        interact(() -> {
            field(root).setText("hello world");
            send(root).fire();
            remaining[0] = field(root).getText();
            items.addAll(chatItems(root));
        });
        controller.shutdown();
        assertEquals("", remaining[0], "field is cleared after a successful enqueue");
        assertTrue(items.isEmpty(), "no SYSTEM feedback is shown on success");
    }

    @Test
    @DisplayName("onSend with a Unicode-whitespace-only message is a no-op (strip, not trim)")
    void onSendUnicodeWhitespaceIsNoOp() {
        // Pina o gate de branco: onSend usa String.strip() (Unicode-aware), não trim() (ASCII-only).
        // Em-spaces (U+2003) NÃO são removidos por trim(), mas SÃO por strip() — então a
        // mensagem deve ser no-op (sem envio, sem feedback, campo intocado). Uma regressão
        // strip()→trim() entraria no caminho de sucesso e limparia o campo, falhando aqui.
        FXMLLoader loader = loadChat();
        ChatController controller = loader.getController();
        Parent root = loader.getRoot();
        connect(controller);
        // Dois U+2003 (EM SPACE) construídos por code point — sem escape no literal
        // (evita ambiguidade de backslash e deixa explícito que NÃO é espaço ASCII).
        String emSpaces = new String(new int[]{0x2003, 0x2003}, 0, 2);
        String[] remaining = new String[1];
        List<Message> items = new ArrayList<>();
        interact(() -> {
            field(root).setText(emSpaces);
            send(root).fire();
            items.addAll(chatItems(root));
            remaining[0] = field(root).getText();
        });
        controller.shutdown();
        assertTrue(items.isEmpty(),
                "Unicode-whitespace-only message must be a no-op (no SYSTEM feedback)");
        assertEquals(emSpaces, remaining[0],
                "field must be left untouched — strip() makes it a no-op; trim() would clear it on success");
    }

    @Test
    @DisplayName("a failed send names the lost message instead of a generic notice")
    void sendFailureNamesTheLostMessage() {
        // Ramo de IOException do processSendQueue: o take() já tirou a mensagem da fila e
        // nada a reenfileira, então a perda é definitiva e o feedback precisa dizer QUAL
        // mensagem morreu. Uma regressão para um texto genérico deixaria N perdas
        // indistinguíveis na UI.
        FXMLLoader loader = loadChat();
        ChatController controller = loader.getController();
        Parent root = loader.getRoot();
        interact(() -> controller.initData(new User("alice"), failingFake()));

        interact(() -> {
            field(root).setText("meet me at the usual place");
            send(root).fire();
        });

        // O feedback chega por Platform.runLater a partir da sender thread — poll com
        // deadline, sem sleep fixo.
        List<Message> items = awaitChatItems(root, 1);
        controller.shutdown();

        assertEquals(1, items.size(), "exactly one feedback message per lost message");
        assertEquals(MessageType.SYSTEM, items.get(0).type());
        assertTrue(items.get(0).content().contains("meet me at the usual place"),
                "the feedback must name the message that was lost; got: " + items.get(0).content());
    }

    // === Helpers ===

    /** Carrega o {@code chat.fxml} no toolkit. Espelha o {@link FxmlWiringTest}. */
    private FXMLLoader loadChat() {
        FXMLLoader[] holder = new FXMLLoader[1];
        Throwable[] error = new Throwable[1];
        interact(() -> {
            try {
                FXMLLoader loader = new FXMLLoader(getClass().getResource("/fxml/chat.fxml"));
                loader.load();
                holder[0] = loader;
            } catch (Throwable t) {
                error[0] = t;
            }
        });
        if (error[0] != null) {
            throw new AssertionError("chat.fxml failed to load", error[0]);
        }
        return holder[0];
    }

    /** Injeta um {@link User} e uma {@link Connection} conectada via {@code initData} (na FX Thread). */
    private void connect(ChatController controller) {
        interact(() -> controller.initData(new User("alice"), connectedFake()));
    }

    /** Escreve {@code text}, dispara o sendButton e devolve uma cópia dos itens do chatList (FX Thread). */
    private List<Message> fireSend(Parent root, String text) {
        List<Message> items = new ArrayList<>();
        interact(() -> {
            field(root).setText(text);
            send(root).fire();
            items.addAll(chatItems(root));
        });
        return items;
    }

    /**
     * Aplica a sequência de status e devolve o estado {@code disabled} de
     * [messageField, sendButton]. Mutação e leitura no mesmo tick da FX Thread;
     * a presença dos nós é afirmada fora dela para não engolir falha de setup.
     */
    private boolean[] disabledStateAfter(ChatController controller, Parent root,
                                         ConnectionStatus... sequence) {
        boolean[] disabled = new boolean[2];
        boolean[] found = new boolean[2];
        interact(() -> {
            for (ConnectionStatus status : sequence) {
                controller.handleConnectionStatus(status);
            }
            Node messageField = field(root);
            Node sendButton = send(root);
            found[0] = messageField != null;
            found[1] = sendButton != null;
            if (messageField != null) disabled[0] = messageField.isDisabled();
            if (sendButton != null) disabled[1] = sendButton.isDisabled();
        });
        assertTrue(found[0] && found[1], "chat.fxml must expose #messageField and #sendButton");
        return disabled;
    }

    /**
     * Espera o {@code chatList} acumular {@code expected} itens e devolve uma cópia.
     * Cada iteração é um round-trip real pela FX Thread (que também drena o
     * {@code Platform.runLater} pendente da sender thread), então o loop não é busy-spin
     * e a asserção não depende de sleep fixo.
     */
    private List<Message> awaitChatItems(Parent root, int expected) {
        List<Message> items = new ArrayList<>();
        long deadline = System.currentTimeMillis() + 3000;
        while (System.currentTimeMillis() < deadline) {
            items.clear();
            interact(() -> items.addAll(chatItems(root)));
            if (items.size() >= expected) {
                break;
            }
        }
        return items;
    }

    /** Cria uma conexão falsa "conectada" cujo envio SEMPRE falha — exercita o feedback de perda. */
    private static Connection failingFake() {
        return new Connection() {
            @Override
            public void send(Message message) throws IOException {
                throw new IOException("simulated send failure");
            }

            @Override
            public boolean isConnected() {
                return true;
            }

            @Override
            public void close() {
            }
        };
    }

    /** Cria uma conexão falsa "conectada" que aceita envios sem lançar, para exercitar os ramos de {@code onSend}. */
    private static Connection connectedFake() {
        return new Connection() {
            @Override
            public void send(Message message) {
                // no-op: os testes verificam o feedback de onSend, não a entrega
                // (a ordem de entrega já é coberta por ChatControllerTest).
            }

            @Override
            public boolean isConnected() {
                return true;
            }

            @Override
            public void close() {
            }
        };
    }

    private static TextArea field(Parent root) {
        return (TextArea) root.lookup("#messageField");
    }

    private static Button send(Parent root) {
        return (Button) root.lookup("#sendButton");
    }

    @SuppressWarnings("unchecked")
    private static List<Message> chatItems(Parent root) {
        return new ArrayList<>(((ListView<Message>) root.lookup("#chatList")).getItems());
    }
}
