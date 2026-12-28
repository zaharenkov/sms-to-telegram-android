package ru.smsforward.webproxy;

import java.net.IDN;
import java.net.URI;
import java.net.URLDecoder;
import java.io.UnsupportedEncodingException;
import java.util.Base64;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

public final class ProxyInput {
    private static final Pattern DOMAIN = Pattern.compile(
        "(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\\.)+[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?");
    private static final Pattern PATH = Pattern.compile(
        "[a-zA-Z0-9][a-zA-Z0-9_-]*(?:/[a-zA-Z0-9][a-zA-Z0-9_-]*)*");
    private static final Pattern SECRET = Pattern.compile("(?:dd)?[0-9a-f]{32}");

    public final String host;
    public final String path;
    public final String secret;

    private ProxyInput(String host, String path, String secret) {
        this.host = host;
        this.path = path;
        this.secret = secret;
    }

    public static ProxyInput parseLink(String address) {
        String link = address.trim();
        if (!link.startsWith("tg://") && !link.startsWith("https://t.me/")) throw invalidLink();
        return parse(link, "");
    }

    public static ProxyInput parse(String address, String secret) {
        address = address.trim();
        secret = secret.trim();
        boolean fromLink = address.startsWith("tg://") || address.startsWith("https://t.me/");
        if (fromLink) {
            URI link;
            try {
                link = URI.create(address);
            } catch (IllegalArgumentException ignored) {
                throw invalidLink();
            }
            if (!validLink(link) || !secret.isEmpty()) throw invalidLink();
            Map<String, String> fields = new HashMap<>();
            for (String part : link.getRawQuery().split("&", -1)) {
                int equals = part.indexOf('=');
                if (equals < 1) throw invalidLink();
                String key = part.substring(0, equals);
                String value;
                try {
                    value = URLDecoder.decode(part.substring(equals + 1), "UTF-8");
                } catch (IllegalArgumentException | UnsupportedEncodingException ignored) {
                    throw invalidLink();
                }
                if ((!key.equals("server") && !key.equals("secret")) || fields.put(key, value) != null) {
                    throw invalidLink();
                }
            }
            address = fields.get("server");
            secret = fields.get("secret");
            if (address == null || secret == null) throw invalidLink();
        } else if (address.startsWith("https://")) {
            address = address.substring(8);
        }

        int slash = address.indexOf('/');
        String domain = slash < 0 ? address : address.substring(0, slash);
        String path = slash < 0 ? "" : address.substring(slash + 1);
        String host;
        try {
            host = IDN.toASCII(domain, IDN.USE_STD3_ASCII_RULES).toLowerCase(Locale.ROOT);
        } catch (IllegalArgumentException ignored) {
            throw invalidAddress();
        }
        if (host.length() > 253 || !DOMAIN.matcher(host).matches()
            || host.substring(host.lastIndexOf('.') + 1).matches("[0-9]+")
            || path.length() > 128 || (!path.isEmpty() && !PATH.matcher(path).matches())) {
            throw invalidAddress();
        }
        if (fromLink && !path.isEmpty()) {
            secret = decodePathSecret(secret);
        }
        secret = secret.toLowerCase(Locale.ROOT);
        if (!SECRET.matcher(secret).matches()) {
            throw new IllegalArgumentException("Проверьте секрет WEB-прокси и тип ссылки. Поддерживаются секреты WEB из Telegram.");
        }
        return new ProxyInput(host, path, secret);
    }

    private static boolean validLink(URI link) {
        if (link.getUserInfo() != null || link.getPort() != -1 || link.getFragment() != null
            || link.getRawQuery() == null) return false;
        return ("https".equals(link.getScheme()) && "t.me".equals(link.getHost()) && "/webproxy".equals(link.getPath()))
            || ("tg".equals(link.getScheme()) && "webproxy".equals(link.getHost()) && "".equals(link.getPath()));
    }

    private static String decodePathSecret(String secret) {
        byte[] bytes;
        try {
            bytes = Base64.getUrlDecoder().decode(secret);
        } catch (IllegalArgumentException ignored) {
            throw invalidLink();
        }
        if ((bytes.length != 17 && bytes.length != 18) || bytes[0] != 0x70) throw invalidLink();
        StringBuilder hex = new StringBuilder(34);
        for (int i = 1; i < bytes.length; i++) {
            hex.append(Character.forDigit((bytes[i] & 0xff) >>> 4, 16));
            hex.append(Character.forDigit(bytes[i] & 0x0f, 16));
        }
        return hex.toString();
    }

    private static IllegalArgumentException invalidAddress() {
        return new IllegalArgumentException("Нужен домен WEB-прокси, при необходимости с путём, например proxy.example.net/relay.");
    }

    private static IllegalArgumentException invalidLink() {
        return new IllegalArgumentException("Вставьте полную ссылку WEB-прокси из Telegram.");
    }
}
