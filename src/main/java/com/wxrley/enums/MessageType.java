package com.wxrley.enums;

/**
 * Tipos de mensagem trafegados entre cliente e servidor.
 * Tipo do componente {@code type} de {@link com.wxrley.model.Message}, usado pelos
 * consumidores para discriminar o tratamento de cada mensagem — {@code MessageCell}
 * renderiza SYSTEM de forma diferente, {@code Connection} ramifica
 * AUTH_SUCCESS/AUTH_ERROR no handshake.
 */
public enum MessageType {

    /** Mensagem comum de usuário. Enviada por {@code ChatController.onSend} e re-broadcast por {@code ClientHandler.listenForMessages}. */
    CHAT,

    /** Notificação de sistema — entradas/saídas, reconexão, falhas locais. Emitida via {@link com.wxrley.model.Message#system(String)}. */
    SYSTEM,

    /** Resposta positiva do handshake. Enviada por {@code ClientHandler.sendAuthSuccess}. */
    AUTH_SUCCESS,

    /** Rejeição do handshake. Enviada por {@code ClientHandler.sendAuthError}; dispara {@link com.wxrley.exception.AuthenticationException} no cliente. */
    AUTH_ERROR
}
