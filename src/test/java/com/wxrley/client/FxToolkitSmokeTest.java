package com.wxrley.client;

import javafx.scene.Scene;
import javafx.scene.control.Label;
import javafx.scene.layout.StackPane;
import javafx.stage.Stage;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.testfx.framework.junit5.ApplicationTest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Smoke test do harness TestFX. Prova que o toolkit JavaFX inicializa e
 * renderiza uma cena sobre o display virtual — pré-requisito para testar a
 * camada de UI ({@link LoginController}/{@link MessageCell}/etc.) local e no CI. Se este passar,
 * o harness está válido; se falhar junto com os demais testes de UI, o defeito
 * está no setup do display, não neles.
 */
@DisplayName("TestFX harness smoke test")
class FxToolkitSmokeTest extends ApplicationTest {

    private Label label;

    @Override
    public void start(Stage stage) {
        label = new Label("hello");
        stage.setScene(new Scene(new StackPane(label), 120, 60));
        stage.show();
    }

    @Test
    @DisplayName("JavaFX toolkit initializes and shows a scene")
    void toolkitInitsAndRendersScene() {
        assertEquals("hello", label.getText());
        assertTrue(label.getScene() != null && label.getScene().getWindow().isShowing(),
                "the scene should be visible in the toolkit");
    }
}
