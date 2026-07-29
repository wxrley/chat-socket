package com.wxrley.client;

import com.wxrley.config.Config;
import com.wxrley.model.Message;
import com.wxrley.model.User;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Testes do caminho de envio do {@link ChatController} — fixa a invariante FIFO
 * do {@code outbox}: uma ÚNICA sender thread drena a fila, e é ela que preserva a
 * ordem, porque o lock de {@code Connection.send} é não-justo e não promete ordem
 * de entrada.
 * Sem toolkit JavaFX, via seams package-private
 * ({@link ChatController#startSenderForTest}/{@link ChatController#enqueueForTest}).
 * Uma regressão que troque a fila+sender única por
 * uma virtual thread por mensagem reordenaria os envios e este teste falharia. (F11)
 */
@DisplayName("ChatController outbox sender")
class ChatControllerTest {

    @Test
    @DisplayName("single sender thread drains the outbox in exact FIFO order")
    @Timeout(value = 10, unit = TimeUnit.SECONDS)
    void outboxPreservesFifoOrder() throws Exception {
        // n <= OUTBOX_CAPACITY garante que todo offer caiba mesmo se a sender
        // ainda não drenou nada — sem isso o offer poderia devolver false.
        int n = Config.OUTBOX_CAPACITY;
        List<Message> received = new CopyOnWriteArrayList<>();
        CountDownLatch latch = new CountDownLatch(n);

        // Connection de gravação: registra a ordem de chamada de send() e nunca
        // lança IOException — assim processSendQueue não cai no ramo de feedback
        // (Platform.runLater), que exigiria o toolkit JavaFX.
        Connection recording = new Connection() {
            @Override
            public void send(Message message) {
                received.add(message);
                latch.countDown();
            }

            @Override
            public boolean isConnected() {
                return true;
            }

            @Override
            public void close() {
            }
        };

        ChatController controller = new ChatController();
        controller.startSenderForTest(recording);

        User user = new User("alice");
        List<Message> sent = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            Message message = new Message(user, "msg-" + i);
            sent.add(message);
            assertTrue(controller.enqueueForTest(message),
                    "enqueue should fit within OUTBOX_CAPACITY");
        }

        assertTrue(latch.await(5, TimeUnit.SECONDS),
                "the single sender thread should drain every enqueued message");
        controller.shutdown();

        assertEquals(sent, received,
                "a single sender thread must deliver messages in FIFO order "
                        + "(regression: one virtual thread per message would reorder)");
    }

    @Test
    @DisplayName("preview keeps a short message untouched")
    void previewKeepsShortContent() {
        assertEquals("meet me at the usual place",
                ChatController.preview("meet me at the usual place"));
    }

    @Test
    @DisplayName("preview collapses whitespace runs, including the newlines content allows")
    void previewCollapsesWhitespace() {
        // Message.content aceita \n (mensagens multi-linha); no feedback ele quebraria
        // a bolha SYSTEM em várias linhas, porque MessageCell renderiza com Text.
        assertEquals("first second third",
                ChatController.preview("  first\nsecond \t third  "));
    }

    @Test
    @DisplayName("preview truncates past the limit and marks it")
    void previewTruncatesLongContent() {
        String result = ChatController.preview("x".repeat(60));
        assertEquals("x".repeat(40) + "...", result);
    }

    @Test
    @DisplayName("preview does NOT truncate content exactly at the limit (boundary)")
    void previewKeepsContentAtTheLimit() {
        // Fronteira `<=`: uma regressão para `<` cortaria a maior mensagem que cabe
        // inteira, e o teste acima (60 chars) não acusaria.
        String atLimit = "x".repeat(40);
        assertEquals(atLimit, ChatController.preview(atLimit));
    }

    @Test
    @DisplayName("preview never splits a surrogate pair at the cut")
    void previewDoesNotSplitSurrogatePair() {
        // 39 chars + emoji (2 chars UTF-16) = o corte em 40 cairia NO MEIO do par.
        // Recuar para 39 preserva o code point; cortar em 40 renderizaria '�'.
        String content = "x".repeat(39) + "😀" + "tail";
        assertEquals("x".repeat(39) + "...", ChatController.preview(content));
    }
}
