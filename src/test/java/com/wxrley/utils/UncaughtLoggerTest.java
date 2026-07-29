package com.wxrley.utils;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Testes de {@link UncaughtLogger#format(Thread, Throwable)} — função pura e
 * fonte ÚNICA do formato de log compartilhada pelos uncaught handlers do cliente
 * ({@link UncaughtLogger#log}) e do servidor ({@code Server.logUncaught}). Pinar
 * o formato impede drift entre os dois sinks. Cobre os DOIS arms do ternário de
 * localização (stack populado vs vazio) — sem JavaFX, sem socket, sem I/O.
 */
@DisplayName("UncaughtLogger.format()")
class UncaughtLoggerTest {

    @Test
    @DisplayName("includes thread name, exception type, message and the first stack frame")
    void formatsWithStackFrame() {
        Thread t = new Thread(() -> {}, "chat-listener");
        // Construída normalmente → stack trace populado (este método é o frame[0]).
        RuntimeException e = new IllegalStateException("boom");

        String out = UncaughtLogger.format(t, e);

        assertTrue(out.startsWith("[ERROR] chat-listener: IllegalStateException: boom at "),
                "expected prefix '[ERROR] <thread>: <Class>: <msg> at ', got: " + out);
        assertTrue(out.contains("UncaughtLoggerTest"),
                "should include the first stack frame (this test), got: " + out);
    }

    @Test
    @DisplayName("omits the ' at <frame>' suffix when the stack trace is empty")
    void formatsWithoutStackFrame() {
        Thread t = new Thread(() -> {}, "n");
        RuntimeException e = new IllegalStateException("x");
        e.setStackTrace(new StackTraceElement[0]); // prepara o arm vazio do ternário de localização em UncaughtLogger.format

        String out = UncaughtLogger.format(t, e);

        assertFalse(out.contains(" at "),
                "with no frames, there should be no ' at ' suffix, got: " + out);
        assertEquals("[ERROR] n: IllegalStateException: x", out,
                "empty stack → line without location");
    }

    @Test
    @DisplayName("renders a null exception message as 'null' (no NPE)")
    void formatsNullMessage() {
        Thread t = new Thread(() -> {}, "n");
        RuntimeException e = new RuntimeException(); // getMessage() == null
        e.setStackTrace(new StackTraceElement[0]);

        String out = UncaughtLogger.format(t, e);

        assertEquals("[ERROR] n: RuntimeException: null", out,
                "getMessage()==null should become the string 'null', without throwing");
    }
}
