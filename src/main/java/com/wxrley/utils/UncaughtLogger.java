package com.wxrley.utils;

import java.lang.Thread.UncaughtExceptionHandler;

/**
 * {@link UncaughtExceptionHandler} compartilhado pelas virtual threads do
 * cliente, com sink em {@code System.err} e formato compacto de uma linha
 * (a forma exata está em {@link #format}).
 *
 * Fonte única do handler das três virtual threads do cliente:
 * {@code Connection.startListening}, {@code ChatController.startSender} e
 * {@code LoginController.connectAsync} registram {@code UncaughtLogger::log}
 * como {@code uncaughtExceptionHandler} da thread. O {@code connectAsync} ainda
 * invoca {@link #log} diretamente no seu {@code catch} de {@code RuntimeException},
 * para registrá-la antes de exibir o alerta genérico — ali o handler cobre o que
 * escapa do lambda, não o que o {@code catch} já trata. {@code System.err} é o sink
 * porque o cliente é um app desktop sem UI de log — esse canal serve ao
 * diagnóstico de desenvolvedor, não ao usuário (erros de usuário vão por
 * {@link com.wxrley.utils.AlertUtils} ou via
 * {@code chatList.getItems().add(Message.system(...))}).
 *
 * O sink {@code System.err}/{@link #log} NÃO é usado pelo servidor —
 * {@code Server.logUncaught} reaproveita {@link #format}, mas roteia para o
 * {@code logCallback} da UI server-side (sink distinto).
 *
 * @see com.wxrley.client.Connection
 * @see com.wxrley.client.ChatController
 * @see com.wxrley.server.Server
 */
public final class UncaughtLogger {

    private UncaughtLogger() {}

    /**
     * Loga uma exceção não-capturada da {@code thread} em {@code System.err}
     * no formato compacto de {@link #format(Thread, Throwable)}.
     *
     * Registrado como {@code uncaughtExceptionHandler} (referência
     * {@code UncaughtLogger::log}) nas virtual threads do cliente e chamado
     * diretamente por {@code LoginController.connectAsync} no catch de
     * {@code RuntimeException} inesperada — ver a doc da classe.
     *
     * @param thread thread em que a exceção foi disparada
     * @param e      exceção não-capturada
     */
    public static void log(Thread thread, Throwable e) {
        System.err.println(format(thread, e));
    }

    /**
     * Formata uma exceção não-capturada no formato compacto compartilhado
     * {@code [ERROR] thread: Class: message at frame}, onde {@code frame} é o
     * primeiro frame do stack ({@link StackTraceElement#toString()}, formato
     * {@code classe.metodo(arquivo:linha)}, p.ex.
     * {@code com.wxrley.client.Connection.listenForMessages(Connection.java:NN)}).
     * Fonte única usada por {@link #log} (sink {@code System.err}, cliente) e por
     * {@code Server.logUncaught} (sink {@code logCallback}/UI, servidor) —
     * elimina o drift de formato entre os dois sinks.
     *
     * O primeiro frame do stack é incluído — {@code e.toString()} sozinho não
     * localiza o ponto no código e dificulta triagem. O sufixo {@code  at <frame>}
     * é omitido quando o stack está vazio; um {@code getMessage()} null é
     * concatenado como a string {@code null} (sem NPE).
     *
     * @param thread thread em que a exceção foi disparada
     * @param e      exceção não-capturada
     * @return linha de log formatada (sem quebra de linha final)
     */
    public static String format(Thread thread, Throwable e) {
        String location = e.getStackTrace().length > 0 ? " at " + e.getStackTrace()[0] : "";
        return "[ERROR] " + thread.getName() + ": "
                + e.getClass().getSimpleName() + ": " + e.getMessage() + location;
    }
}
