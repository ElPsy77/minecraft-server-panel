package ru.block.panel;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.Properties;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class PanelProtocol {
    public static final int MAX_REQUEST_BYTES = 65536;
    private static final Pattern VALID_NAME = Pattern.compile("\\.?[A-Za-z0-9_]{3,16}");
    private static final String FLOODGATE_PREFIX = "00000000-0000-0000-";

    private PanelProtocol() {}

    public static final class PayloadTooLargeException extends IOException {
        public PayloadTooLargeException(String message) {
            super(message);
        }
    }

    public static String resolveToken(String envToken, String configToken) {
        if (envToken != null && !envToken.isBlank()) {
            return envToken.trim();
        }
        if (configToken != null && !configToken.isBlank()) {
            return configToken.trim();
        }
        return "";
    }

    public static boolean isAuthorizedHeader(String authHeader, String expectedToken) {
        if (authHeader == null || expectedToken == null || expectedToken.isBlank()) {
            return false;
        }
        byte[] actual = authHeader.getBytes(StandardCharsets.UTF_8);
        byte[] expected = ("Bearer " + expectedToken).getBytes(StandardCharsets.UTF_8);
        return MessageDigest.isEqual(actual, expected);
    }

    public static String readBoundedBody(InputStream in, long contentLength, int maxBytes) throws IOException {
        if (contentLength > maxBytes) {
            throw new PayloadTooLargeException("Request exceeds " + maxBytes + " bytes");
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[4096];
        int total = 0;
        int read;
        while ((read = in.read(buffer)) != -1) {
            total += read;
            if (total > maxBytes) {
                throw new PayloadTooLargeException("Request exceeds " + maxBytes + " bytes");
            }
            out.write(buffer, 0, read);
        }
        return out.toString(StandardCharsets.UTF_8);
    }

    public static boolean isValidPlayerName(String name) {
        return name != null && VALID_NAME.matcher(name).matches();
    }

    public static boolean isBedrockPlayer(String name, UUID uuid) {
        if (name != null && name.startsWith(".")) {
            return true;
        }
        return uuid != null && uuid.toString().startsWith(FLOODGATE_PREFIX);
    }

    public static String pendingStorageKey(String name) {
        String lower = name == null ? "" : name.toLowerCase(java.util.Locale.ROOT);
        if (lower.startsWith(".")) {
            return "pending-bedrock-" + lower.substring(1);
        }
        return "pending-" + lower;
    }

    public static String[] parseSharedPlayerKey(String propertyKey) {
        if (propertyKey == null || !propertyKey.startsWith("player.")) {
            return null;
        }
        String rest = propertyKey.substring("player.".length());
        int lastDot = rest.lastIndexOf('.');
        if (lastDot <= 0 || lastDot >= rest.length() - 1) {
            return null;
        }
        return new String[]{rest.substring(0, lastDot), rest.substring(lastDot + 1)};
    }

    public static Object parseSharedFieldValue(String field, String rawValue) {
        if ("keepInventory".equals(field)) {
            return Boolean.parseBoolean(rawValue);
        }
        return rawValue;
    }

    public static String escapeJson(String value) {
        if (value == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '\\' -> sb.append("\\\\");
                case '"' -> sb.append("\\\"");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                case '\b' -> sb.append("\\b");
                case '\f' -> sb.append("\\f");
                default -> {
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        return sb.toString();
    }

    public static String extractStringField(String body, String key) {
        if (body == null || key == null) {
            return "";
        }
        Matcher m = Pattern.compile("\"" + Pattern.quote(key) + "\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])*)\"").matcher(body);
        if (!m.find()) {
            return "";
        }
        String raw = m.group(1);
        StringBuilder out = new StringBuilder(raw.length());
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c == '\\' && i + 1 < raw.length()) {
                char next = raw.charAt(++i);
                switch (next) {
                    case '"' -> out.append('"');
                    case '\\' -> out.append('\\');
                    case '/' -> out.append('/');
                    case 'n' -> out.append('\n');
                    case 'r' -> out.append('\r');
                    case 't' -> out.append('\t');
                    case 'b' -> out.append('\b');
                    case 'f' -> out.append('\f');
                    case 'u' -> {
                        if (i + 4 < raw.length()) {
                            String hex = raw.substring(i + 1, i + 5);
                            try {
                                out.append((char) Integer.parseInt(hex, 16));
                                i += 4;
                            } catch (NumberFormatException ignored) {
                                out.append("\\u").append(hex);
                                i += 4;
                            }
                        } else {
                            out.append("\\u");
                        }
                    }
                    default -> out.append(next);
                }
            } else {
                out.append(c);
            }
        }
        return out.toString();
    }

    public static int extractIntField(String body, String key) {
        if (body == null || key == null) {
            return -1;
        }
        Matcher m = Pattern.compile("\"" + Pattern.quote(key) + "\"\\s*:\\s*(-?\\d+)").matcher(body);
        if (!m.find()) {
            return -1;
        }
        try {
            return Integer.parseInt(m.group(1));
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    public static boolean extractBoolField(String body, String key) {
        if (body == null || key == null) {
            return false;
        }
        Matcher m = Pattern.compile("\"" + Pattern.quote(key) + "\"\\s*:\\s*(true|false)", Pattern.CASE_INSENSITIVE).matcher(body);
        return m.find() && Boolean.parseBoolean(m.group(1));
    }

    public static boolean hasBoolField(String body, String key) {
        if (body == null || key == null) {
            return false;
        }
        Matcher m = Pattern.compile("\"" + Pattern.quote(key) + "\"\\s*:\\s*(true|false)(?=[\\s,}\\]])", Pattern.CASE_INSENSITIVE).matcher(body);
        return m.find();
    }

    public static String whitelistCommand(String name, boolean add, boolean floodgateEnabled) {
        if (!isValidPlayerName(name)) {
            return null;
        }
        if (name.startsWith(".")) {
            if (!floodgateEnabled) {
                return null;
            }
            return (add ? "fwhitelist add " : "fwhitelist remove ") + name.substring(1);
        }
        return (add ? "whitelist add " : "whitelist remove ") + name;
    }

    public static void updateServerProperties(Path serverPropertiesPath, java.util.Map<String, String> updates) throws IOException {
        Properties props = new Properties();
        if (Files.isRegularFile(serverPropertiesPath)) {
            try (InputStream in = Files.newInputStream(serverPropertiesPath)) {
                props.load(in);
            }
        }
        for (var entry : updates.entrySet()) {
            props.setProperty(entry.getKey(), entry.getValue());
        }
        Path temp = serverPropertiesPath.resolveSibling(serverPropertiesPath.getFileName().toString() + ".panel-tmp");
        try (OutputStream out = Files.newOutputStream(temp)) {
            props.store(out, "Minecraft server properties");
        }
        try {
            Files.move(temp, serverPropertiesPath, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(temp, serverPropertiesPath, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    public static void updateServerPropertiesChunks(Path serverPropertiesPath, int viewDistance, int simulationDistance) throws IOException {
        updateServerProperties(serverPropertiesPath, java.util.Map.of(
                "view-distance", Integer.toString(viewDistance),
                "simulation-distance", Integer.toString(simulationDistance)
        ));
    }

    public static void updateServerPropertiesWhitelist(Path serverPropertiesPath, boolean enabled) throws IOException {
        String val = Boolean.toString(enabled);
        updateServerProperties(serverPropertiesPath, java.util.Map.of(
                "white-list", val,
                "enforce-whitelist", val
        ));
    }
}

