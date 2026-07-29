package com.wxrley.utils;

import javafx.scene.Scene;

import java.util.Objects;

/**
 * Aplicação do tema visual às cenas dos dois apps.
 *
 * Usado por {@code ClientFXMain} e {@code ServerFXMain} (cenas iniciais) e por
 * {@code LoginController.loadChatScreen} (cena de chat) — as três cenas que o projeto
 * monta, todas estilizadas por este único ponto.
 */
public final class SceneUtils {

    /**
     * Caminho do stylesheet no classpath. Ponto único que o conhece: espalhado, um
     * rename do arquivo passaria batido em alguma das três cenas, e a falha só
     * apareceria em runtime — {@link Class#getResource} devolve {@code null} para
     * recurso ausente, o que estoura na desreferência seguinte.
     */
    private static final String THEME_CSS = "/css/theme.css";

    private SceneUtils() {}

    /**
     * Aplica o stylesheet da aplicação à {@code scene}.
     *
     * Resolve o recurso pela própria classe: o projeto não é modularizado, então um
     * caminho absoluto resolve igual a partir de qualquer classe do classpath, e
     * centralizar aqui tira dos callers a repetição do
     * {@code getResource(...).toExternalForm()}.
     *
     * O {@code requireNonNull} traduz a ausência do recurso — erro de empacotamento —
     * numa mensagem que nomeia o arquivo faltante. Sem ele o sintoma seria uma
     * desreferência de {@code null} crua, que {@code LoginController.handleScreenLoadError}
     * exibiria ao usuário como está.
     *
     * @param scene cena a estilizar
     * @throws NullPointerException se o stylesheet não estiver no classpath
     */
    public static void applyTheme(Scene scene) {
        var stylesheet = Objects.requireNonNull(
                SceneUtils.class.getResource(THEME_CSS),
                "stylesheet not found on the classpath: " + THEME_CSS);
        scene.getStylesheets().add(stylesheet.toExternalForm());
    }
}
