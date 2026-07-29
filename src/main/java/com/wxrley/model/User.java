package com.wxrley.model;

import java.io.Serializable;
import java.util.Objects;
import java.util.Optional;

/**
 * Usuário do chat — imutável, trafega via {@link java.io.ObjectOutputStream}.
 * {@link #SYSTEM} é a identidade reservada do servidor para mensagens geradas
 * por {@code ClientHandler}, {@code Server.addClient} e {@code ChatController}.
 *
 * Defesa-em-profundidade: o canonical constructor normaliza o nome
 * ({@code strip()}) e valida invariantes mínimas (não-null, não-blank, sem
 * caracteres de controle, ≤20 chars) — JEP 359 invoca-o na desserialização,
 * então a normalização e a rejeição de payloads forjados valem server-side
 * antes da regra de UI em {@link #validate(String)}.
 * O {@code strip()} do construtor é a normalização server-authoritative no
 * boundary do wire: a UI do cliente também normaliza com {@code strip()} antes
 * de conectar ({@code LoginController.onConnect}), mas é o do canonical que
 * garante a invariante na desserialização — um peer de socket cru não passa
 * pela UI. Sem essa etapa o servidor validaria/registraria o nome cru
 * desserializado ("alice " ≠ "alice", "System " driblando o nome reservado).
 *
 * @param name nome de exibição, já normalizado com {@code strip()} pelo canonical constructor
 */
public record User(String name) implements Serializable {

    private static final long serialVersionUID = 1L;

    private static final int MAX_NAME_LENGTH = 20;
    private static final String RESERVED_NAME = "System";

    /**
     * Identidade reservada do servidor. Remetente direto nas respostas AUTH_* de
     * {@code ClientHandler} e em {@link Message#system}; alcançada indiretamente por
     * {@code ClientHandler} (joined/left/welcome), {@code Server.addClient} (reconnected)
     * e {@code ChatController}, todos via {@link Message#system}.
     *
     * Declarado após {@link #RESERVED_NAME} porque o inicializador deste campo o
     * consome — campos estáticos são inicializados em ordem textual.
     */
    public static final User SYSTEM = new User(RESERVED_NAME);

    /**
     * Canonical constructor — normaliza ({@code strip()}) e valida invariantes mínimas.
     * Reatribuir {@code name} no compact constructor grava o campo já normalizado
     * (JEP 395), então toda leitura de {@code name()} — chave do mapa no servidor,
     * broadcast, validate — usa a forma sem espaços ao redor.
     * Não bloqueia {@link #RESERVED_NAME} porque {@link #SYSTEM} precisa ser
     * construído com esse nome; a regra fica em {@link #validate(String)}.
     *
     * Rejeita caracteres de controle (ISO control, ex.: {@code \n}/{@code \r}):
     * {@code strip()} só remove whitespace das BORDAS, então um caractere de
     * controle no INTERIOR sobreviveria. Como o nome é interpolado verbatim em
     * logs do operador ({@code [CONNECTION]}/{@code [DISCONNECTION]}) e em
     * broadcasts SYSTEM ("X joined./left./reconnected."), um {@code \n} forjado
     * injetaria linhas falsas no log e — via {@code MessageCell}, que renderiza
     * com {@code javafx.scene.text.Text} (honra {@code \n}) — no chat de todos os
     * clientes: log/broadcast injection (CWE-117). Barrar no canonical é a defesa
     * server-authoritative — JEP 359 invoca-o na desserialização, então um
     * {@code User} forjado por socket cru cai limpo em {@code [REJECTED]} no
     * {@code ClientHandler.readHandshake}. {@code Message.content} NÃO recebe esta
     * regra de propósito: {@code \n} ali é legítimo (mensagens multi-linha).
     */
    public User {
        Objects.requireNonNull(name, "name");
        name = name.strip();
        if (name.isBlank()) {
            throw new IllegalArgumentException("name must not be blank");
        }
        if (containsControlChar(name)) {
            throw new IllegalArgumentException("name must not contain control characters");
        }
        if (name.length() > MAX_NAME_LENGTH) {
            throw new IllegalArgumentException(
                    "name length exceeds " + MAX_NAME_LENGTH + ": " + name.length());
        }
    }

    /**
     * Valida o nome para exibição na UI e autenticação server-side.
     * Chamado por {@code LoginController.validateInputs} (pré-conexão) e
     * {@code ClientHandler.authenticate} (defesa server-authoritative).
     *
     * Aplica {@code strip()} antes das regras (consistente com o canonical
     * constructor), então espaços ao redor não criam nomes "quase iguais" nem
     * driblam o nome reservado. Tolera {@code name == null} sem lançar
     * {@link NullPointerException} — devolve a mensagem de não-blank —,
     * permitindo uso em pipelines de validação sem checagem prévia do caller
     * (diferente do canonical constructor, que rejeita {@code null} com NPE).
     * Regras: não-null, não-blank, sem caracteres de
     * controle (espelha o canonical — ver lá o porquê: CWE-117), ≤20 chars,
     * diferente de {@code "System"} (case-insensitive).
     *
     * @param name nome candidato, ainda não normalizado; {@code null} é tolerado
     * @return {@link Optional#empty()} se válido, ou a mensagem de erro pronta para exibição
     */
    public static Optional<String> validate(String name) {
        String normalized = name == null ? null : name.strip();
        if (normalized == null || normalized.isBlank()) {
            return Optional.of("Please enter a username to continue.");
        }
        if (containsControlChar(normalized)) {
            return Optional.of("Username must not contain control characters.");
        }
        if (normalized.length() > MAX_NAME_LENGTH) {
            return Optional.of("Username must be " + MAX_NAME_LENGTH + " characters or less.");
        }
        if (normalized.equalsIgnoreCase(RESERVED_NAME)) {
            return Optional.of("This username is reserved. Please choose another.");
        }
        return Optional.empty();
    }

    /**
     * Retorna {@code true} se o valor contém algum caractere de controle ISO
     * ({@link Character#isISOControl(int)}). Chokepoint único compartilhado pelo
     * canonical constructor e por {@link #validate(String)} — mantém a regra de
     * charset simétrica entre o boundary de desserialização e a validação de UI.
     */
    private static boolean containsControlChar(String value) {
        return value.codePoints().anyMatch(Character::isISOControl);
    }
}
