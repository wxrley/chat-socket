package com.wxrley.utils;

import javafx.application.Platform;
import javafx.scene.control.Alert;

/**
 * Diálogos de erro modais para a UI do cliente.
 *
 * Usado por {@code LoginController.validateInputs}, {@code LoginController.handleConnectionError}
 * e {@code LoginController.handleScreenLoadError}.
 */
public final class AlertUtils {

    private AlertUtils() {}

    /**
     * Exibe um {@link Alert} de erro com título e mensagem.
     * Thread-safe: se invocado fora da FX Thread, re-agenda via
     * {@link Platform#runLater(Runnable)} para evitar {@link IllegalStateException}
     * do toolkit.
     *
     * ATENÇÃO de contrato: o ramo off-FX-thread é ASSÍNCRONO (fire-and-forget) —
     * apenas enfileira o show e RETORNA imediatamente, sem o {@link Alert#showAndWait()}
     * bloqueante do ramo on-thread. Um caller fora da FX Thread NÃO deve assumir
     * que o modal já foi exibido/fechado quando este método retorna. Todos os
     * callers atuais ({@code LoginController}) já rodam na FX Thread; o ramo
     * off-thread é só blindagem. (F8)
     *
     * @param title título da janela do {@link Alert}
     * @param message corpo descritivo do erro
     */
    public static void showError(String title, String message) {
        if (!Platform.isFxApplicationThread()) {
            Platform.runLater(() -> showError(title, message));
            return;
        }

        Alert alert = new Alert(Alert.AlertType.ERROR);
        alert.setTitle(title);
        alert.setHeaderText(null);
        alert.setContentText(message);
        alert.showAndWait();
    }
}
