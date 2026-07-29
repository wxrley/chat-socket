package com.wxrley.utils;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.regex.Pattern;

/**
 * Validador de endereços IP aceitos como destino de conexão TCP.
 * Usado por {@code LoginController.validateInputs} antes do {@code Connection.connect}.
 *
 * Aceita: {@code "localhost"} (case-insensitive), IPv4 literal, IPv6 literal.
 * Rejeita: endereço "any" ({@code 0.0.0.0} / {@code ::}) — é endereço de bind,
 * não destino.
 */
public final class IpValidator {

    // Octeto 0–255 estrito, e não "\\d{1,3}": este casaria 1–3 dígitos quaisquer
    // (ex.: "300.1.2.3") e entregaria ao getByName entradas que NÃO são literais IPv4
    // válidos, disparando resolução DNS BLOQUEANTE (isValid roda na FX Thread em
    // LoginController). Com o octeto estrito, toda string que casa o regex é um literal
    // válido e getByName a resolve sem DNS.
    private static final String OCTET = "(25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)";

    // Pattern pré-compilado em vez de String + String.matches: matches() compila o regex
    // A CADA chamada, e isValid roda na FX Thread a cada tentativa de conexão. Compilar
    // uma vez na inicialização da classe tira esse custo do caminho do clique. As âncoras
    // ^ e $ são redundantes sob matches() — que já exige casar a entrada inteira — e ficam
    // apenas por legibilidade.
    private static final Pattern IPV4_PATTERN =
            Pattern.compile("^(" + OCTET + "\\.){3}" + OCTET + "$");

    private static final String LOCALHOST = "localhost";

    // Caracteres legais na PARTE DE ENDEREÇO de um literal IPv6 (hex, ':' e '.'
    // para a forma ipv4-mapped). Usado por isIpv6Literal para pré-filtrar as
    // entradas que chegam ao getByName. Pré-compilado pelo mesmo motivo do IPV4_PATTERN.
    private static final Pattern IPV6_ADDRESS_PATTERN = Pattern.compile("[0-9A-Fa-f:.]+");

    private IpValidator() {}

    /**
     * Retorna {@code true} se {@code ip} é destino TCP válido.
     * Null/blank devolvem {@code false} — não NPE — para permitir uso em
     * pipelines de validação sem checagem prévia do caller.
     *
     * Pré-filtro literal antes de delegar a {@link InetAddress#getByName(String)},
     * reduzindo drasticamente a superfície que chega ao resolver de nomes nativo
     * ({@code getaddrinfo}) — DNS potencialmente bloqueante na FX Thread, onde
     * {@code isValid} roda. Só passam ao {@code getByName} literais IPv4 válidos
     * (octetos 0–255 por {@link #IPV4_PATTERN}) e candidatos a literal IPv6 (ver
     * {@link #isIpv6Literal}); entradas com letras não-hex são barradas antes.
     * O {@code getByName} então resolve o literal sem DNS, e {@code isAnyLocalAddress}
     * rejeita o endereço "any" ({@code 0.0.0.0}/{@code ::}). Entradas arbitrárias
     * ({@code "notanip"}), octetos fora de faixa ({@code "300.1.2.3"}) e host:porta
     * ({@code "servidor:3000"}) são barrados ANTES do {@code getByName}.
     *
     * @param ip texto digitado no campo de IP; {@code null} e blank são tolerados
     * @return {@code true} se {@code ip} é {@code "localhost"} ou literal IPv4/IPv6
     *         que não seja o endereço "any"
     */
    public static boolean isValid(String ip) {
        if (ip == null || ip.isBlank()) return false;
        if (LOCALHOST.equalsIgnoreCase(ip)) return true;

        if (!IPV4_PATTERN.matcher(ip).matches() && !isIpv6Literal(ip)) return false;

        try {
            return !InetAddress.getByName(ip).isAnyLocalAddress();
        } catch (UnknownHostException ignored) {
            return false;
        }
    }

    /**
     * Retorna {@code true} se {@code ip} é um candidato PLAUSÍVEL a literal IPv6 —
     * pré-filtro do ramo IPv6 de {@link #isValid}, que barra entradas com letras
     * não-hex como {@code "host:80"}. Strings degeneradas só com {@code '.'}/{@code ':'}
     * ainda passam e podem cair no resolver, mas não são um IP digitável realista.
     *
     * O {@code getByName} rejeita um candidato all-hex inválido
     * (ex.: {@code "abc:def"}) com "invalid IPv6 address literal" SEM
     * consultar o resolver; mas uma string com letras não-hex e {@code ':'}
     * (ex.: {@code "host:80"}, {@code "servidor:3000"}) é entregue ao
     * {@code getaddrinfo} nativo — DNS potencialmente bloqueante. Por isso o
     * pré-filtro exige que a parte do endereço (antes de um {@code '%scope'} opcional)
     * contenha {@code ':'} e só caracteres de literal IPv6 ({@link #IPV6_ADDRESS_PATTERN}).
     * A zona ({@code %eth0}) fica fora do pré-filtro e é resolvida localmente por
     * {@code getByName} (lookup de interface, não DNS).
     */
    private static boolean isIpv6Literal(String ip) {
        int zone = ip.indexOf('%');
        String address = zone < 0 ? ip : ip.substring(0, zone);
        return address.indexOf(':') >= 0 && IPV6_ADDRESS_PATTERN.matcher(address).matches();
    }
}
