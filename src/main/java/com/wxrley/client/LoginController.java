package com.wxrley.client;

import com.wxrley.config.Config;
import com.wxrley.exception.AuthenticationException;
import com.wxrley.model.User;
import com.wxrley.utils.AlertUtils;
import com.wxrley.utils.IpValidator;
import com.wxrley.utils.SceneUtils;
import com.wxrley.utils.UncaughtLogger;

import javafx.application.Platform;
import javafx.fxml.FXML;
import javafx.fxml.FXMLLoader;
import javafx.scene.Scene;
import javafx.scene.control.Button;
import javafx.scene.control.TextField;
import javafx.stage.Stage;

import java.io.IOException;
import java.util.Optional;

/**
 * Controller da tela de login. Valida inputs, estabelece {@link Connection}
 * em background e carrega a tela de chat.
 *
 * Apenas a conexão de rede roda em virtual thread; todo o resto é FX Thread.
 *
 * @see Connection
 * @see ChatController
 */
public class LoginController {

    @FXML
    private TextField nameField;
    @FXML
    private TextField ipField;
    @FXML
    private Button connectButton;

    /**
     * Valida campos e dispara a tentativa de conexão.
     * Callback do {@code connectButton} e do {@code onAction} dos {@code TextField}s.
     * Controles desabilitados durante a tentativa para evitar duplo-clique.
     *
     * {@code strip()} (não {@code trim()}) nos dois campos, alinhado ao canonical de
     * {@link User} e a {@code ChatController.onSend}: {@code trim()} corta apenas code
     * points ≤ U+0020, enquanto {@code strip()} usa {@link Character#isWhitespace(int)}.
     * No nome a diferença é invisível (o canonical de {@link User} normaliza de novo);
     * no IP é observável — um EM SPACE (U+2003) colado ao endereço sobrevive ao
     * {@code trim()}, reprova no regex de {@link IpValidator} e rende ao usuário um
     * "Invalid Format" num endereço aparentemente correto. Note que a diferença não é
     * "todo espaço Unicode": {@link Character#isWhitespace(int)} exclui os não-quebráveis
     * (U+00A0, U+2007, U+202F), que nenhum dos dois métodos remove.
     */
    @FXML
    private void onConnect() {
        String name = nameField.getText().strip();
        String ip = ipField.getText().strip();

        if (!validateInputs(name, ip)) {
            return;
        }

        setControlsDisabled(true);
        connectAsync(name, ip);
    }

    /**
     * Retorna {@code true} se nome e IP passam na validação de
     * {@link User#validate} e {@link IpValidator#isValid}.
     *
     * No primeiro erro encontrado exibe um alerta específico do tipo via
     * {@link AlertUtils#showError} e retorna {@code false}.
     *
     * Chamado por {@link #onConnect}.
     */
    private boolean validateInputs(String name, String ip) {
        Optional<String> nameError = User.validate(name);
        if (nameError.isPresent()) {
            AlertUtils.showError("Invalid Name", nameError.get());
            return false;
        }

        if (ip.isEmpty()) {
            AlertUtils.showError("Incomplete Data", "Please enter an IP address to continue.");
            return false;
        }

        if (!IpValidator.isValid(ip)) {
            AlertUtils.showError("Invalid Format", "The IP entered is not a valid address (e.g., 127.0.0.1).");
            return false;
        }

        return true;
    }

    /**
     * Conecta em virtual thread (bloqueia em {@link Connection#connect}) e
     * carrega a tela de chat de volta na FX Thread.
     *
     * Separar virtual thread de FX Thread é mandatório: {@code connect()}
     * bloqueia aguardando handshake e travaria a interface.
     *
     * Os dois {@code catch} cobrem o corpo, mas não o que é lançado de DENTRO deles —
     * um {@code Platform.runLater} que estoure com o toolkit já encerrado, por exemplo —
     * nem um {@link Error}. Daí o {@code uncaughtExceptionHandler}, o mesmo
     * {@link UncaughtLogger#log} registrado nas outras virtual threads do cliente.
     *
     * Chamado por {@link #onConnect}.
     */
    private void connectAsync(String name, String ip) {
        Thread.ofVirtual()
                .name("login-connect")
                .uncaughtExceptionHandler(UncaughtLogger::log)
                .start(() -> {
                    try {
                        Connection connection = new Connection();
                        User user = new User(name);

                        connection.connect(ip, Config.SERVER_PORT, user);

                        Platform.runLater(() -> loadChatScreen(user, connection));
                    } catch (IOException | AuthenticationException e) {
                        // Erros esperados: rede/timeout (IOException) e handshake recusado
                        // pelo servidor — AUTH_ERROR: nome em uso OU falha de User.validate
                        // server-side (AuthenticationException). handleConnectionError
                        // distingue os dois.
                        Platform.runLater(() -> handleConnectionError(e));
                    } catch (RuntimeException e) {
                        // Inesperado (ex.: NPE de stream malconfigurado).
                        // Capturado à parte do catch acima: um catch(Exception) único
                        // colapsaria isto em "Network Error" e descartaria a exceção, sem
                        // rastro para diagnóstico. Loga em System.err antes do alerta
                        // genérico. (F7)
                        UncaughtLogger.log(Thread.currentThread(), e);
                        Platform.runLater(() -> handleConnectionError(e));
                    }
                });
    }

