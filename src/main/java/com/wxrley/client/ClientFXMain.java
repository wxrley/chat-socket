package com.wxrley.client;

import com.wxrley.config.Config;
import com.wxrley.utils.SceneUtils;

import javafx.application.Application;
import javafx.application.Platform;
import javafx.fxml.FXMLLoader;
import javafx.scene.Scene;
import javafx.stage.Stage;

/**
 * Aplicação JavaFX do cliente.
 *
 * Exibe a tela de login ({@code /fxml/login.fxml}, ligada a {@link LoginController});
 * o {@code onCloseRequest} aqui cobre o fechamento antes de conectar — após a
 * conexão, {@link ChatController#setStage(Stage)} (chamado por
 * {@code LoginController.loadChatScreen}) sobrescreve esse handler.
 *
 * Carregada por {@link ClientLauncher} via {@code Application.launch}.
 *
 * @see ClientLauncher
 * @see LoginController
 */
public class ClientFXMain extends Application {

    @Override
    public void start(Stage stage) throws Exception {
        FXMLLoader loader = new FXMLLoader(getClass().getResource("/fxml/login.fxml"));
        Scene scene = new Scene(loader.load());
        SceneUtils.applyTheme(scene);

        stage.setTitle(Config.APP_TITLE);
        stage.setScene(scene);
        stage.setMinWidth(Config.MIN_WINDOW_SIZE_PX);
        stage.setMinHeight(Config.MIN_WINDOW_SIZE_PX);
        stage.setOnCloseRequest(event -> {
            Platform.exit();
            System.exit(0);
        });
        stage.show();
    }
}
