package com.wxrley.client;

import com.wxrley.enums.MessageType;
import com.wxrley.model.Message;
import com.wxrley.model.User;

import java.io.IOException;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;

/**
 * Lado servidor dos testes do {@link Connection} — as duas operações de wire que todo
 * roteiro de fake server executa: consumir o handshake do cliente e escrever um frame.
 * Fonte ÚNICA compartilhada por {@link ConnectionIntegrationTest} e
 * {@link ConnectionReconnectSoakTest}, espelhando o papel que o {@code FakeClient} cumpre
 * nos testes de servidor — uma cópia por suíte divergiria no enquadramento, e é esse drift
 * que o single-source evita.
 *
 * O enquadramento é escrito à mão ({@code writeObject + flush + reset}) em vez de delegar a
 * {@code IoUtils.writeFramed}: o peer falso não pode herdar do código sob teste a mesma
 * invariante que o teste existe para verificar — se o {@code reset()} sumisse da produção,
 * um fake que a reusasse deixaria de acusar. É a mesma escolha do {@code FakeClient}.
 */
final class FakeServer {

    private FakeServer() {}

    /**
     * Consome o handshake enviado pelo cliente: {@code User} seguido de
     * {@code Boolean isReconnection}, nessa ordem ({@code Connection.sendHandshake}).
     * Os payloads são descartados — nenhum roteiro precisa inspecioná-los; o que importa
     * é drenar as duas posições antes de responder.
     *
     * @param in stream do socket aceito pelo fake server
     * @throws IOException            se a leitura falhar
     * @throws ClassNotFoundException se um payload trouxer classe desconhecida
     */
    static void consumeHandshake(ObjectInputStream in) throws IOException, ClassNotFoundException {
        in.readObject();
        in.readObject();
    }

    /**
     * Escreve um frame do servidor com remetente {@link User#SYSTEM}, no mesmo
     * enquadramento do protocolo real.
     *
     * @param out     stream do socket aceito pelo fake server
     * @param content conteúdo da mensagem
     * @param type    tipo do frame — AUTH_SUCCESS/AUTH_ERROR no handshake, SYSTEM/CHAT depois
     * @throws IOException se a escrita ou o flush falharem
     */
    static void writeMessage(ObjectOutputStream out, String content, MessageType type) throws IOException {
        out.writeObject(new Message(User.SYSTEM, content, type));
        out.flush();
        out.reset();
    }
}
