package com.wxrley.server;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Consumer;

/**
 * Sondas compartilhadas pelos testes {@code @Tag("stress")} (soak/stress de
 * concorrência). Oráculos de LEAK e de ERRO sob carga.
 *
 * Limitação honesta da plataforma: NÃO há contagem direta de virtual threads —
 * {@link Thread#getAllStackTraces()}/{@code Thread.enumerate} operam sobre
 * {@code ThreadGroup} e não enxergam virtual threads (JEP 444). Por isso o oráculo
 * de leak é (1) {@link #fdCount()} sobre {@code /proc/self/fd} — pega o que importa,
 * o socket vazado — somado a (2) os seams {@code Server.clientCount()}/
 * {@code recentlyDisconnectedSize()} e (3) {@link #heapUsedAfterGc()} como detector
 * GROSSO de leak de objeto. Contagem precisa de virtual thread exigiria JFR
 * ({@code jdk.VirtualThreadStart/End}) — fora do escopo deste harness.
 */
final class StressProbes {

    private StressProbes() {}

    /** {@code /proc/self/fd} existe? O oráculo de FD é Linux-only (CI ubuntu + dev Linux). */
    static boolean fdCountSupported() {
        return Files.isDirectory(Path.of("/proc/self/fd"));
    }

    /**
     * Nº de file descriptors abertos no processo (entradas em {@code /proc/self/fd}).
     * Oráculo PRIMÁRIO de leak de socket. Inclui FDs próprios da JVM (jars, epoll) que
     * flutuam — usar SEMPRE como delta (baseline pós-warmup vs pós-quiescência), com folga.
     */
    static int fdCount() {
        try (var fds = Files.list(Path.of("/proc/self/fd"))) {
            return (int) fds.count();
        } catch (IOException e) {
            return -1;
        }
    }

    /**
     * Heap usado (bytes) após GC. Oráculo GROSSO de leak de objeto — GC é
     * não-determinístico, então asserir só crescimento monotônico grande (ex.: milhares
     * de handlers vazados), nunca um delta fino.
     */
    static long heapUsedAfterGc() {
        System.gc();
        try {
            Thread.sleep(50);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        System.gc();
        Runtime r = Runtime.getRuntime();
        return r.totalMemory() - r.freeMemory();
    }

    /**
     * {@code Consumer<String>} de log que CONTA por prefixo e guarda só linhas de erro —
     * não uma lista ilimitada (um soak com milhares de ciclos vazaria memória de log).
     * Thread-safe ({@link Server} loga de várias virtual threads).
     */
    static final class LogCounter implements Consumer<String> {

        private static final List<String> PREFIXES =
                List.of("[DROP]", "[CONNECTION]", "[DISCONNECTION]", "[REJECTED]", "[SERVER]");

        private final ConcurrentHashMap<String, LongAdder> counts = new ConcurrentHashMap<>();

        /** Linhas inesperadas — qualquer {@code [ERROR]} ou "Unexpected". Devem ficar vazias. */
        final CopyOnWriteArrayList<String> errors = new CopyOnWriteArrayList<>();

        @Override
        public void accept(String line) {
            if (line.contains("[ERROR]") || line.contains("Unexpected")) {
                errors.add(line);
            }
            for (String prefix : PREFIXES) {
                if (line.contains(prefix)) {
                    counts.computeIfAbsent(prefix, k -> new LongAdder()).increment();
                }
            }
        }

        long count(String prefix) {
            LongAdder adder = counts.get(prefix);
            return adder == null ? 0 : adder.sum();
        }
    }
}
