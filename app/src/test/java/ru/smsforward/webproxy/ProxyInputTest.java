package ru.smsforward.webproxy;

import org.junit.Test;
import java.util.Base64;

import static org.junit.Assert.*;

public class ProxyInputTest {
    private static final String SECRET = "aa".repeat(16);

    @Test
    public void acceptsTypedDomainAndOptionalPath() {
        ProxyInput input = ProxyInput.parse("https://Proxy.Example.net/relay/site_a", "DD" + SECRET);
        assertEquals("proxy.example.net", input.host);
        assertEquals("relay/site_a", input.path);
        assertEquals("dd" + SECRET, input.secret);
    }

    @Test
    public void acceptsBothOfficialLinkForms() {
        for (String scheme : new String[] {"https://t.me/webproxy", "tg://webproxy"}) {
            ProxyInput input = ProxyInput.parseLink(scheme + "?server=proxy.example.net&secret=" + SECRET);
            assertEquals("proxy.example.net", input.host);
            assertEquals("", input.path);
            assertEquals(SECRET, input.secret);
        }
    }

    @Test
    public void decodesMarkedSecretForPath() {
        byte[] marked = new byte[17];
        java.util.Arrays.fill(marked, (byte) 0xaa);
        marked[0] = 0x70;
        String secret = Base64.getUrlEncoder().withoutPadding().encodeToString(marked);
        ProxyInput input = ProxyInput.parseLink(
            "https://t.me/webproxy?server=proxy.example.net%2Frelay&secret=" + secret);
        assertEquals("relay", input.path);
        assertEquals(SECRET, input.secret);
    }

    @Test
    public void rejectsWrongProxyTypesAndUnsafeAddresses() {
        for (String address : new String[] {
            "https://t.me/socks?server=proxy.example.net&secret=" + SECRET,
            "http://proxy.example.net", "https://user@proxy.example.net", "proxy.example.net:443",
            "127.0.0.1", "proxy.example.net/relay/../test", "proxy.example.net/relay%2Fone",
            "https://t.me/webproxy?server=proxy.example.net&server=example.org&secret=" + SECRET,
        }) {
            assertThrows(IllegalArgumentException.class,
                () -> ProxyInput.parse(address, address.contains("t.me/") ? "" : SECRET));
        }
        assertThrows(IllegalArgumentException.class, () -> ProxyInput.parse("proxy.example.net", "ee" + SECRET));
        assertThrows(IllegalArgumentException.class, () -> ProxyInput.parseLink("https://proxy.example.net/relay"));
    }
}
