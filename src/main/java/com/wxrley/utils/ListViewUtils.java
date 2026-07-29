package com.wxrley.utils;

import javafx.collections.ListChangeListener;
import javafx.scene.control.ListView;

/**
 * Utilitário de {@link ListView} compartilhado pelas UIs dos dois apps.
 *
 * Usado por {@code ChatController.initialize} (lista de mensagens do cliente) e
 * {@code ServerController.initialize} (log do servidor).
 */
public final class ListViewUtils {

    private ListViewUtils() {}

    /**
     * Mantém o {@code listView} rolado até o último item, reagindo a cada mudança na
     * lista de itens.
     *
     * O listener roda na FX Thread e NÃO usa {@code Platform.runLater} próprio: toda
     * mutação das listas envolvidas já chega pela FX Thread — as mensagens do chat pelos
     * callbacks de {@code Connection}, as linhas de log pelo {@code Consumer} que
     * {@code ServerController} embrulha em {@code Platform.runLater} —, então um runLater
     * aqui só somaria um tick sem efeito.
     *
     * O listener é registrado na {@code ObservableList} corrente e acompanha o
     * {@link ListView} por toda a sua vida (não há caminho de remoção). Um
     * {@code setItems} posterior trocaria a lista e deixaria o listener preso à antiga —
     * nenhum caller faz isso, e quem vier a fazer precisa registrar de novo.
     *
     * @param <T>      tipo do item exibido
     * @param listView lista a manter rolada no fim
     */
    public static <T> void autoScrollToLast(ListView<T> listView) {
        listView.getItems().addListener((ListChangeListener<T>) change -> {
            if (!listView.getItems().isEmpty()) {
                listView.scrollTo(listView.getItems().size() - 1);
            }
        });
    }
}
