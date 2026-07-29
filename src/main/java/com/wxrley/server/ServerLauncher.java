package com.wxrley.server;

import javafx.application.Application;

/**
 * Entrypoint do servidor. Não estende {@link Application} — permite executar
 * pela IDE sem configurar {@code --module-path}/{@code --add-modules}.
 * Delega para {@link ServerFXMain}.
 */
public class ServerLauncher {

    private ServerLauncher() {}

    /**
     * Sobe a aplicação JavaFX do servidor.
     *
     * @param args argumentos repassados a {@link Application#launch(Class, String...)}
     */
    public static void main(String[] args) {
        Application.launch(ServerFXMain.class, args);
    }
}
