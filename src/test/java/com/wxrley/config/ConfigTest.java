package com.wxrley.config;

import com.wxrley.enums.ConnectionStatus;
import com.wxrley.enums.MessageType;
import com.wxrley.model.Message;
import com.wxrley.model.User;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.io.ObjectInputFilter;
import java.io.ObjectInputFilter.FilterInfo;
import java.io.ObjectInputFilter.Status;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Testes de {@link Config#WIRE_FILTER} — defesa ativa contra gadget chains
 * de desserialização. Constantes literais (porta, timeouts) não são testadas:
 * {@code assertEquals(3000, SERVER_PORT)} é tautologia.
 *
 * Uma alteração silenciosa no filtro (ex: remover o {@code !*} final ou
 * trocar {@code com.wxrley.model.*} por algo mais permissivo) abriria a
 * porta para CVE-2015-4852 e similares sem sinal em runtime.
 */
@DisplayName("Config")
class ConfigTest {

    /**
     * Stub mínimo para os testes de class-name: fixa {@code arrayLength=-1} e
     * {@code depth=1}, então só {@link FilterInfo#serialClass()} varia — exatamente
     * o que a whitelist do {@link Config#WIRE_FILTER} consulta. Os limites de recurso
     * (maxarray/maxdepth) usam {@link #limitInfo} em vez deste stub.
     */
    private static FilterInfo info(Class<?> clazz) {
        return new FilterInfo() {
            @Override public Class<?> serialClass() { return clazz; }
            @Override public long arrayLength() { return -1; }
            @Override public long depth() { return 1; }
            @Override public long references() { return 0; }
            @Override public long streamBytes() { return 0; }
        };
    }

    @Nested
    @DisplayName("WIRE_FILTER")
    class WireFilter {

        @Test
        @DisplayName("ALLOWS all classes that legitimately travel on the protocol wire")
        void allowsWhitelistedClasses() {
            ObjectInputFilter filter = Config.WIRE_FILTER;

            assertEquals(Status.ALLOWED, filter.checkInput(info(User.class)),
                    "User is deserialized during the handshake");
            assertEquals(Status.ALLOWED, filter.checkInput(info(Message.class)),
                    "Message travels on every CHAT/SYSTEM/AUTH_*");
            assertEquals(Status.ALLOWED, filter.checkInput(info(MessageType.class)),
                    "MessageType is a field of Message");
            assertEquals(Status.ALLOWED, filter.checkInput(info(Enum.class)),
                    "java.lang.Enum is load-bearing: deserializing an enum consults the base class "
                            + "Enum (superclass), not just the concrete type — removing the filter entry "
                            + "would reject every Message on the wire (integration would catch it, but late)");

            assertEquals(Status.ALLOWED, filter.checkInput(info(Boolean.class)),
                    "Boolean is the second object of the handshake (isReconnection)");
        }

        @Test
        @DisplayName("REJECTS classes outside the whitelist — defense against gadget chains")
        void rejectsClassesOutsideWhitelist() {
            ObjectInputFilter filter = Config.WIRE_FILTER;

            // Containers do JDK são vetor clássico (família CVE-2015-4852).
            assertEquals(Status.REJECTED, filter.checkInput(info(ArrayList.class)),
                    "ArrayList is a classic gadget-chain vector — MUST be rejected");
            assertEquals(Status.REJECTED, filter.checkInput(info(HashMap.class)),
                    "HashMap likewise");
            assertEquals(Status.REJECTED, filter.checkInput(info(HashSet.class)),
                    "HashSet likewise");
            assertEquals(Status.REJECTED, filter.checkInput(info(ConfigTest.class)),
                    "classes outside com.wxrley.model/enums fall to the final !*");

            // ConnectionStatus é interno ao cliente (status de UI) e nunca cruza o
            // wire — a whitelist nomeia só MessageType, então ConnectionStatus cai
            // no !* final. Espelha String/Integer abaixo: minimalidade do filtro. (F5)
            assertEquals(Status.REJECTED, filter.checkInput(info(ConnectionStatus.class)),
                    "ConnectionStatus is never serialized — it must not pass the filter");

            // String e Number NÃO estão na whitelist (sem entradas mortas):
            // String escalar trafega via TC_STRING fora do class filter, e nada de
            // tipo Number trafega no protocolo. checkInput retorna REJECTED para
            // ambas — documenta a minimalidade intencional do filtro.
            assertEquals(Status.REJECTED, filter.checkInput(info(String.class)),
                    "scalar String bypasses the class filter via TC_STRING — it need not be on the whitelist");
            assertEquals(Status.REJECTED, filter.checkInput(info(Integer.class)),
                    "no Number type travels on the protocol");
        }

        @Test
        @DisplayName("REJECTS arrays via maxarray=0 — blocks giant-array pre-allocation")
        void rejectsArraysViaMaxArray() {
            ObjectInputFilter filter = Config.WIRE_FILTER;
            // O protocolo nunca envia arrays; maxarray=0 zera o vetor de pré-alocação
            // (new T[Integer.MAX_VALUE]) mesmo para componente allow-listed.
            assertEquals(Status.REJECTED, filter.checkInput(limitInfo(String[].class, 1, 1)),
                    "any array (arrayLength >= 1) must be REJECTED by maxarray=0");
            assertEquals(Status.REJECTED, filter.checkInput(limitInfo(Message[].class, 100, 1)),
                    "an array of an allow-listed type is also blocked by maxarray=0");
        }

        @Test
        @DisplayName("REJECTS object graphs deeper than maxdepth=10")
        void rejectsExcessiveDepth() {
            ObjectInputFilter filter = Config.WIRE_FILTER;
            assertEquals(Status.ALLOWED, filter.checkInput(limitInfo(Message.class, -1, 10)),
                    "depth at the limit (10) is still allowed");
            assertEquals(Status.REJECTED, filter.checkInput(limitInfo(Message.class, -1, 11)),
                    "depth above maxdepth=10 must be REJECTED");
        }
    }

    /** Stub com arrayLength/depth configuráveis para exercitar os limites de recurso do filtro. */
    private static FilterInfo limitInfo(Class<?> clazz, long arrayLength, long depth) {
        return new FilterInfo() {
            @Override public Class<?> serialClass() { return clazz; }
            @Override public long arrayLength() { return arrayLength; }
            @Override public long depth() { return depth; }
            @Override public long references() { return 0; }
            @Override public long streamBytes() { return 0; }
        };
    }
}
