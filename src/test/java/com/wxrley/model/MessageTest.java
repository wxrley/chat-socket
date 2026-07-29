package com.wxrley.model;

import com.wxrley.enums.MessageType;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Testes do record {@link Message} — construtores de conveniência, fábrica
 * {@link Message#system(String)}, defesa do canonical (não-null e timestamp
 * com teto) e round-trip de serialização.
 *
 * O timestamp é carimbado na construção pelos overloads de conveniência; nos
 * testes que os exercitam verificamos só o formato {@code HH:mm}, não o valor
 * exato (sujeito ao relógio). Já o canonical de 4 args preserva um timestamp
 * explícito, que é o caminho da desserialização (peer fornece o horário).
 */
@DisplayName("Message")
class MessageTest {

    private static final User ALICE = new User("alice");

    @Test
    @DisplayName("2-arg constructor defaults to MessageType.CHAT")
    void defaultConstructorUsesChat() {
        Message message = new Message(ALICE, "hi");
        assertEquals(MessageType.CHAT, message.type());
    }

    @Test
    @DisplayName("constructor with type preserves the given type")
    void constructorWithTypePreservesType() {
        Message message = new Message(User.SYSTEM, "joined", MessageType.SYSTEM);
        assertEquals(MessageType.SYSTEM, message.type());
    }

    @Test
    @DisplayName("timestamp is generated in HH:mm format")
    void timestampInCorrectFormat() {
        Message message = new Message(ALICE, "x");
        String timestamp = message.timestamp();

        assertNotNull(timestamp);
        assertTrue(timestamp.matches("\\d{2}:\\d{2}"),
                "Expected HH:mm, got: " + timestamp);
    }

    @Test
    @DisplayName("system() factory uses User.SYSTEM and MessageType.SYSTEM")
    void systemFactoryUsesSystemSenderAndType() {
        Message message = Message.system("Server reconnected.");

        assertEquals(User.SYSTEM, message.sender());
        assertEquals(MessageType.SYSTEM, message.type());
        assertEquals("Server reconnected.", message.content());
        assertNotNull(message.timestamp());
    }

    @Test
    @DisplayName("canonical 4-arg constructor preserves an explicitly provided timestamp")
    void canonicalConstructorPreservesExplicitTimestamp() {
        // Caminho da desserialização (JEP 359): peer fornece timestamp.
        // Regressão que sobrescrevesse no compact constructor faria mensagens
        // recebidas via wire mostrarem horário "agora" no destinatário.
        Message message = new Message(ALICE, "hello", "23:45", MessageType.CHAT);

        assertEquals("23:45", message.timestamp(),
                "explicit timestamp must NOT be overwritten by the compact constructor");
        assertEquals(ALICE, message.sender());
        assertEquals("hello", message.content());
        assertEquals(MessageType.CHAT, message.type());
    }

    @Test
    @DisplayName("canonical constructor rejects an oversized timestamp")
    void rejectsOversizedTimestamp() {
        // Mantém a invariante "canonical rejeita campos oversized" para o timestamp,
        // o teto do campo. Real é "HH:mm" (5 chars); >16 é forjado.
        assertThrows(IllegalArgumentException.class,
                () -> new Message(ALICE, "hi", "x".repeat(17), MessageType.CHAT));
    }

    @Test
    @DisplayName("round-trip via ObjectStreams preserves all fields and timestamp")
    void serializationRoundTrip() throws Exception {
        // Sem este teste, a defesa JEP 359 (requireNonNull no canonical aplicado
        // à desserialização) é apenas teoria. Também protege wire compatibility
        // (serialVersionUID = 1L): mudança nos fields sem incrementar quebra aqui.
        Message original = new Message(ALICE, "hello", "10:30", MessageType.CHAT);

        ByteArrayOutputStream sink = new ByteArrayOutputStream();
        try (ObjectOutputStream oos = new ObjectOutputStream(sink)) {
            oos.writeObject(original);
        }

        Message restored;
        try (ObjectInputStream ois = new ObjectInputStream(new ByteArrayInputStream(sink.toByteArray()))) {
            restored = (Message) ois.readObject();
        }

        assertEquals(original, restored, "round-trip must preserve value equality (record contract)");
        assertEquals("hello", restored.content());
        assertEquals("10:30", restored.timestamp(),
                "timestamp must survive serialization — must not become 'now' on the peer");
        assertEquals(MessageType.CHAT, restored.type());
        assertEquals(ALICE, restored.sender());
        assertNotSame(original, restored, "round-trip must produce a NEW instance");
    }

    @Nested
    @DisplayName("constructor null defense")
    class NullDefense {

        @Test
        @DisplayName("rejects null sender")
        void rejectsNullSender() {
            assertThrows(NullPointerException.class,
                    () -> new Message(null, "content", MessageType.CHAT));
        }

        @Test
        @DisplayName("rejects null content")
        void rejectsNullContent() {
            assertThrows(NullPointerException.class,
                    () -> new Message(ALICE, null, MessageType.CHAT));
        }

        @Test
        @DisplayName("rejects null type")
        void rejectsNullType() {
            assertThrows(NullPointerException.class,
                    () -> new Message(ALICE, "content", null));
        }

        @Test
        @DisplayName("rejects null content in 2-arg overload (CHAT default)")
        void rejectsNullContentInDefaultOverload() {
            assertThrows(NullPointerException.class,
                    () -> new Message(ALICE, null));
        }
    }
}
