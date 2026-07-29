package com.wxrley.utils;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.Closeable;
import java.io.IOException;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Testes de {@link IoUtils#closeQuietly(Closeable...)}.
 *
 * Valida a invariante crítica: falha em um {@code close()} não impede os
 * seguintes. Defesa-em-profundidade do helper varargs — os chamadores atuais
 * ({@code Connection.closeResources}, {@code ClientHandler.disconnect}) passam
 * um único {@code socket}, mas o helper preserva a garantia para qualquer
 * quantidade de recursos.
 */
@DisplayName("IoUtils.closeQuietly()")
class IoUtilsTest {

    /** Closeable que conta invocações de {@code close()} — permite asserir que cada recurso é fechado sem double-close. */
    private static final class RecordingCloseable implements Closeable {
        int closeCount = 0;

        @Override
        public void close() {
            closeCount++;
        }

        boolean wasClosed() {
            return closeCount > 0;
        }
    }

    /** Closeable que sempre lança IOException — simula recurso já corrompido. */
    private static final class FailingCloseable implements Closeable {
        boolean closeAttempted = false;

        @Override
        public void close() throws IOException {
            closeAttempted = true;
            throw new IOException("simulated close failure");
        }
    }

    @Test
    @DisplayName("null elements in varargs are skipped without NPE")
    void skipsNullElements() {
        // Cenário real: Connection.closeResources passa apenas o socket (que pode
        // ser null se a conexão falhou antes da atribuição); o helper tolera null
        // e varargs vazio sem NPE.
        assertDoesNotThrow(() -> IoUtils.closeQuietly((Closeable) null));
        assertDoesNotThrow(() -> IoUtils.closeQuietly(null, null, null));
    }

    @Test
    @DisplayName("empty varargs is a no-op")
    void emptyVarargsIsNoOp() {
        assertDoesNotThrow(() -> IoUtils.closeQuietly());
    }

    @Test
    @DisplayName("closes all valid resources exactly once")
    void closesAllValidResources() {
        RecordingCloseable a = new RecordingCloseable();
        RecordingCloseable b = new RecordingCloseable();
        RecordingCloseable c = new RecordingCloseable();

        IoUtils.closeQuietly(a, b, c);

        assertTrue(a.wasClosed(), "first resource must be closed");
        assertTrue(b.wasClosed(), "second resource must be closed");
        assertTrue(c.wasClosed(), "third resource must be closed");
        assertFalse(a.closeCount > 1, "no resource should be closed more than once");
    }

    @Test
    @DisplayName("failure in one close() does NOT prevent subsequent resources from closing")
    void failureDoesNotShortCircuit() {
        // Razão de existir do helper: o try/catch por elemento garante que uma
        // IOException em um close() não impeça os recursos seguintes → sem leak de
        // FD caso o helper feche múltiplos recursos (hoje os chamadores passam só
        // o socket; esta é a garantia genérica).
        FailingCloseable failing = new FailingCloseable();
        RecordingCloseable afterFailure1 = new RecordingCloseable();
        RecordingCloseable afterFailure2 = new RecordingCloseable();

        assertDoesNotThrow(
                () -> IoUtils.closeQuietly(failing, afterFailure1, afterFailure2),
                "closeQuietly must never propagate IOException to caller");

        assertTrue(failing.closeAttempted, "the failing close() must have been invoked");
        assertTrue(afterFailure1.wasClosed(),
                "resource AFTER a failing one MUST still be closed");
        assertTrue(afterFailure2.wasClosed(),
                "all subsequent resources after failure must be closed");
    }

    @Test
    @DisplayName("nulls and valid resources can be mixed — only valid ones are closed")
    void mixesNullsAndResources() {
        RecordingCloseable a = new RecordingCloseable();
        RecordingCloseable b = new RecordingCloseable();

        IoUtils.closeQuietly(null, a, null, b, null);

        assertTrue(a.wasClosed());
        assertTrue(b.wasClosed());
    }
}
