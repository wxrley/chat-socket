package com.wxrley.enums;

/**
 * Estados de conexão observados pela UI do cliente.
 * Emitidos por {@code Connection} via {@code MessageBuffer.emitStatus};
 * consumidos por {@code ChatController.handleConnectionStatus}.
 */
public enum ConnectionStatus {

    /** TCP caiu; reconexão automática em andamento. Emitido por {@code Connection.notifyDisconnected}. */
    DISCONNECTED,

    /** Reconexão bem-sucedida; sessão restabelecida. Emitido por {@code Connection.readWelcomeOrEmitReconnected} no caminho de reconexão. */
    RECONNECTED,

    /** Reconexão esgotou tentativas ou bateu em {@code AuthenticationException}. Emitido por {@code Connection.reconnect}. */
    FAILED
}
