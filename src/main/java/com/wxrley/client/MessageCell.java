package com.wxrley.client;

import com.wxrley.model.Message;
import com.wxrley.enums.MessageType;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.control.ListCell;
import javafx.scene.layout.HBox;
import javafx.scene.layout.VBox;
import javafx.scene.text.Text;
import javafx.scene.text.TextFlow;

/**
 * Célula custom do {@code ListView} renderizando cada mensagem como bolha.
 * JavaFX reutiliza instâncias para otimizar memória — quando há item,
 * {@link #updateItem} limpa e reaplica estilos antes de renderizar; quando a
 * célula fica vazia, o gráfico é desanexado ({@code setGraphic(null)}).
 *
 * Diferencia mensagens próprias (direita, fundo preto), de outros usuários
 * (esquerda, fundo cinza) e de sistema (centralizadas, fundo transparente).
 *
 * Registrada por {@link ChatController#initData} via {@code setCellFactory}.
 *
 * @see ChatController
 */
public class MessageCell extends ListCell<Message> {

    private static final int BUBBLE_SPACING_PX = 2;
    private static final int CONTAINER_PADDING_PX = 5;
    private static final int BUBBLE_PADDING_PX = 8;
    private static final int MAX_BUBBLE_WIDTH_PX = 250;

    private final String localUserName;
    private final Pattern namePattern;
    private final HBox container = new HBox();
    private final VBox bubble = new VBox(BUBBLE_SPACING_PX);
    private final TextFlow messageFlow = new TextFlow();
    private final HBox timeContainer = new HBox();
    private final Text timeText = new Text();

    /**
     * Cria uma célula que renderiza mensagens para o usuário local informado.
     *
     * Pré-compila o {@link Pattern} de destaque do nome uma vez por célula
     * (reusado em cada {@link #updateItem}) e monta a hierarquia de nós da bolha.
     *
     * @param localUserName nome do usuário local — usado para diferenciar
     *                      mensagens próprias e destacar menções em SYSTEM.
     */
    public MessageCell(String localUserName) {
        this.localUserName = localUserName;
        // \b (word-boundary) falha quando o nome TERMINA (ou começa) com caractere
        // NÃO-word, que User.validate permite (ex.: "alice!"): \b exige transição
        // word↔non-word nas BORDAS do nome, então "alice!" em "alice! joined." não
        // casaria (entre '!' e ' ' não há \b — ambos non-word). Underscore não serve
        // de exemplo: '_' é word char (\w = [a-zA-Z0-9_]), logo \b e os lookarounds
        // o tratam igual. Lookarounds ancorados em letra/dígito/underscore
        // (\p{L}\p{N}_, já Unicode — dispensam o flag UNICODE_CHARACTER_CLASS)
        // checam "nome não-adjacente a char de palavra" nas bordas reais do match,
        // independentemente de elas serem word ou não: fixa o destaque sem
        // over-match ("alice" dentro de "malice" segue sem casar).
        this.namePattern = Pattern.compile(
                "(?<![\\p{L}\\p{N}_])" + Pattern.quote(localUserName) + "(?![\\p{L}\\p{N}_])");

        container.setPadding(new Insets(CONTAINER_PADDING_PX));
        bubble.setPadding(new Insets(BUBBLE_PADDING_PX));
        bubble.setMaxWidth(MAX_BUBBLE_WIDTH_PX);

        timeText.getStyleClass().add("text-time");
        timeContainer.getChildren().add(timeText);

        bubble.getChildren().addAll(messageFlow, timeContainer);
        container.getChildren().add(bubble);
    }

