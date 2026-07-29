package com.wxrley.utils;

import javafx.scene.Scene;
import javafx.scene.layout.StackPane;
import javafx.stage.Stage;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.testfx.framework.junit5.ApplicationTest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Testes de {@link SceneUtils#applyTheme(Scene)} com o toolkit JavaFX ativo.
 *
 * O que este teste protege não é a chamada — é o RECURSO. O stylesheet é resolvido pelo
 * classpath em tempo de execução, então renomear ou mover {@code theme.css} não quebra a
 * compilação: quebraria as três cenas do projeto só quando o app abrisse. Com este teste,
 * quebra no build.
 */
@DisplayName("SceneUtils.applyTheme()")
class SceneUtilsTest extends ApplicationTest {

    @Override
    public void start(Stage stage) {
        // Só precisa do toolkit ativo; cada teste monta a sua cena.
    }

    @Test
    @DisplayName("adds the theme stylesheet to the scene — and proves it is on the classpath")
    void appliesThemeStylesheet() {
        Scene[] holder = new Scene[1];
        interact(() -> {
            Scene scene = new Scene(new StackPane());
            SceneUtils.applyTheme(scene);
            holder[0] = scene;
        });

        assertEquals(1, holder[0].getStylesheets().size(),
                "exactly one stylesheet should be applied");
        assertTrue(holder[0].getStylesheets().get(0).endsWith("/css/theme.css"),
                "the applied stylesheet should be the project theme; got: "
                        + holder[0].getStylesheets());
    }
}
