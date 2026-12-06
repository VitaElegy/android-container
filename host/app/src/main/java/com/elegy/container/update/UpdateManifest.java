package com.elegy.container.update;

import android.util.JsonReader;
import android.util.JsonToken;

import java.io.IOException;
import java.io.StringReader;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URL;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Validated release metadata. An absent digest is represented by null. */
public final class UpdateManifest {
    public final int versionCode;
    public final String versionName;
    public final URL apkUrl;
    public final String sha256;
    public final long sizeBytes;
    public final String changelog;
    public final boolean forceUpdate;
    final boolean inferredCode;

    private UpdateManifest(int code, String name, URL url, String hash, String notes,
                           boolean forced, boolean inferred, long size) {
        versionCode = code;
        versionName = name;
        apkUrl = url;
        sha256 = hash;
        changelog = notes;
        forceUpdate = forced;
        inferredCode = inferred;
        sizeBytes = size;
    }

    static URL httpUrl(String text) throws IOException {
        try {
            URI uri = new URI(text);
            String scheme = uri.getScheme();
            if ((!"https".equalsIgnoreCase(scheme) && !"http".equalsIgnoreCase(scheme))
                    || uri.getHost() == null || uri.getRawUserInfo() != null
                    || uri.getRawFragment() != null || uri.getPort() == 0 || uri.getPort() > 65535) {
                throw new IOException("需要有效的 HTTP 或 HTTPS 地址");
            }
            return uri.toURL();
        } catch (URISyntaxException e) {
            throw new IOException("更新地址格式无效");
        }
    }

    private static int positiveCode(String value) throws IOException {
        if (value != null && value.matches("[1-9][0-9]{0,9}")) {
            try {
                return Integer.parseInt(value);
            } catch (NumberFormatException ignored) {
                // Outside the Android versionCode range.
            }
        }
        throw new IOException("versionCode 必须是正整数");
    }

    private static final Pattern VERSION =
            Pattern.compile("v?(0|[1-9][0-9]{0,3})\\.(0|[1-9][0-9]{0,2})\\.(0|[1-9][0-9]{0,2})");

    static int semanticCode(String name) throws IOException {
        Matcher m = VERSION.matcher(name);
        if (!m.matches()) throw new IOException("请在发布说明中指定 versionCode");
        long code = Long.parseLong(m.group(1)) * 1_000_000 + Integer.parseInt(m.group(2)) * 1000
                + Integer.parseInt(m.group(3));
        if (code > Integer.MAX_VALUE) throw new IOException("版本标签超出范围");
        return (int) code;
    }

    private static String digest(String value) throws IOException {
        if (value == null) return null;
        if (!value.matches("[a-fA-F0-9]{64}")) throw new IOException("SHA-256 格式无效");
        return value.toLowerCase(Locale.ROOT);
    }

    private static String releaseField(String body, String key) throws IOException {
        Matcher lines = Pattern.compile("(?im)^\\h*" + key + "\\h*:\\h*([^\\r\\n]*)$").matcher(body);
        if (!lines.find()) return null;
        String value = lines.group(1).trim();
        if (lines.find()) throw new IOException("发布说明包含重复的 " + key);
        return value;
    }

    private static String string(JsonReader in) throws IOException {
        if (in.peek() != JsonToken.STRING) throw new IOException("清单字段需要字符串");
        return in.nextString();
    }

    private static long size(JsonReader in) throws IOException {
        if (in.peek() != JsonToken.NUMBER) throw new IOException("sizeBytes 类型无效");
        long bytes = Long.parseLong(in.nextString());
        if (bytes <= 0) throw new IOException("文件大小必须是正整数");
        return bytes;
    }

    private static String field(JsonReader in, Set<String> seen) throws IOException {
        String key = in.nextName();
        if (!seen.add(key)) throw new IOException("清单包含重复字段");
        return key;
    }

    private static final class Asset {
        String name;
        String url;
        String digest;
        long size = -1;
    }

    private static Asset firstApk(JsonReader in) throws IOException {
        in.beginArray();
        Asset first = null;
        while (in.hasNext()) {
            if (first != null) {
                in.skipValue();
                continue;
            }
            Asset asset = new Asset();
            in.beginObject();
            Set<String> seen = new HashSet<>();
            while (in.hasNext()) {
                switch (field(in, seen)) {
                    case "name" -> asset.name = string(in);
                    case "browser_download_url" -> asset.url = string(in);
                    case "size" -> asset.size = size(in);
                    case "digest" -> {
                        if (in.peek() == JsonToken.NULL) in.nextNull();
                        else asset.digest = string(in);
                    }
                    default -> in.skipValue();
                }
            }
            in.endObject();
            String filename = asset.name;
            if (filename == null && asset.url != null) filename = httpUrl(asset.url).getPath();
            if (filename != null && filename.toLowerCase(Locale.ROOT).endsWith(".apk")) {
                first = asset;
            }
        }
        in.endArray();
        return first;
    }

