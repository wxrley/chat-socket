package com.wxrley.client;

import com.wxrley.enums.MessageType;
import com.wxrley.model.Message;
import com.wxrley.model.User;

import javafx.geometry.Pos;
import javafx.scene.layout.HBox;
import javafx.scene.layout.VBox;
import javafx.scene.text.Text;
import javafx.scene.text.TextFlow;
import javafx.stage.Stage;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.testfx.framework.junit5.ApplicationTest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Testes de renderização do {@link MessageCell} via TestFX.
 *
 * Cobre os ramos de {@code MessageCell.updateItem}: célula vazia, mensagem
 * própria, de outro usuário e de sistema (incl. o destaque do nome local —
 * uma única ocorrência — em {@code MessageCell.renderSystemMessage},
 * alimentado pelo {@code MessageCell.namePattern} pré-compilado). O caminho
 * de múltiplas ocorrências (a razão de ser do loop) fica fora deste escopo.
 * Não toca em rede nem em modais — chama {@code updateItem} direto, fora da
 * virtualização do {@code ListView}, via uma subclasse de teste no mesmo
 * pacote.
 */
@DisplayName("MessageCell (rendering)")
class MessageCellTest extends ApplicationTest {

    private static final String LOCAL = "alice";

    /** Expõe o {@code updateItem} protegido para invocação determinística. */
    private static final class TestableCell extends MessageCell {
        TestableCell() { super(LOCAL); }
        void render(Message m, boolean empty) { updateItem(m, empty); }
    }

    @Override
    public void start(Stage stage) {
        // Só precisa do toolkit ativo; nenhuma cena é necessária para o updateItem.
    }

    private VBox bubbleOf(TestableCell cell) {
        HBox container = (HBox) cell.getGraphic();
        return (VBox) container.getChildren().get(0);
    }

    private TextFlow flowOf(VBox bubble) {
        return (TextFlow) bubble.getChildren().get(0);
    }

    @Test
    @DisplayName("empty cell renders no graphic")
    void emptyCellHasNoGraphic() {
        TestableCell cell = new TestableCell();
        interact(() -> cell.render(null, true));
        assertNull(cell.getGraphic(), "empty cell must not have a graphic");
    }

    @Test
    @DisplayName("own message → bubble-user, content only")
    void ownMessageRendersAsUserBubble() {
        TestableCell cell = new TestableCell();
        Message m = new Message(new User(LOCAL), "hi there", MessageType.CHAT);
        interact(() -> cell.render(m, false));

        VBox bubble = bubbleOf(cell);
        assertTrue(bubble.getStyleClass().contains("bubble-user"),
                "own message must use bubble-user");
        assertEquals("hi there", ((Text) flowOf(bubble).getChildren().get(0)).getText());
    }

    @Test
    @DisplayName("other user's message → bubble-other, 'name: content'")
    void otherMessageRendersAsOtherBubbleWithSenderName() {
        TestableCell cell = new TestableCell();
        Message m = new Message(new User("bob"), "hello", MessageType.CHAT);
        interact(() -> cell.render(m, false));

        VBox bubble = bubbleOf(cell);
        assertTrue(bubble.getStyleClass().contains("bubble-other"),
                "another user's message must use bubble-other");
        TextFlow flow = flowOf(bubble);
        assertEquals("bob: ", ((Text) flow.getChildren().get(0)).getText());
        assertEquals("hello", ((Text) flow.getChildren().get(1)).getText());
    }

    @Test
    @DisplayName("system message → bubble-system")
    void systemMessageRendersAsSystemBubble() {
        TestableCell cell = new TestableCell();
        Message m = Message.system("Server reconnected.");
        interact(() -> cell.render(m, false));

        assertTrue(bubbleOf(cell).getStyleClass().contains("bubble-system"),
                "system message must use bubble-system");
    }

    @Test
    @DisplayName("a reused cell reapplies every alignment when the message type changes")
    void reusedCellReappliesAlignmentAcrossTypes() {
        // Cenário real da virtualização: o ListView reaproveita a MESMA célula para
        // mensagens de tipos diferentes. Cada render* reescreve os TRÊS alinhamentos
        // (container, bubble, timeContainer), então nenhum alinhamento do item anterior
        // sobrevive — é essa invariante que dispensa um reset em updateItem. Um ramo de
        // render que esqueça um dos três deixa a bolha herdar a posição da mensagem
        // anterior, e é isso que este teste pega.
        TestableCell cell = new TestableCell();

        interact(() -> cell.render(Message.system("alice joined."), false));
        assertAlignment(cell, Pos.CENTER, Pos.CENTER, Pos.CENTER);

        interact(() -> cell.render(new Message(new User(LOCAL), "mine", MessageType.CHAT), false));
        assertAlignment(cell, Pos.CENTER_RIGHT, Pos.TOP_LEFT, Pos.BOTTOM_RIGHT);

        interact(() -> cell.render(new Message(new User("bob"), "theirs", MessageType.CHAT), false));
        assertAlignment(cell, Pos.CENTER_LEFT, Pos.TOP_LEFT, Pos.BOTTOM_RIGHT);
    }

    /** Asserta o alinhamento dos três nós da bolha, na ordem container, bubble, timeContainer. */
    private void assertAlignment(TestableCell cell, Pos container, Pos bubble, Pos timeContainer) {
        HBox root = (HBox) cell.getGraphic();
        VBox bubbleBox = (VBox) root.getChildren().get(0);
        assertEquals(container, root.getAlignment(), "container alignment");
        assertEquals(bubble, bubbleBox.getAlignment(), "bubble alignment");
        assertEquals(timeContainer, ((HBox) bubbleBox.getChildren().get(1)).getAlignment(),
                "time container alignment");
    }

    @Test
    @DisplayName("system message highlights the local user's name (text-name-system)")
    void systemMessageHighlightsLocalName() {
        TestableCell cell = new TestableCell();
        Message m = Message.system("alice joined.");
        interact(() -> cell.render(m, false));

        TextFlow flow = flowOf(bubbleOf(cell));
        boolean highlighted = flow.getChildren().stream()
                .anyMatch(n -> n instanceof Text t
                        && t.getStyleClass().contains("text-name-system")
                        && t.getText().equals(LOCAL));
        assertTrue(highlighted,
                "the local user's name must receive the text-name-system class");
    }
}
