package com.wxrley.utils;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Testes de {@link IpValidator#isValid(String)}.
 *
 * A validação vive em {@link IpValidator} e {@code LoginController.validateInputs}
 * apenas a delega, então o teste exercita o validador diretamente, sem tocar na
 * FX Thread.
 */
@DisplayName("IpValidator.isValid()")
class IpValidatorTest {

    @Nested
    @DisplayName("accepts")
    class Accepts {

        @ParameterizedTest(name = "\"{0}\"")
        @ValueSource(strings = {"localhost"})
        @DisplayName("the \"localhost\" shortcut")
        void localhost(String ip) {
            assertTrue(IpValidator.isValid(ip));
        }

        @ParameterizedTest(name = "\"{0}\"")
        @ValueSource(strings = {
                "127.0.0.1",
                "192.168.1.1",
                "10.0.0.1",
                "255.255.255.255"
        })
        @DisplayName("valid IPv4 addresses")
        void validIpv4(String ip) {
            assertTrue(IpValidator.isValid(ip));
        }

        @ParameterizedTest(name = "\"{0}\"")
        @ValueSource(strings = {
                "::1",
                "fe80::abcd",
                "2001:db8::1",
                "2001:db8:0:0:0:0:0:1"
        })
        @DisplayName("valid IPv6 addresses (compact and full form)")
        void validIpv6(String ip) {
            assertTrue(IpValidator.isValid(ip));
        }
    }

    @Nested
    @DisplayName("rejects")
    class Rejects {

        @ParameterizedTest(name = "\"{0}\"")
        @ValueSource(strings = {
                "192.168.1.300",      // octeto > 255
                "256.0.0.1",          // primeiro octeto > 255
                "300.1.2.3",          // octeto > 255 (barrado pelo regex estrito, sem DNS)
                "999.999.999.999",    // todos os octetos > 255
                "1.2.3.256",          // último octeto > 255
                "01.02.03.04",        // octetos com zero à esquerda (não-canônico)
                "1.2.3",              // menos de 4 octetos
                "1.2.3.4.5",          // mais de 4 octetos
                "abc.def.ghi.jkl"     // não-numérico
        })
        @DisplayName("IPv4 with invalid format or range — rejected by the strict octet regex (no DNS)")
        void invalidIpv4(String ip) {
            assertFalse(IpValidator.isValid(ip));
        }

        @ParameterizedTest(name = "\"{0}\"")
        @ValueSource(strings = {
                ":::::",
                "xyz::abc",
                "gggg::1"
        })
        @DisplayName("IPv6 with invalid hex or structure")
        void invalidIpv6(String ip) {
            assertFalse(IpValidator.isValid(ip));
        }

        @ParameterizedTest(name = "\"{0}\"")
        @ValueSource(strings = {
                "host:80",            // host:porta — erro comum; letras não-hex
                "server:3000",
                "my-server:8080",
                "abc:def",            // só-hex com ':' mas IPv6 inválido
                "1:2:3"
        })
        @DisplayName("colon strings that are not IPv6 literals — rejected before the name resolver (no blocking DNS on the FX thread)")
        void colonButNotIpv6(String ip) {
            // Regressão do gate IPv6: sem ele, host:porta cairia no getaddrinfo
            // nativo (DNS bloqueante) ao ser chamado na FX Thread.
            assertFalse(IpValidator.isValid(ip));
        }

        @ParameterizedTest(name = "\"{0}\"")
        @ValueSource(strings = {
                "0.0.0.0",            // IPv4 unspecified — endereço de bind, não destino
                "::",                 // IPv6 unspecified (compacta)
                "0:0:0:0:0:0:0:0"     // IPv6 unspecified (estendida)
        })
        @DisplayName("the \"any\" address (IPv4 0.0.0.0 / IPv6 ::)")
        void rejectsAnyLocalAddress(String ip) {
            assertFalse(IpValidator.isValid(ip));
        }

        @ParameterizedTest(name = "\"{0}\"")
        @ValueSource(strings = {"notanip", "..."})
        @DisplayName("inputs that are neither IP nor localhost")
        void notAnIp(String ip) {
            assertFalse(IpValidator.isValid(ip));
        }

        @ParameterizedTest(name = "\"{0}\"")
        @NullAndEmptySource
        @ValueSource(strings = {" ", "\t", "   "})
        @DisplayName("null, empty or blank input — returns false instead of NPE")
        void nullOrBlank(String ip) {
            // API pública defensiva: NPE acoplaria caller à ordem das checagens internas.
            assertFalse(IpValidator.isValid(ip));
        }
    }
}
