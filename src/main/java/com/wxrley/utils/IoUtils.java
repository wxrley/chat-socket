package com.wxrley.utils;

import java.io.Closeable;
import java.io.IOException;
import java.io.ObjectOutputStream;

/**
 * Utilitários de I/O compartilhados pelas duas pontas do protocolo — fechamento
 * silencioso de {@link Closeable} e escrita de frame no {@link ObjectOutputStream}.
 *
 * Usado pelas duas pontas: os caminhos de escrita estão listados em
 * {@link #writeFramed}; o fechamento silencioso é chamado por
 * {@code Connection.closeResources}, {@code ClientHandler.disconnect} e pelo
 * lifecycle de socket do {@code Server} ({@code start} e {@code acceptLoop}).
 */
public final class IoUtils {

    private IoUtils() {}

    /**
     * Escreve um frame no {@code output}: {@code writeObject + flush + reset}.
     * Fonte única dos quatro caminhos de escrita do protocolo — {@code Connection.send}
     * e {@code Connection.sendHandshake} no cliente, {@code ClientHandler.processSendQueue}
     * e {@code ClientHandler.writeHandshakeResponse} no servidor.
     *
     * O {@code reset()} é MANDATÓRIO: sem ele o {@link ObjectOutputStream} reentrega
     * referências cacheadas de {@code User}/{@code Message} já serializados e o peer vê
     * dados stale. Centralizar aqui é o que impede as duas pontas de divergirem nessa
     * invariante.
     *
     * Não trata a {@link IOException} — cada caller decide (a sender thread do servidor
     * suprime e encerra; o handshake loga {@code [WARN]}; o {@code send} do cliente
     * propaga). Também não sincroniza: {@link ObjectOutputStream} não é thread-safe, e a
     * exclusão mútua fica com o caller, que a obtém de formas diferentes nas duas pontas
     * — no cliente por um monitor dedicado em {@code Connection}, no servidor por
     * confinamento (só a sender thread escreve depois do handshake, e o handshake roda
     * antes de ela existir).
     *
     * @param output stream de destino, já aberto pelo caller
     * @param obj    objeto a serializar no frame
     * @throws IOException se a escrita ou o flush falharem
     */
    public static void writeFramed(ObjectOutputStream output, Object obj) throws IOException {
        output.writeObject(obj);
        output.flush();
        output.reset();
    }

    /**
     * Fecha cada recurso ignorando {@code null} e suprimindo {@link IOException}.
     * Cada {@code close()} roda em seu próprio {@code try/catch} — falha em um
     * recurso não impede os seguintes de fecharem, evitando leak de FD quando
     * (ex.) {@code input.close()} estoura antes de {@code socket.close()}.
     *
     * @param resources recursos a fechar, na ordem; entradas {@code null} são ignoradas
     */
    public static void closeQuietly(Closeable... resources) {
        for (Closeable resource : resources) {
            if (resource == null) continue;
            try {
                resource.close();
            } catch (IOException ignored) {
            }
        }
    }
}
