package com.wxrley.server;

import com.wxrley.config.Config;
import com.wxrley.utils.SceneUtils;

import javafx.application.Application;
import javafx.application.Platform;
import javafx.fxml.FXMLLoader;
import javafx.scene.Scene;
import javafx.stage.Stage;

/**
 * Aplicação JavaFX do servidor.
 *
 * Carregada por {@link ServerLauncher} via {@code Application.launch}. Fechar a
 * janela → para o {@link Server} via {@code ServerController.stopServer} no
 * {@code onCloseRequest} antes de finalizar a JVM (garante close limpo dos
 * sockets de cliente).
 *
 * @see ServerLauncher
 * @see ServerController
 */
public class ServerFXMain extends Application {

    @Override
    public void start(Stage stage) throws Exception {
        FXMLLoader loader = new FXMLLoader(getClass().getResource("/fxml/server.fxml"));
        Scene scene = new Scene(loader.load());
        SceneUtils.applyTheme(scene);

        ServerController controller = loader.getController();

        stage.setTitle(Config.APP_TITLE);
        stage.setScene(scene);
        stage.setMinWidth(Config.MIN_WINDOW_SIZE_PX);
        stage.setMinHeight(Config.MIN_WINDOW_SIZE_PX);
        stage.setOnCloseRequest(event -> {
            controller.stopServer();
            Platform.exit();
            System.exit(0);
        });
        stage.show();
    }
}
