package com.wxrley.client;

import com.wxrley.server.ServerController;

import javafx.fxml.FXMLLoader;
import javafx.stage.Stage;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.testfx.framework.junit5.ApplicationTest;

import static org.junit.jupiter.api.Assertions.assertInstanceOf;

/**
 * Carrega cada FXML via {@link FXMLLoader} com o toolkit JavaFX ativo e
 * confirma que o controller correto é instanciado. Exercita a injeção {@code @FXML}
 * e, quando o controller o declara, o {@code initialize()} ({@code ChatController.initialize}
 * e {@code ServerController.initialize}), e PEGA quebra de wiring: um
 * {@code onAction="#metodo"} sem o método no controller faz {@code FXMLLoader.load()}
 * lançar {@code LoadException}. Um {@code fx:id} sem campo correspondente, por outro
 * lado, não lança — fica apenas sem injeção (e só estoura via NPE no {@code initialize()}
 * se o campo for usado).
 * Cobre o caminho que os testes unitários (com seams) não alcançam.
 */
@DisplayName("FXML wiring (controllers load + @FXML injection)")
class FxmlWiringTest extends ApplicationTest {

    @Override
    public void start(Stage stage) {
        // Toolkit only.
    }

    private Object loadController(String fxml) {
        Object[] controller = new Object[1];
        Throwable[] error = new Throwable[1];
        interact(() -> {
            try {
                FXMLLoader loader = new FXMLLoader(getClass().getResource(fxml));
                loader.load();
                controller[0] = loader.getController();
            } catch (Throwable t) {
                error[0] = t;
            }
        });
        if (error[0] != null) {
            throw new AssertionError("FXML failed to load: " + fxml, error[0]);
        }
        return controller[0];
    }

    @Test
    @DisplayName("login.fxml wires LoginController (@FXML fields + onConnect handler)")
    void loginFxmlWiresController() {
        assertInstanceOf(LoginController.class, loadController("/fxml/login.fxml"));
    }

    @Test
    @DisplayName("chat.fxml wires ChatController and runs initialize()")
    void chatFxmlWiresController() {
        assertInstanceOf(ChatController.class, loadController("/fxml/chat.fxml"));
    }

    @Test
    @DisplayName("server.fxml wires ServerController and runs initialize()")
    void serverFxmlWiresController() {
        assertInstanceOf(ServerController.class, loadController("/fxml/server.fxml"));
    }
}