    /**
     * Renderiza a célula como bolha. Em célula vazia ou {@code message == null}
     * (slots reaproveitados pelo {@code ListView}), desanexa o gráfico
     * ({@code setGraphic(null)}) e retorna — preserva o contrato de
     * {@link ListCell#updateItem}. Caso contrário limpa os estilos remanescentes
     * do nó reaproveitado e despacha conforme o tipo: {@code SYSTEM} centralizada,
     * própria (sender == localUserName) à direita, demais à esquerda.
     *
     * O que precisa ser limpo aqui é só o que ACUMULA na reutilização da célula: os
     * filhos do {@link TextFlow} e as classes de estilo da bolha. Alinhamento não
     * acumula — os três métodos de render reescrevem {@code container},
     * {@code bubble} e {@code timeContainer} —, então um reset aqui seria sempre
     * sobrescrito. Um novo ramo de render precisa manter esse contrato.
     */
    @Override
    protected void updateItem(Message message, boolean empty) {
        super.updateItem(message, empty);

        if (empty || message == null) {
            setGraphic(null);
            return;
        }

        messageFlow.getChildren().clear();
        bubble.getStyleClass().removeAll("bubble-system", "bubble-user", "bubble-other");

        String senderName = message.sender().name();
        String content = message.content();
        timeText.setText(message.timestamp());

        if (message.type() == MessageType.SYSTEM) {
            renderSystemMessage(content);
        } else if (senderName.equals(localUserName)) {
            renderUserMessage(content);
        } else {
            renderOtherMessage(senderName, content);
        }

        setGraphic(container);
    }

    /**
     * Renderiza mensagem de sistema centralizada com destaque para o nome do
     * usuário local quando presente no conteúdo.
     *
     * Loop sobre TODAS as ocorrências do nome — {@code matcher.find()} chamado
     * uma única vez estilizaria apenas o primeiro match, deixando ocorrências
     * subsequentes ("alice joined. alice was here." → segunda "alice" sem
     * destaque). Cursor avança por cada match: o prefixo antes do match recebe
     * {@code text-system}, o próprio nome recebe {@code text-name-system}, e o
     * ciclo se repete.
     *
     * Sem nenhum match: o conteúdo inteiro vai como {@code text-system}.
     */
    private void renderSystemMessage(String content) {
        bubble.getStyleClass().add("bubble-system");
        timeContainer.setAlignment(Pos.CENTER);
        bubble.setAlignment(Pos.CENTER);
        container.setAlignment(Pos.CENTER);

        Matcher matcher = namePattern.matcher(content);
        int cursor = 0;
        boolean matched = false;
        while (matcher.find()) {
            matched = true;
            if (matcher.start() > cursor) {
                addText(content.substring(cursor, matcher.start()), "text-system");
            }
            addText(localUserName, "text-name-system");
            cursor = matcher.end();
        }
        if (!matched) {
            addText(content, "text-system");
            return;
        }
        if (cursor < content.length()) {
            addText(content.substring(cursor), "text-system");
        }
    }

    /** Renderiza mensagem do usuário local, alinhada à direita. */
    private void renderUserMessage(String content) {
        bubble.getStyleClass().add("bubble-user");
        timeContainer.setAlignment(Pos.BOTTOM_RIGHT);
        bubble.setAlignment(Pos.TOP_LEFT);
        container.setAlignment(Pos.CENTER_RIGHT);

        addText(content, "text-user");
    }

    /** Renderiza mensagem de outro usuário com o nome do remetente em destaque. */
    private void renderOtherMessage(String senderName, String content) {
        bubble.getStyleClass().add("bubble-other");
        timeContainer.setAlignment(Pos.BOTTOM_RIGHT);
        bubble.setAlignment(Pos.TOP_LEFT);
        container.setAlignment(Pos.CENTER_LEFT);

        addText(senderName + ": ", "text-name-message");
        addText(content, "text-other");
    }

    /** Adiciona um {@link Text} estilizado ao {@link TextFlow} — permite mistura de estilos no mesmo balão. */
    private void addText(String content, String styleClass) {
        Text text = new Text(content);
        text.getStyleClass().add(styleClass);
        messageFlow.getChildren().add(text);
    }
}
