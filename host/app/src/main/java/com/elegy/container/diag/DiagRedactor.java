package com.elegy.container.diag;

import com.elegy.container.BuildConfig;
import java.util.regex.Pattern;

public final class DiagRedactor {
    private static final String MASK = "[已隐藏]";
    private static final Pattern HEADER = Pattern.compile(
            "(?im)\\b(?:authorization|proxy-authorization|x-diag-token|set-cookie|cookie)[\"']?\\s*[:=][^\\r\\n]*");
    private static final Pattern SECRET = Pattern.compile(
            "(?i)\\b(?:amap\\.web\\.key|_c_\\w*(?:token|nonce|dispatch)\\w*|token|nonce)[\"']?\\s*[:=]\\s*(?:\"[^\"\\r\\n]*\"|'[^'\\r\\n]*'|[^\\s,;&}]+)"
            + "|\\bkey\\s*=\\s*[\"']?[0-9a-f]{32}\\b|\\bbearer\\s+[^\\s,;\"']+");
    private static final Pattern PERSONAL = Pattern.compile(
            "(?<!\\d)(?:\\+?86[- ]?)?1[3-9]\\d{9}(?!\\d)|(?<![\\w.%+~-])[\\w.%+~-]+@[\\w.-]+\\.[a-zA-Z]{2,}");

    // System traces and log lines can include network identifiers, URLs and location samples.
    private static final Pattern NETWORK_ID = Pattern.compile(
            "(?i)(?<![\\w.])(?:[0-9]{1,3}\\.){3}[0-9]{1,3}(?![\\w.])"
            + "|(?<![0-9a-f])(?:[0-9a-f]{2}[:-]){5}[0-9a-f]{2}(?![0-9a-f])");
    private static final Pattern IPV6 = Pattern.compile(
            "(?i)(?<![\\w:])[0-9a-f:]*:[0-9a-f:]+(?:%[\\w.-]+)?(?![\\w:])");
    private static final Pattern PRIVATE_VALUE = Pattern.compile(
            "(?i)\\b(?:password|access[_-]?token|refresh[_-]?token|ssid|bssid|latitude|longitude|lat|lon)"
            + "[\"']?\\s*[:=]\\s*(?:\"[^\"\\r\\n]*\"|'[^'\\r\\n]*'|[^\\s,;&}]+)");
    private static final Pattern URI = Pattern.compile("(?i)\\b(?:https?|content)://[^\\s\\]\"'<>]+");

    static String scrubSystemText(String value) {
        String clean = PRIVATE_VALUE.matcher(scrub(value)).replaceAll(MASK);
        clean = URI.matcher(clean).replaceAll(MASK);
        // Validate the candidates to preserve C++ symbols and threadtime timestamps.
        java.util.regex.Matcher match = IPV6.matcher(clean);
        StringBuffer out = new StringBuffer();
        while (match.find()) {
            String candidate = match.group();
            int zone = candidate.indexOf('%');
            String address = zone < 0 ? candidate : candidate.substring(0, zone);
            if (address.indexOf(':') != address.lastIndexOf(':')
                    && address.length() > 2 && android.net.InetAddresses.isNumericAddress(address))
                match.appendReplacement(out, MASK);
        }
        match.appendTail(out);
        return NETWORK_ID.matcher(out).replaceAll(MASK);
    }

    private DiagRedactor() {}

    public static String scrub(String value) {
        if (value == null) return "";
        for (String secret : new String[]{BuildConfig.DIAG_UPLOAD_TOKEN, BuildConfig.DEFAULT_MAP_WEB_KEY}) {
            if (!secret.isEmpty()) value = value.replace(secret, MASK);
        }
        value = HEADER.matcher(value).replaceAll(MASK);
        value = SECRET.matcher(value).replaceAll(MASK);
        return PERSONAL.matcher(value).replaceAll(MASK);
    }
}
