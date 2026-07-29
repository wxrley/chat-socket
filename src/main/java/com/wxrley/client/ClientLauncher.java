package com.wxrley.client;

import javafx.application.Application;

/**
 * Entrypoint do cliente. Não estende {@link Application} — permite executar
 * pela IDE sem configurar {@code --module-path}/{@code --add-modules}.
 * Delega para {@link ClientFXMain}.
 */
public class ClientLauncher {

    private ClientLauncher() {}

    /**
     * Sobe a aplicação JavaFX do cliente.
     *
     * @param args argumentos repassados a {@link Application#launch(Class, String...)}
     */
    public static void main(String[] args) {
        Application.launch(ClientFXMain.class, args);
    }
}
