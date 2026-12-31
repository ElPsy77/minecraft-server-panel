package ru.block.panel;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class PanelProtocolTest {

    @Test
    void rejectsBlankOrWrongAuthHeader() {
        assertFalse(PanelProtocol.isAuthorizedHeader("Bearer ", ""));
        assertFalse(PanelProtocol.isAuthorizedHeader("Bearer anything", null));
        assertFalse(PanelProtocol.isAuthorizedHeader("Bearer wrong", "secret-token"));
        assertFalse(PanelProtocol.isAuthorizedHeader("Basic secret-token", "secret-token"));
        assertFalse(PanelProtocol.isAuthorizedHeader(null, "secret-token"));
        assertTrue(PanelProtocol.isAuthorizedHeader("Bearer secret-token", "secret-token"));
    }

    @Test
    void resolvesTokenFromEnvBeforeConfig() {
        assertEquals("env-tok", PanelProtocol.resolveToken("env-tok", "cfg-tok"));
        assertEquals("cfg-tok", PanelProtocol.resolveToken("   ", "cfg-tok"));
        assertEquals("", PanelProtocol.resolveToken(null, "  "));
    }

    @Test
    void readsBoundedBodyAndRejectsOversizedPayloads() throws Exception {
        byte[] valid = "{\"name\":\"Alex\"}".getBytes(StandardCharsets.UTF_8);
        assertEquals("{\"name\":\"Alex\"}", PanelProtocol.readBoundedBody(new ByteArrayInputStream(valid), valid.length, 65536));

        assertThrows(PanelProtocol.PayloadTooLargeException.class,
                () -> PanelProtocol.readBoundedBody(new ByteArrayInputStream(valid), 65537L, 65536));

        byte[] tooBig = new byte[65537];
        assertThrows(PanelProtocol.PayloadTooLargeException.class,
                () -> PanelProtocol.readBoundedBody(new ByteArrayInputStream(tooBig), -1L, 65536));
    }

    @Test
    void validatesJavaAndBedrockFloodgateNames() {
        assertTrue(PanelProtocol.isValidPlayerName("AlexCraft"));
        assertTrue(PanelProtocol.isValidPlayerName("Player_1"));
        assertTrue(PanelProtocol.isValidPlayerName(".AlexPhone"));
        assertTrue(PanelProtocol.isValidPlayerName(".Steve_12"));

        assertFalse(PanelProtocol.isValidPlayerName("..bad"));
        assertFalse(PanelProtocol.isValidPlayerName("<script>"));
        assertFalse(PanelProtocol.isValidPlayerName("ab"));
        assertFalse(PanelProtocol.isValidPlayerName(".ab"));
        assertFalse(PanelProtocol.isValidPlayerName("a_very_long_player_name"));
        assertFalse(PanelProtocol.isValidPlayerName(".a_very_long_player_name"));
        assertFalse(PanelProtocol.isValidPlayerName(null));
    }

    @Test
    void detectsBedrockPlayersByPrefixOrFloodgateUuid() {
        UUID floodgateId = UUID.fromString("00000000-0000-0000-0009-01f012345678");
        UUID javaId = UUID.fromString("550e8400-e29b-41d4-a716-446655440000");

        assertTrue(PanelProtocol.isBedrockPlayer(".AlexPhone", javaId));
        assertTrue(PanelProtocol.isBedrockPlayer("PhoneAlias", floodgateId));
        assertFalse(PanelProtocol.isBedrockPlayer("AlexCraft", javaId));
    }

    @Test
    void escapesJsonAndExtractsFieldsSafely() {
        assertEquals("a\\\"b\\\\c\\n\\r\\u0007", PanelProtocol.escapeJson("a\"b\\c\n\r\u0007"));

        String json = "{\"name\":\".AlexPhone\",\"role\":\"Администратор\",\"delaySeconds\":300,\"enabled\":true,\"note\":\"hi \\\"friend\\\"\"}";
        assertEquals(".AlexPhone", PanelProtocol.extractStringField(json, "name"));
        assertEquals("Администратор", PanelProtocol.extractStringField(json, "role"));
        assertEquals("hi \"friend\"", PanelProtocol.extractStringField(json, "note"));
        assertEquals(300, PanelProtocol.extractIntField(json, "delaySeconds"));
        assertEquals(-1, PanelProtocol.extractIntField(json, "missing"));
        assertTrue(PanelProtocol.extractBoolField(json, "enabled"));
        assertFalse(PanelProtocol.extractBoolField(json, "missing"));
    }

    @Test
    void updatesServerPropertiesChunksAtomicallyPreservingOtherKeys(@TempDir Path tempDir) throws IOException {
        Path propsFile = tempDir.resolve("server.properties");
        Files.writeString(propsFile, "level-name=custom_spawn\nview-distance=10\nsimulation-distance=10\nmotd=Hello\n", StandardCharsets.UTF_8);

        PanelProtocol.updateServerPropertiesChunks(propsFile, 8, 6);

        Properties loaded = new Properties();
        try (var in = Files.newInputStream(propsFile)) {
            loaded.load(in);
        }
        assertEquals("custom_spawn", loaded.getProperty("level-name"));
        assertEquals("8", loaded.getProperty("view-distance"));
        assertEquals("6", loaded.getProperty("simulation-distance"));
        assertEquals("Hello", loaded.getProperty("motd"));
        assertFalse(Files.exists(tempDir.resolve("server.properties.panel-tmp")));
    }

    @Test
    void buildsDotFreePendingStorageKeysForBedrockAndJavaPlayers() {
        assertEquals("pending-alexcraft", PanelProtocol.pendingStorageKey("AlexCraft"));
        assertEquals("pending-bedrock-alexphone", PanelProtocol.pendingStorageKey(".AlexPhone"));
        assertFalse(PanelProtocol.pendingStorageKey(".AlexPhone").contains("."));
    }

    @Test
    void parsesSharedPlayerKeysUsingLastDotAndRestoresBooleanKeepInventory() {
        String[] normal = PanelProtocol.parseSharedPlayerKey("player.550e8400-e29b-41d4-a716-446655440000.keepInventory");
        assertArrayEquals(new String[]{"550e8400-e29b-41d4-a716-446655440000", "keepInventory"}, normal);

        String[] legacyBedrock = PanelProtocol.parseSharedPlayerKey("player.pending-.alexphone.role");
        assertArrayEquals(new String[]{"pending-.alexphone", "role"}, legacyBedrock);

        assertNull(PanelProtocol.parseSharedPlayerKey("other.key"));
        assertEquals(Boolean.TRUE, PanelProtocol.parseSharedFieldValue("keepInventory", "true"));
        assertEquals(Boolean.FALSE, PanelProtocol.parseSharedFieldValue("keepInventory", "false"));
        assertEquals("Администратор", PanelProtocol.parseSharedFieldValue("role", "Администратор"));
    }

    @Test
    void detectsExplicitBooleanFieldsAndBuildsSafeWhitelistCommands() {
        assertTrue(PanelProtocol.hasBoolField("{\"enabled\":true}", "enabled"));
        assertTrue(PanelProtocol.hasBoolField("{\"enabled\": false}", "enabled"));
        assertFalse(PanelProtocol.hasBoolField("{\"enabled\":\"true\"}", "enabled"));
        assertFalse(PanelProtocol.hasBoolField("{}", "enabled"));

        assertEquals("whitelist add AlexCraft", PanelProtocol.whitelistCommand("AlexCraft", true, true));
        assertEquals("whitelist remove AlexCraft", PanelProtocol.whitelistCommand("AlexCraft", false, false));
        assertEquals("fwhitelist add LaudableGoat202", PanelProtocol.whitelistCommand(".LaudableGoat202", true, true));
        assertEquals("fwhitelist remove LaudableGoat202", PanelProtocol.whitelistCommand(".LaudableGoat202", false, true));
        assertNull(PanelProtocol.whitelistCommand(".LaudableGoat202", true, false));
        assertNull(PanelProtocol.whitelistCommand("bad name", true, true));
        assertNull(PanelProtocol.whitelistCommand("..bad", true, true));
    }

    @Test
    void updatesServerPropertiesWhitelistAtomicallyPreservingOtherKeys(@TempDir Path tempDir) throws IOException {
        Path propsFile = tempDir.resolve("server.properties");
        Files.writeString(propsFile, "level-name=world\nwhite-list=false\nenforce-whitelist=false\nview-distance=8\n", StandardCharsets.UTF_8);

        PanelProtocol.updateServerPropertiesWhitelist(propsFile, true);

        Properties loaded = new Properties();
        try (var in = Files.newInputStream(propsFile)) {
            loaded.load(in);
        }
        assertEquals("world", loaded.getProperty("level-name"));
        assertEquals("8", loaded.getProperty("view-distance"));
        assertEquals("true", loaded.getProperty("white-list"));
        assertEquals("true", loaded.getProperty("enforce-whitelist"));
        assertFalse(Files.exists(tempDir.resolve("server.properties.panel-tmp")));
    }
}

