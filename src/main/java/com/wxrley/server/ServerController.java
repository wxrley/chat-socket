package com.wxrley.server;

import com.wxrley.config.Config;
import com.wxrley.utils.ListViewUtils;

import javafx.application.Platform;
import javafx.fxml.FXML;
import javafx.scene.control.Button;
import javafx.scene.control.ListView;

/**
 * Controller da UI do servidor — toggle start/stop e log em tempo real.
 * Cria {@link Server} sob demanda com callback de log roteado à FX Thread.
 *
 * @see Server
 * @see ServerFXMain
 */
public class ServerController {

    @FXML
    private Button toggleButton;
    @FXML
    private ListView<String> logList;

    private Server server;

    /**
     * Liga o auto-scroll do {@code logList} a cada entrada nova. As adições ao log chegam
     * pela FX Thread via o {@code Platform.runLater} do callback registrado em
     * {@link #onToggleServer}, então o listener não precisa reagendar nada.
     */
    @FXML
    public void initialize() {
        ListViewUtils.autoScrollToLast(logList);
    }

    /**
     * Alterna o servidor entre rodando e parado.
     * Bind falhou (porta ocupada) → texto permanece "Start" para refletir o estado real.
     * Callback de {@code onAction} do {@code toggleButton} (ligado no {@code server.fxml}).
     */
    @FXML
    private void onToggleServer() {
        if (server == null || !server.isRunning()) {
            server = new Server(Config.SERVER_PORT, message ->
                    Platform.runLater(() -> logList.getItems().add(message))
            );
            server.start();
            if (server.isRunning()) {
                toggleButton.setText("Stop");
            }
        } else {
            stopServer();
        }
    }

    /**
     * Para o servidor e reseta o botão.
     * Chamado por {@link #onToggleServer()} e por {@code ServerFXMain.start}
     * no {@code onCloseRequest} da janela.
     */
    void stopServer() {
        if (server != null && server.isRunning()) {
            server.stop();
            toggleButton.setText("Start");
        }
    }
}
