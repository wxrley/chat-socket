package com.wxrley.exception;

/**
 * Falha de autenticação no handshake.
 *
 * Lançada por {@code Connection.readAuthResponse} ao receber
 * {@link com.wxrley.enums.MessageType#AUTH_ERROR}; capturada em
 * {@code LoginController.connectAsync}, que a repassa a
 * {@code LoginController.handleConnectionError} para distinguir de erro de rede.
 */
public class AuthenticationException extends Exception {

    private static final long serialVersionUID = 1L;

    /**
     * Constrói a exceção com o motivo da recusa devolvido pelo servidor.
     *
     * @param message conteúdo da mensagem {@code AUTH_ERROR}, exibido ao usuário
     */
    public AuthenticationException(String message) {
        super(message);
    }
}
