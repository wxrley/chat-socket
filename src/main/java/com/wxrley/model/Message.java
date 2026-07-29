package com.wxrley.model;

import com.wxrley.enums.MessageType;

import java.io.Serializable;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.Objects;

/**
 * Mensagem trafegada entre cliente e servidor — record imutável serializável.
 * Trafega via {@code ObjectOutputStream} em {@code Connection} e {@code ClientHandler}.
 *
 * Todo timestamp que um PEER recebe/exibe é do SERVIDOR: para CHAT, {@code ClientHandler.listenForMessages}
 * reconstrói a mensagem no broadcast ({@code new Message(this.user, content, CHAT)}) com
 * {@code LocalTime.now()} do servidor — o timestamp carimbado no cliente
 * ({@code ChatController.onSend}) até CRUZA o wire rumo ao servidor, mas é descartado no
 * re-broadcast e nunca chega a nenhum outro peer.
 * SYSTEM/AUTH_* enviados pelo servidor também recebem {@code LocalTime.now()} do servidor.
 * Exceção que NÃO cruza o wire: mensagens SYSTEM locais criadas no cliente via
 * {@code Message.system(...)} em {@code ChatController} (ex.: "Server disconnected.
 * Reconnecting...", "Failed to send: ...") são carimbadas com o relógio do
 * CLIENTE e exibidas localmente — nunca são serializadas.
 *
 * @param sender    autor da mensagem — {@link User#SYSTEM} quando gerada pelo servidor
 * @param content   texto exibido; quebras de linha são legítimas (mensagens multi-linha)
 * @param timestamp hora de exibição no formato {@code "HH:mm"}
 * @param type      categoria — {@link MessageType#CHAT} é o único tráfego de usuário,
 *                  o resto é emitido pelo servidor
 */
public record Message(User sender, String content, String timestamp, MessageType type) implements Serializable {

    private static final long serialVersionUID = 1L;
    private static final DateTimeFormatter TIME_FORMATTER = DateTimeFormatter.ofPattern("HH:mm");

    /**
     * Teto do tamanho de {@code timestamp}. O valor real é sempre o formato
     * {@code "HH:mm"} (5 chars); 16 dá folga para formatos mais longos
     * (ex.: {@code HH:mm:ss.SSS}) sem admitir uma String gigante forjada.
     */
    private static final int MAX_TIMESTAMP_LENGTH = 16;

    /**
     * Canonical constructor — campos não-null e {@code timestamp} ≤
     * {@link #MAX_TIMESTAMP_LENGTH}. JEP 359 garante invocação na desserialização:
     * payloads forjados com campos nulos OU com timestamp gigante são rejeitados
     * no boundary do record, antes da camada de aplicação. Mantém a simetria da
     * invariante de defesa-em-profundidade: todo campo que cruza o wire tem teto —
     * {@code User.name} (≤20) no canonical de {@link User}, {@code content} via
     * {@code MAX_MESSAGE_LENGTH} no servidor e {@code timestamp} aqui (Object
     * Serialization Spec §1.13; Oracle Secure Coding 8-3). {@code content} NÃO é limitado aqui de
     * propósito: seu bound é a regra de elegibilidade de broadcast em
     * {@code ClientHandler}, e uma quebra de linha no conteúdo é legítima
     * (mensagens multi-linha).
     */
    public Message {
        Objects.requireNonNull(sender, "sender");
        Objects.requireNonNull(content, "content");
        Objects.requireNonNull(timestamp, "timestamp");
        Objects.requireNonNull(type, "type");
        if (timestamp.length() > MAX_TIMESTAMP_LENGTH) {
            throw new IllegalArgumentException(
                    "timestamp length exceeds " + MAX_TIMESTAMP_LENGTH + ": " + timestamp.length());
        }
    }

    /**
     * Constrói com tipo explícito e timestamp atual.
     * Usado por {@code ClientHandler.listenForMessages} (re-broadcast de CHAT),
     * {@code ClientHandler.sendAuthSuccess}/{@code sendAuthError} e por {@link #system(String)}.
     *
     * @param sender  autor da mensagem
     * @param content texto exibido
     * @param type    categoria da mensagem
     */
    public Message(User sender, String content, MessageType type) {
        this(sender, content, LocalTime.now().format(TIME_FORMATTER), type);
    }

    /**
     * Atalho que constrói uma mensagem do tipo {@link MessageType#CHAT}. Usado por {@code ChatController.onSend}.
     *
     * @param sender  autor da mensagem
     * @param content texto exibido
     */
    public Message(User sender, String content) {
        this(sender, content, MessageType.CHAT);
    }

    /**
     * Cria uma notificação de sistema com {@link User#SYSTEM} como remetente.
     * Consolida o padrão usado em {@code ClientHandler} (joined/left/welcome),
     * {@code Server.addClient} (reconnected) e {@code ChatController} (feedback de envio/status).
     *
     * @param content texto da notificação
     * @return mensagem {@link MessageType#SYSTEM} com {@link User#SYSTEM} como remetente
     */
    public static Message system(String content) {
        return new Message(User.SYSTEM, content, MessageType.SYSTEM);
    }
}
