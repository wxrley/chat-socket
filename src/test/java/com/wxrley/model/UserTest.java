package com.wxrley.model;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Testes de {@link User} — regra de {@link User#validate(String)},
 * invariantes do canonical constructor, singleton SYSTEM e serialização.
 */
@DisplayName("User")
class UserTest {

    @Nested
    @DisplayName("validate()")
    class Validate {

        @ParameterizedTest(name = "accepts \"{0}\"")
        @ValueSource(strings = {
                "alice",
                "Bob",
                "a",
                "user_123",
                "12345678901234567890"
        })
        @DisplayName("accepts valid names within the character limit")
        void acceptsValidNames(String name) {
            assertTrue(User.validate(name).isEmpty());
        }

        @ParameterizedTest(name = "rejects \"{0}\"")
        @NullAndEmptySource
        @ValueSource(strings = {" ", "   ", "\t"})
        @DisplayName("rejects null, empty or whitespace-only")
        void rejectsNullEmptyOrBlank(String name) {
            Optional<String> error = User.validate(name);
            assertTrue(error.isPresent());
            assertTrue(error.get().toLowerCase().contains("username"));
        }

        @Test
        @DisplayName("rejects names longer than 20 characters")
        void rejectsLongName() {
            Optional<String> error = User.validate("a".repeat(21));
            assertTrue(error.isPresent());
            assertTrue(error.get().contains("20"));
        }

        @ParameterizedTest(name = "rejects \"{0}\"")
        @ValueSource(strings = {"System", "system", "SYSTEM", "SyStEm"})
        @DisplayName("rejects the reserved name System in any case")
        void rejectsReservedName(String name) {
            Optional<String> error = User.validate(name);
            assertTrue(error.isPresent());
            assertTrue(error.get().toLowerCase().contains("reserved"));
        }

        @Test
        @DisplayName("normalizes surrounding whitespace before validating")
        void normalizesSurroundingWhitespace() {
            assertTrue(User.validate("  alice  ").isEmpty(),
                    "surrounding whitespace is ignored (strip) — normalized name is valid");
        }

        @Test
        @DisplayName("rejects the reserved name even with surrounding whitespace")
        void rejectsReservedNameWithWhitespace() {
            Optional<String> error = User.validate("System ");
            assertTrue(error.isPresent());
            assertTrue(error.get().toLowerCase().contains("reserved"),
                    "'System ' with a space must fall under the reserved-name rule after strip");
        }

        @ParameterizedTest(name = "rejects control-char name")
        @ValueSource(strings = {"a\nb", "a\rb", "a\tb"})
        @DisplayName("rejects names with interior control characters (CWE-117 log/broadcast injection)")
        void rejectsControlChars(String name) {
            // strip() só remove whitespace das bordas — um \n interior sobrevive
            // e injetaria linhas falsas no log do operador e nos broadcasts SYSTEM
            // (renderizados por MessageCell via javafx.scene.text.Text, que honra \n).
            Optional<String> error = User.validate(name);
            assertTrue(error.isPresent());
            assertTrue(error.get().toLowerCase().contains("control"),
                    "a name with an interior control character must fall under the charset rule");
        }
    }

    @Test
    @DisplayName("SYSTEM instance has name \"System\"")
    void systemHasReservedName() {
        assertEquals("System", User.SYSTEM.name());
    }

    @Test
    @DisplayName("equality based on name (record contract)")
    void equalityByName() {
        User alice1 = new User("alice");
        User alice2 = new User("alice");
        User bob = new User("bob");

        assertEquals(alice1, alice2);
        assertEquals(alice1.hashCode(), alice2.hashCode());
        assertNotEquals(alice1, bob);
    }

    @Test
    @DisplayName("equals() respects Object contract — null and different type return false")
    void equalsHonoursObjectContract() {
        // Records geram equals via JEP 395, mas o contrato de Object.equals
        // (reflexivo, simétrico, equals(null)==false, tipo diferente==false)
        // precisa valer porque User é comparado por valor (igualdade de record em
        // broadcasts/testes e dedup lógico) — uma quebra viraria bug sutil de
        // comparação. As coleções do servidor são chaveadas por username (String),
        // não por User.
        User alice = new User("alice");
        assertEquals(alice, alice, "equals must be reflexive");
        assertFalse(alice.equals(null), "equals(null) must return false, never throw NPE");
        assertNotEquals(alice, "alice",
                "equals with a different type must return false, even if the content matches");
        assertNotEquals(alice, new Object());
    }

    @Test
    @DisplayName("SYSTEM is a true singleton — same reference on every access")
    void systemIsSingleton() {
        // SYSTEM é exposto como campo static final (não um getter/factory).
        // Este teste blinda essa forma: um refactor que transforme SYSTEM num
        // método de fábrica quebraria o assertSame e a expectativa de instância
        // única reutilizada em Message.system/ClientHandler.sendAuthSuccess.
        assertSame(User.SYSTEM, User.SYSTEM, "SYSTEM must be a singleton field, not a factory");
        assertNotSame(User.SYSTEM, new User("System"),
                "new User(\"System\") must not collide with the singleton SYSTEM reference");
        assertEquals(User.SYSTEM, new User("System"),
                "but value equality (by name) must hold per record contract");
    }

    @Test
    @DisplayName("round-trip via ObjectStreams preserves equality and re-invokes canonical constructor")
    void serializationRoundTrip() throws Exception {
        // JEP 359: desserialização passa pelo canonical. Sem este round-trip,
        // a defesa do isBlank/length>20 só vale para new User(...) local.
        User original = new User("alice");

        ByteArrayOutputStream sink = new ByteArrayOutputStream();
        try (ObjectOutputStream oos = new ObjectOutputStream(sink)) {
            oos.writeObject(original);
        }

        User restored;
        try (ObjectInputStream ois = new ObjectInputStream(new ByteArrayInputStream(sink.toByteArray()))) {
            restored = (User) ois.readObject();
        }

        assertEquals(original, restored, "round-trip must preserve value equality");
        assertEquals(original.name(), restored.name());
        assertNotSame(original, restored,
                "round-trip must produce a NEW instance (proves real deserialization)");
    }

    @Nested
    @DisplayName("canonical constructor invariants")
    class CanonicalConstructor {

        @Test
        @DisplayName("rejects null name with NullPointerException")
        void rejectsNullName() {
            assertThrows(NullPointerException.class, () -> new User(null));
        }

        @Test
        @DisplayName("rejects name longer than 20 chars with IllegalArgumentException")
        void rejectsOversizedName() {
            assertThrows(IllegalArgumentException.class, () -> new User("a".repeat(21)));
        }

        @ParameterizedTest(name = "rejects \"{0}\"")
        @ValueSource(strings = {"", " ", "   ", "\t", "\n"})
        @DisplayName("rejects empty or whitespace-only name with IllegalArgumentException")
        void rejectsBlankName(String name) {
            // Defesa-em-profundidade: JEP 359 invoca o canonical na desserialização,
            // então um User("") forjado por socket cru é barrado no boundary, antes da
            // app logic. ClientHandler.authenticate (via User.validate) também rejeita
            // blank — o canonical apenas o corta mais cedo, server-authoritative.
            assertThrows(IllegalArgumentException.class, () -> new User(name));
        }

        @ParameterizedTest(name = "rejects control-char name")
        @ValueSource(strings = {"a\nb", "a\rb", "a\tb", "alice\nFAKE"})
        @DisplayName("rejects interior control characters with IllegalArgumentException (CWE-117 log/broadcast injection)")
        void rejectsControlChars(String name) {
            // JEP 359 invoca o canonical na desserialização, então um peer forjando
            // User("x\n[DISCONNECTION] y") é barrado no boundary — sem isso o \n
            // injetaria linhas falsas no log do operador e nos broadcasts SYSTEM
            // (joined/left/reconnected) renderizados por MessageCell via Text.
            assertThrows(IllegalArgumentException.class, () -> new User(name));
        }

        @Test
        @DisplayName("accepts the reserved 'System' name for the SYSTEM constant")
        void allowsReservedNameAtConstructorLevel() {
            User systemUser = new User("System");
            assertEquals("System", systemUser.name());
        }

        @Test
        @DisplayName("strips surrounding whitespace from the stored name (single source of truth)")
        void stripsSurroundingWhitespace() {
            assertEquals("alice", new User("  alice  ").name(),
                    "the canonical constructor normalizes the name — also applies during deserialization (JEP 359)");
            assertEquals("alice", new User("alice ").name());
        }
    }
}