    // Android JsonReader checks structure, but even its strict mode accepts uppercase
    // literals, unknown string escapes and literal control characters inside strings.
    private static final Pattern JSON_TOKEN = Pattern.compile(
            "[{}\\[\\],: \\t\\r\\n]++|\"|(?:true|false|null|-?(?:0|[1-9][0-9]*)(?:\\.[0-9]+)?"
                    + "(?:[eE][+-]?[0-9]+)?)(?=[,}\\] \\t\\r\\n]|$)");
    private static final Pattern STRING_TOKEN = Pattern.compile(
            "[^\"\\\\\\x00-\\x1f]++|\\\\(?:[\"\\\\/bfnrt]|u[0-9a-fA-F]{4})|\"");

    private static void validateTokens(String json) throws IOException {
        Matcher outside = JSON_TOKEN.matcher(json);
        Matcher inside = STRING_TOKEN.matcher(json);
        boolean quoted = false;
        for (int pos = 0; pos < json.length();) {
            Matcher token = (quoted ? inside : outside).region(pos, json.length());
            if (!token.lookingAt()) throw new IOException("清单 JSON 字符无效");
            if (json.charAt(pos) == '"') quoted = !quoted;
            pos = token.end();
        }
        if (quoted) throw new IOException("清单字符串未闭合");
    }

    public static UpdateManifest parse(String json) throws IOException {
        validateTokens(json);
        JsonReader in = new JsonReader(new StringReader(json));
        int code = 0;
        String name = null, url = null, hash = null, notes = "", tag = null, body = "";
        long size = -1;
        boolean forced = false;
        Asset asset = null;
        Set<String> seen = new HashSet<>();
        try {
            in.beginObject();
            while (in.hasNext()) {
                switch (field(in, seen)) {
                    case "versionCode" -> {
                        if (in.peek() != JsonToken.NUMBER) throw new IOException("versionCode 类型无效");
                        code = positiveCode(in.nextString());
                    }
                    case "versionName" -> name = string(in);
                    case "sizeBytes" -> size = size(in);
                    case "apkUrl" -> url = string(in);
                    case "sha256" -> hash = digest(string(in));
                    case "changelog" -> notes = string(in);
                    case "forceUpdate" -> forced = in.nextBoolean();
                    case "tag_name" -> tag = string(in);
                    case "body" -> {
                        if (in.peek() == JsonToken.NULL) in.nextNull();
                        else body = string(in);
                    }
                    case "assets" -> asset = firstApk(in);
                    default -> in.skipValue();
                }
            }
            in.endObject();
            if (in.peek() != JsonToken.END_DOCUMENT) throw new IOException("清单末尾包含多余数据");
        } catch (IllegalStateException | NumberFormatException e) {
            throw new IOException("清单 JSON 类型无效", e);
        }
        if (tag == null || name != null || url != null || code != 0) {
            if (code == 0 || name == null || name.trim().isEmpty() || url == null) {
                throw new IOException("缺少 versionCode、versionName 或 apkUrl");
            }
            return new UpdateManifest(code, name, UpdateHttp.pinnedUrl(url), hash, notes, forced, false, size);
        }

        if (tag.trim().isEmpty() || asset == null || asset.url == null) {
            throw new IOException("Release 缺少标签或 APK 附件");
        }
        String explicit = releaseField(body, "versionCode");
        String version = tag.startsWith("v") ? tag.substring(1) : tag;
        boolean inferred = explicit == null && !version.matches("[0-9]+");
        code = inferred ? semanticCode(tag) : positiveCode(explicit == null ? version : explicit);
        hash = digest(releaseField(body, "sha256"));
        if (asset.digest != null && asset.digest.startsWith("sha256:")) {
            String assetHash = digest(asset.digest.substring(7));
            if (hash != null && !hash.equals(assetHash)) throw new IOException("Release 中的 SHA-256 不一致");
            hash = assetHash;
        }
        return new UpdateManifest(code, version, UpdateHttp.pinnedUrl(asset.url), hash, body, false, inferred, asset.size);
    }
}