    /**
     * Carrega {@code chat.fxml}, configura o {@link ChatController} e troca a cena.
     * Sempre na FX Thread (via {@code Platform.runLater} em {@link #connectAsync}).
     *
     * Duas fases: preparação (recuperável — login ainda visível em caso de erro)
     * e commit irreversível ({@code stage.setScene}). Em falha, o próprio catch
     * libera os recursos — {@code ChatController.shutdown} quando o controller já
     * foi resolvido (cobrindo a sender thread se já spawnada por initData;
     * shutdown é idempotente), senão {@link Connection#close} — e só então delega
     * a {@link #handleScreenLoadError}, que reporta o erro e reabilita o formulário.
     *
     * Chamado por {@link #connectAsync}.
     */
    private void loadChatScreen(User user, Connection connection) {
        // Handle separado do chatController local — declarado fora do try
        // para alcance no catch, mas NÃO capturado em lambdas (que precisam de
        // variável effectively-final). Vira não-null assim que loader.getController
        // resolver — indicando que o controller foi resolvido e que initData já
        // será (ou foi) chamado; a partir daí o cleanup passa por
        // ChatController.shutdown, que interrompe a sender thread caso ela
        // já tenha sido spawnada por initData e é no-op via null-check de
        // senderThread caso a falha tenha ocorrido antes de startSender.
        ChatController controllerForCleanup = null;
        try {
            // Fase 1 — preparação recuperável. Falha aqui mantém login visível.
            FXMLLoader loader = new FXMLLoader(getClass().getResource("/fxml/chat.fxml"));
            Scene chatScene = new Scene(loader.load());
            SceneUtils.applyTheme(chatScene);

            final ChatController chatController = loader.getController();
            controllerForCleanup = chatController;
            chatController.initData(user, connection);

            connection.setCallbacks(
                    message -> Platform.runLater(() -> chatController.addMessage(message)),
                    status -> Platform.runLater(() -> chatController.handleConnectionStatus(status))
            );

            Stage stage = (Stage) nameField.getScene().getWindow();
            double currentWidth = stage.getWidth();
            double currentHeight = stage.getHeight();

            // Setters de Stage que NÃO trocam a cena — seguros antes do commit.
            stage.setTitle("Chat - " + user.name());
            chatController.setStage(stage);

            // Fase 2 — commit irreversível. setScene descarta a cena de login;
            // DEVE ser a última operação para que qualquer exceção anterior
            // caia no catch com os controls de login ainda alcançáveis.
            // setWidth/Height pós-setScene preservam dims contra resize automático.
            stage.setScene(chatScene);
            stage.setWidth(currentWidth);
            stage.setHeight(currentHeight);
        } catch (Exception e) {
            // Se a falha foi após initData, a sender thread já foi spawnada e
            // bloqueia em outbox.take() — shutdown a interrompe além de fechar
            // a connection. Sem este cleanup ela vazaria até o fechamento da janela,
            // que nem chegaria a ser registrado, já que setScene falhou.
            if (controllerForCleanup != null) {
                controllerForCleanup.shutdown();
            } else {
                connection.close();
            }
            handleScreenLoadError(e);
        }
    }

    /**
     * Trata erro de conexão exibindo alerta apropriado.
     * Distingue {@link AuthenticationException} (handshake recusado pelo servidor
     * — AUTH_ERROR: username em uso OU falha de User.validate server-authoritative;
     * a mensagem exibida é a string verbatim da AUTH_ERROR via e.getMessage()) de
     * erros de rede para mensagens específicas. Reabilita controles para nova tentativa.
     *
     * Chamado por {@link #connectAsync} nos dois catch (falha esperada de
     * rede/autenticação e {@link RuntimeException} inesperada).
     */
    private void handleConnectionError(Exception e) {
        if (e instanceof AuthenticationException) {
            AlertUtils.showError("Access Denied", e.getMessage());
        } else {
            AlertUtils.showError("Network Error", "Unable to connect. Please make sure the server is running.");
        }

        setControlsDisabled(false);
    }

    /**
     * Trata erro de carregamento PÓS-conexão estabelecida.
     * Distinto de {@link #handleConnectionError} porque o servidor está
     * acessível — falha é local (FXML/CSS ausente, IOException no load).
     * Reportar "Network Error" aqui confundiria o usuário a suspeitar do
     * servidor quando o problema é empacotamento.
     *
     * Chamado por {@link #loadChatScreen} (catch), após a liberação de recursos.
     */
    private void handleScreenLoadError(Exception e) {
        // Fallback para nome da classe quando getMessage() é null OU blank — sem
        // ele uma exceção sem mensagem deixaria o alerta terminando em ": ".
        String raw = e.getMessage();
        String detail = (raw != null && !raw.isBlank()) ? raw : e.getClass().getSimpleName();
        AlertUtils.showError(
                "Chat Screen Error",
                "Connected to server, but failed to load the chat screen: " + detail);

        setControlsDisabled(false);
    }

    /**
     * Habilita/desabilita {@code nameField}, {@code ipField} e {@code connectButton}.
     *
     * Desabilitado em {@link #onConnect} ao iniciar a tentativa; reabilitado em
     * {@link #handleConnectionError} e {@link #handleScreenLoadError}.
     */
    private void setControlsDisabled(boolean disabled) {
        nameField.setDisable(disabled);
        ipField.setDisable(disabled);
        connectButton.setDisable(disabled);
    }
}
