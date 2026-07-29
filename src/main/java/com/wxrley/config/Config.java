package com.wxrley.config;

import java.io.ObjectInputFilter;

/**
 * Constantes globais de configuração (port, timeouts, capacidades, retry
 * counts e wire filter). Centraliza os valores consumidos pelas duas pontas do
 * protocolo ({@code Connection} e {@code ClientHandler}), pelo lifecycle do
 * {@code Server} e pela camada de UI dos dois apps — referenciar estas
 * constantes, nunca inlinar literais.
 */
public final class Config {

    private Config() {}

    /** Porta TCP do servidor. */
    public static final int SERVER_PORT = 3000;

    /** Timeout (ms) tanto para o connect TCP ({@code Socket.connect(addr, timeout)}) quanto para as leituras do handshake (via {@code Socket.setSoTimeout}). */
    public static final int CONNECTION_TIMEOUT_MS = 5000;

    /**
     * Teto (ms) da espera pela accept thread no shutdown do servidor.
     *
     * É o que torna confiável um Stop→Start imediato: o descritor do {@code ServerSocket}
     * — e com ele a porta — só é liberado quando essa thread desenrola o {@code accept()}.
     * O mecanismo está documentado em {@code Server.awaitAcceptTermination}.
     *
     * 1s é folga larga sobre o pior caso real, que é a accept thread estar no back-off de
     * 200ms de {@code Server.acceptLoop} quando o stop chega. Não é tempo esperado de
     * espera — o caso normal é da ordem de microssegundos; o teto existe apenas para o
     * shutdown nunca ficar preso.
     */
    public static final int ACCEPT_SHUTDOWN_TIMEOUT_MS = 1000;

    /** Tentativas máximas de reconexão automática em {@code Connection.reconnect}. */
    public static final int MAX_RECONNECTION_ATTEMPTS = 10;

    /** Intervalo (ms) entre tentativas de reconexão. */
    public static final int RECONNECTION_DELAY_MS = 3000;

    /**
     * Tamanho máximo (chars) do conteúdo de uma mensagem.
     * Pre-check em {@code ChatController.onSend}; enforcement final em
     * {@code ClientHandler.listenForMessages} (descarta com {@code [REJECTED]}).
     *
     * É a regra de elegibilidade de broadcast no nível da aplicação — checada
     * APÓS a desserialização materializar a {@code Message}, não é uma barreira
     * de pré-alocação. O {@link #WIRE_FILTER} (via {@code maxarray=0}) cobre o
     * vetor de array gigante, mas uma {@code String} de conteúdo gigante é
     * alocada antes deste check (String escalar bypassa o serialization filter
     * via {@code TC_STRING}); fechar isso exigiria limitar o transporte — fora
     * do escopo LAN/educacional deste protocolo.
     *
     * O mesmo vale para qualquer {@code String} escalar do wire, não só o content:
     * o {@code User.name} do handshake é materializado no {@code readObject} ANTES
     * do teto ≤20 do canonical de {@code User} — e PRÉ-autenticação, o que o torna
     * o vetor de pré-alocação mais exposto (um peer de socket cru dispara sem
     * autenticar).
     */
    public static final int MAX_MESSAGE_LENGTH = 4096;

    /**
     * Capacidade da fila de envio assíncrona — server-side ({@code ClientHandler.outbox})
     * e client-side ({@code ChatController.outbox}). Fila cheia → {@code offer()}
     * devolve {@code false} e a mensagem é descartada com {@code [DROP]}
     * (servidor) ou feedback {@code SYSTEM} (cliente), isolando back-pressure.
     */
    public static final int OUTBOX_CAPACITY = 100;

    /**
     * Dimensão mínima (px) da janela, aplicada a {@code Stage.setMinWidth}/{@code setMinHeight}
     * por {@code ClientFXMain} e {@code ServerFXMain}. Valor único para os dois apps —
     * cliente e servidor abrem janelas de mesmo porte mínimo.
     */
    public static final int MIN_WINDOW_SIZE_PX = 500;

    /**
     * Título da janela dos dois apps, aplicado por {@code ClientFXMain} e
     * {@code ServerFXMain}. É o nome do produto, então os dois seguem juntos.
     * Não cobre o título que {@code LoginController.loadChatScreen} passa a exibir
     * após o login ({@code "Chat - <usuário>"}), que descreve a tela, não o app.
     */
    public static final String APP_TITLE = "ChatSocket";

    /**
     * Whitelist de classes permitidas no wire de {@code ObjectInputStream}.
     * Aplicada por {@code Connection.openSocket} e {@code ClientHandler.initializeStreams}
     * via {@link java.io.ObjectInputStream#setObjectInputFilter}.
     *
     * Defesa contra gadget chains (CVE-2015-4852 e similares): classes fora
     * da lista disparam {@link java.io.InvalidClassException} antes do
     * construtor do payload malicioso rodar. O {@code !*} final é o catch-all.
     *
     * Tipos efetivamente filtrados: {@code com.wxrley.model.*} (Message/User),
     * {@code com.wxrley.enums.MessageType} + {@code java.lang.Enum} (a
     * desserialização de um enum consulta a classe concreta E {@code java.lang.Enum})
     * e {@code java.lang.Boolean} (o {@code isReconnection} do handshake).
     * A whitelist nomeia {@code MessageType} em vez de {@code com.wxrley.enums.*}
     * de propósito: é o ÚNICO enum que cruza o wire (campo de {@code Message}).
     * {@code ConnectionStatus} vive só no cliente (status de UI) e nunca é
     * serializado — admiti-lo pelo wildcard alargaria a superfície de
     * desserialização sem necessidade, então fica fora. (F5)
     * {@code String} NÃO entra na lista: String escalar trafega via
     * {@code TC_STRING} e não passa pelo class filter; e qualquer array é
     * barrado por {@code maxarray=0}. {@code Number} também fica de fora: nada
     * de tipo numérico trafega no protocolo. Sem entradas mortas.
     *
     * Limites de recurso por-objeto complementam a whitelist (Oracle
     * Serialization Filtering): {@code maxarray=0} zera o vetor de pré-alocação
     * de array gigante (o protocolo nunca envia arrays) e {@code maxdepth=10}
     * barra amplificação por profundidade (o grafo real é raso, ~3).
     *
     * NÃO usa {@code maxbytes}/{@code maxrefs}: ambos são CUMULATIVOS ao longo
     * do stream (não resetam por {@code readObject}/{@code reset()}), então
     * numa conexão longeva — este protocolo mantém um único
     * {@code ObjectInputStream} por sessão — derrubariam tráfego legítimo após
     * poucos KB. Além disso não conteriam o vetor de
     * {@code String} escalar gigante, que bypassa o filtro via {@code TC_STRING};
     * esse bound é {@link #MAX_MESSAGE_LENGTH}, no nível da aplicação.
     */
    public static final ObjectInputFilter WIRE_FILTER = ObjectInputFilter.Config.createFilter(
            "maxarray=0;"
                    + "maxdepth=10;"
                    + "com.wxrley.model.*;"
                    + "com.wxrley.enums.MessageType;"
                    + "java.lang.Boolean;"
                    + "java.lang.Enum;"
                    + "!*");
}
