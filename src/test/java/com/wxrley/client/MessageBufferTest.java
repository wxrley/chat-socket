package com.wxrley.client;

import com.wxrley.enums.ConnectionStatus;
import com.wxrley.enums.MessageType;
import com.wxrley.model.Message;
import com.wxrley.model.User;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Testes de {@link MessageBuffer} — ordem de drenagem, substituição do
 * {@code pendingStatus}, defesa contra {@code null} e segurança de corrida
 * entre {@link MessageBuffer#offer} e {@link MessageBuffer#setCallbacks}.
 *
 * Testes unitários puros — sem socket, sem JavaFX. Package-private para
 * alcançar a classe package-private sob teste.
 */
@DisplayName("MessageBuffer")
class MessageBufferTest {

    private static final User ALICE = new User("alice");

    private MessageBuffer buffer;
    private List<Message> deliveredMessages;
    private List<ConnectionStatus> deliveredStatuses;
    /**
     * Lista única que captura mensagens e status na ordem de entrega.
     * Essencial para validar "status antes das mensagens" sem inferir ordem
     * comparando duas listas separadas.
     */
    private List<Object> orderedEvents;

    @BeforeEach
    void setup() {
        buffer = new MessageBuffer();
        deliveredMessages = new ArrayList<>();
        deliveredStatuses = new ArrayList<>();
        orderedEvents = new ArrayList<>();
    }

    private void registerCallbacks() {
        buffer.setCallbacks(
                m -> { deliveredMessages.add(m); orderedEvents.add(m); },
                s -> { deliveredStatuses.add(s); orderedEvents.add(s); }
        );
    }

    @Nested
    @DisplayName("setCallbacks() null defense")
    class SetCallbacksNullDefense {

        @Test
        @DisplayName("rejects null onMessage with NPE naming the parameter")
        void rejectsNullOnMessage() {
            Consumer<ConnectionStatus> okStatus = s -> {};
            NullPointerException npe = assertThrows(NullPointerException.class,
                    () -> buffer.setCallbacks(null, okStatus));
            assertTrue(npe.getMessage() != null && npe.getMessage().contains("onMessage"),
                    "NPE should name 'onMessage', got: " + npe.getMessage());
        }

        @Test
        @DisplayName("rejects null onStatus with NPE naming the parameter")
        void rejectsNullOnStatus() {
            Consumer<Message> okMessage = m -> {};
            NullPointerException npe = assertThrows(NullPointerException.class,
                    () -> buffer.setCallbacks(okMessage, null));
            assertTrue(npe.getMessage() != null && npe.getMessage().contains("onStatus"),
                    "NPE should name 'onStatus', got: " + npe.getMessage());
        }
    }

    @Nested
    @DisplayName("immediate delivery (callbacks already registered)")
    class ImmediateDelivery {

        @Test
        @DisplayName("offer() after setCallbacks delivers synchronously")
        void offerAfterSetCallbacksDeliversNow() {
            registerCallbacks();
            Message m = new Message(ALICE, "hi", MessageType.CHAT);

            buffer.offer(m);

            assertEquals(List.of(m), deliveredMessages);
        }

        @Test
        @DisplayName("emitStatus() after setCallbacks delivers synchronously")
        void emitStatusAfterSetCallbacksDeliversNow() {
            registerCallbacks();

            buffer.emitStatus(ConnectionStatus.RECONNECTED);

            assertEquals(List.of(ConnectionStatus.RECONNECTED), deliveredStatuses);
        }
    }

    @Nested
    @DisplayName("buffered delivery (callbacks not yet registered)")
    class BufferedDelivery {

        @Test
        @DisplayName("offer() before setCallbacks buffers and drains in FIFO on register")
        void offerBeforeSetCallbacksBuffers() {
            Message m1 = new Message(ALICE, "first", MessageType.CHAT);
            Message m2 = new Message(ALICE, "second", MessageType.CHAT);

            buffer.offer(m1);
            buffer.offer(m2);
            assertTrue(deliveredMessages.isEmpty(),
                    "no delivery expected before setCallbacks");

            registerCallbacks();

            assertEquals(List.of(m1, m2), deliveredMessages,
                    "buffered messages should be drained in FIFO order");
        }

        @Test
        @DisplayName("offerSilent() never triggers drain — even with callbacks ready")
        void offerSilentDoesNotDrain() {
            registerCallbacks();
            Message welcome = new Message(ALICE, "welcome", MessageType.SYSTEM);

            buffer.offerSilent(welcome);

            assertTrue(deliveredMessages.isEmpty(),
                    "offerSilent must NOT trigger drainPending immediately");

            // Próximo offer drena ambas em FIFO — confirma que a silent foi enfileirada.
            Message next = new Message(ALICE, "next", MessageType.CHAT);
            buffer.offer(next);

            assertEquals(List.of(welcome, next), deliveredMessages,
                    "subsequent offer() should drain the silent message too, in FIFO order");
        }

        @Test
        @DisplayName("emitStatus() before setCallbacks buffers the status")
        void emitStatusBeforeSetCallbacksBuffers() {
            buffer.emitStatus(ConnectionStatus.DISCONNECTED);
            assertTrue(deliveredStatuses.isEmpty(), "no delivery before callbacks");

            registerCallbacks();

            assertEquals(List.of(ConnectionStatus.DISCONNECTED), deliveredStatuses);
        }

        @Test
        @DisplayName("multiple emitStatus() pre-callbacks: only the LAST is preserved")
        void emitStatusReplacesPriorBuffered() {
            // pendingStatus mantém só o último — para a UI o estado atual basta.
            buffer.emitStatus(ConnectionStatus.DISCONNECTED);
            buffer.emitStatus(ConnectionStatus.RECONNECTED);
            buffer.emitStatus(ConnectionStatus.FAILED);

            registerCallbacks();

            assertEquals(List.of(ConnectionStatus.FAILED), deliveredStatuses,
                    "intermediate statuses must be overwritten; only the last is delivered");
        }
    }

    @Nested
    @DisplayName("drain ordering invariant")
    class DrainOrder {

        @Test
        @DisplayName("buffered status is delivered BEFORE buffered messages")
        void statusDeliveredBeforeMessagesOnDrain() {
            // Invariante: se DISCONNECTED estiver pendente, a UI deve desabilitar
            // input ANTES de renderizar quaisquer mensagens em backlog.
            Message m1 = new Message(ALICE, "first", MessageType.CHAT);
            Message m2 = new Message(ALICE, "second", MessageType.CHAT);

            buffer.offer(m1);
            buffer.emitStatus(ConnectionStatus.DISCONNECTED);
            buffer.offer(m2);

            registerCallbacks();

            assertEquals(3, orderedEvents.size(),
                    "expected 1 status + 2 messages, got: " + orderedEvents);
            assertSame(ConnectionStatus.DISCONNECTED, orderedEvents.get(0),
                    "status MUST be the first event delivered on drain");
            assertSame(m1, orderedEvents.get(1),
                    "messages must follow in FIFO order after status");
            assertSame(m2, orderedEvents.get(2));
        }
    }

    @Nested
    @DisplayName("setCallbacks() called more than once")
    class SetCallbacksTwice {

        @Test
        @DisplayName("second call replaces consumers; future deliveries go to the new sink")
        void secondCallReplacesConsumers() {
            List<Message> firstSink = new ArrayList<>();
            List<Message> secondSink = new ArrayList<>();

            buffer.setCallbacks(firstSink::add, s -> {});
            Message m1 = new Message(ALICE, "to-first", MessageType.CHAT);
            buffer.offer(m1);
            assertEquals(List.of(m1), firstSink,
                    "first consumer should receive messages while registered");

            buffer.setCallbacks(secondSink::add, s -> {});
            Message m2 = new Message(ALICE, "to-second", MessageType.CHAT);
            buffer.offer(m2);

            assertEquals(List.of(m1), firstSink,
                    "first consumer must NOT receive messages after being replaced");
            assertEquals(List.of(m2), secondSink,
                    "second consumer receives messages offered after registration");
        }
    }

    @Nested
    @DisplayName("concurrent offer() + setCallbacks() — race-safety")
    class Concurrency {

        @Test
        @DisplayName("offer() in parallel with setCallbacks() delivers each message exactly once")
        void concurrentOfferAndSetCallbacksLosesNoneAndDuplicatesNone() throws Exception {
            // Race coberta pelo synchronized de drainPending + ConcurrentLinkedQueue:
            // produtor (listener) chama offer enquanto FX Thread chama setCallbacks.
            // poll() do ConcurrentLinkedQueue já é atômico/lock-free (nunca entrega
            // o mesmo elemento duas vezes), logo NÃO há duplicação; o synchronized
            // serializa os accept() para não entregar FORA DE ORDEM, e o
            // enqueue-then-drain impede perda. 50 iterações amplificam a janela.
            for (int iter = 0; iter < 50; iter++) {
                runOneStressIteration(500);
            }
        }

        private void runOneStressIteration(int messageCount) throws Exception {
            MessageBuffer freshBuffer = new MessageBuffer();
            List<Message> sink = new CopyOnWriteArrayList<>();
            CountDownLatch start = new CountDownLatch(1);
            CountDownLatch done = new CountDownLatch(2);

            Thread producer = Thread.ofVirtual().start(() -> {
                try {
                    start.await();
                    for (int i = 0; i < messageCount; i++) {
                        freshBuffer.offer(new Message(ALICE, "m-" + i, MessageType.CHAT));
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    done.countDown();
                }
            });

            Thread registrar = Thread.ofVirtual().start(() -> {
                try {
                    start.await();
                    freshBuffer.setCallbacks(sink::add, s -> {});
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    done.countDown();
                }
            });

            start.countDown();
            assertTrue(done.await(5, TimeUnit.SECONDS),
                    "stress iteration must complete within 5s");

            producer.join(2000);
            registrar.join(2000);

            assertEquals(messageCount, sink.size(),
                    "expected " + messageCount + " deliveries, got " + sink.size()
                            + " — race introduced duplication or loss");

            Set<String> uniqueContents = sink.stream()
                    .map(Message::content)
                    .collect(Collectors.toSet());
            assertEquals(messageCount, uniqueContents.size(),
                    "expected each message delivered exactly once; duplicates detected");
        }

        @Test
        @DisplayName("emitStatus concurrent with setCallbacks never delivers RECONNECTED before buffered DISCONNECTED")
        void emitStatusOrderUnderConcurrentSetCallbacks() throws Exception {
            // A corrida que este teste fecha: com a ENTREGA do status fora do monitor, um
            // emitStatus(RECONNECTED) poderia chamar accept ANTES de setCallbacks entregar
            // o DISCONNECTED bufferizado → ordem [RECONNECTED, DISCONNECTED], UI presa em
            // "desconectado" com a sessão viva.
            //
            // Por isso setCallbacks E emitStatus entregam o status DENTRO do
            // synchronized(this), então a ordem de entrega = ordem de aquisição
            // do monitor e a inversão é estruturalmente impossível. Stress 200
            // iterações amplifica timing.
            for (int iter = 0; iter < 200; iter++) {
                MessageBuffer freshBuffer = new MessageBuffer();
                List<ConnectionStatus> delivered = new CopyOnWriteArrayList<>();
                CountDownLatch start = new CountDownLatch(1);
                CountDownLatch done = new CountDownLatch(2);

                // Pré-bufferiza o status mais antigo.
                freshBuffer.emitStatus(ConnectionStatus.DISCONNECTED);

                Thread emitter = Thread.ofVirtual().start(() -> {
                    try {
                        start.await();
                        freshBuffer.emitStatus(ConnectionStatus.RECONNECTED);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    } finally {
                        done.countDown();
                    }
                });

                Thread registrar = Thread.ofVirtual().start(() -> {
                    try {
                        start.await();
                        freshBuffer.setCallbacks(m -> {}, delivered::add);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    } finally {
                        done.countDown();
                    }
                });

                start.countDown();
                assertTrue(done.await(5, TimeUnit.SECONDS),
                        "iter " + iter + ": stress iteration must complete within 5s");
                emitter.join(2000);
                registrar.join(2000);

                // Checagem de ORDEM apenas: das sequências que a corrida pode produzir,
                // a única inaceitável aqui é [RECONNECTED, DISCONNECTED] — estado antigo
                // entregue por último. As asserções de liveness logo abaixo estreitam o
                // conjunto ainda mais, descartando [] e [DISCONNECTED].
                for (int i = 0; i < delivered.size() - 1; i++) {
                    assertFalse(
                            delivered.get(i) == ConnectionStatus.RECONNECTED
                                    && delivered.get(i + 1) == ConnectionStatus.DISCONNECTED,
                            "iter " + iter + ": status out of order: " + delivered);
                }

                // Liveness: o status NÃO pode sumir. Os únicos resultados válidos são
                // [DISCONNECTED, RECONNECTED] (setCallbacks drenou o pendingStatus antes
                // do emit) ou [RECONNECTED] (emit sobrescreveu o pendingStatus antes do
                // drain) — em AMBOS o último entregue é RECONNECTED (o estado vivo). Sem
                // estas asserções o teste passaria verde mesmo se nada fosse entregue ([])
                // ou se o RECONNECTED se perdesse ([DISCONNECTED]) — falso-verde.
                assertFalse(delivered.isEmpty(),
                        "iter " + iter + ": status lost — nothing was delivered");
                assertSame(ConnectionStatus.RECONNECTED, delivered.get(delivered.size() - 1),
                        "iter " + iter + ": last status delivered must be the live RECONNECTED, got: " + delivered);
            }
        }
    }
}
