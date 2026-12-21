package sk.adamko.velospawn.chat;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;
import org.slf4j.helpers.NOPLogger;
import sk.adamko.velospawn.chat.DiscordRelay.Who;
import sk.adamko.velospawn.config.PluginConfig.DiscordConfig;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DiscordRelayTest {

    private static final DiscordConfig CFG = new DiscordConfig("https://discord.test/hook",
            "[{server}] - {player}", "https://mc-heads.net/avatar/{player}/128",
            "{message}", "➡️ {player} has joined!", "🔀 {player} moved to {display}", "⬅️ {player} has left!",
            "", "", "", "🚶 {player} is now AFK!", "⌨️ {player} is no longer AFK!", "💀 {message}",
            "🥇 {player} has completed the advancement **{advancement}**!", java.util.Map.of());
    private static final DiscordRelay.Place S1 = DiscordRelay.Place.of("s1", "Season 1");

    @Test
    void escapesMarkdownButKeepsLinks() {
        assertEquals("cool\\_guy", DiscordRelay.escapeMarkdown("cool_guy"));
        assertEquals("\\*\\*bold\\*\\* \\~\\~x\\~\\~ \\`code\\` \\|\\|spoiler\\|\\|",
                DiscordRelay.escapeMarkdown("**bold** ~~x~~ `code` ||spoiler||"));
        assertEquals("\\[free nitro\\](https://evil.example)",
                DiscordRelay.escapeMarkdown("[free nitro](https://evil.example)"), "no masked links");
        assertEquals("\\# big > quote", DiscordRelay.escapeMarkdown("# big > quote"),
                "heading escaped; > mid-line is harmless");
        assertEquals("see https://example.com/a-b?x=1", DiscordRelay.escapeMarkdown("see https://example.com/a-b?x=1"));
        assertEquals("1 - 2", DiscordRelay.escapeMarkdown("1 - 2"));
    }

    @Test
    void locationAddsTheWorldWhenKnown() {
        assertEquals("Season 2 - Nether", DiscordRelay.location(new DiscordRelay.Place("s2", "Season 2 · 2024–2026", "Nether")));
        assertEquals("Season 2", DiscordRelay.location(new DiscordRelay.Place("s2", "Season 2 · 2024–2026", "")));
    }

    @Test
    void worldLabelsByFolderNameThenKind() {
        var d = new DiscordConfig("", "", "", "", "", "", "", "", "", "", "", "", "", "",
                java.util.Map.of("normal", "World", "nether", "Nether", "the_end", "End", "resource", "Mining world"));
        assertEquals("World", d.worldLabel("world", "NORMAL"));
        assertEquals("Nether", d.worldLabel("world_nether", "NETHER"));
        assertEquals("End", d.worldLabel("world_the_end", "THE_END"));
        assertEquals("Mining world", d.worldLabel("resource", "NORMAL"), "a folder name wins over the kind");
        assertEquals("creative_plots", d.worldLabel("creative_plots", "CUSTOM"), "unknown: folder name");
        assertEquals("", d.worldLabel("", "NORMAL"));
    }

    @Test
    void shortNameIsTheDisplayNameBeforeTheDot() {
        assertEquals("Season 1", DiscordRelay.shortName("Season 1 · 2019–2023"));
        assertEquals("Season 2", DiscordRelay.shortName("Season 2 · 2024–2026"));
        assertEquals("waiting", DiscordRelay.shortName("waiting"));
    }

    @Test
    void fillsPlaceholdersAndLeavesUnknownOnes() {
        assertEquals("[s1] - Ann {nope}", DiscordRelay.fill("[{server}] - {player} {nope}",
                Map.of("server", "s1", "player", "Ann")));
        assertEquals("$1 \\ ok", DiscordRelay.fill("{message}", Map.of("message", "$1 \\ ok")));
    }

    @Test
    void payloadRespectsDiscordLimits() {
        JsonObject body = DiscordRelay.payload("x".repeat(2100), "[s1] - Discord" + "y".repeat(100), "");
        assertEquals(2000, body.get("content").getAsString().length());
        assertEquals(80, body.get("username").getAsString().length());
        assertFalse(body.get("username").getAsString().toLowerCase().contains("discord"),
                "Discord rejects webhook names containing 'discord'");
        assertFalse(body.has("avatar_url"));
    }

    @Test
    void postsInOrderEvenWhenTheFirstIsSlow() {
        List<String> sent = new ArrayList<>();
        CompletableFuture<DiscordRelay.Response> slow = new CompletableFuture<>();
        DiscordRelay relay = new DiscordRelay(() -> CFG, NOPLogger.NOP_LOGGER, (url, json) -> {
            sent.add(JsonParser.parseString(json).getAsJsonObject().get("content").getAsString());
            return sent.size() == 1 ? slow : CompletableFuture.completedFuture(new DiscordRelay.Response(204, 0));
        });
        relay.join(Who.of("Ann"), S1);
        relay.chat(Who.of("Ann"), S1, "first!");
        assertEquals(List.of("➡️ Ann has joined!"), sent, "second waits for the first");
        slow.complete(new DiscordRelay.Response(204, 0));
        assertEquals(List.of("➡️ Ann has joined!", "first!"), sent);
    }

    @Test
    void retriesOnceWhenRateLimited() throws Exception {
        List<String> sent = new java.util.concurrent.CopyOnWriteArrayList<>();
        DiscordRelay relay = new DiscordRelay(() -> CFG, NOPLogger.NOP_LOGGER, (url, json) -> {
            sent.add(json);
            return CompletableFuture.completedFuture(new DiscordRelay.Response(429, 0.05));
        });
        relay.join(Who.of("Ann"), S1);
        long deadline = System.currentTimeMillis() + 3000;
        while (sent.size() < 2 && System.currentTimeMillis() < deadline) {
            Thread.onSpinWait();
        }
        Thread.sleep(700); // a third attempt would have happened by now
        assertEquals(2, sent.size(), "one retry, then give up");
    }

    @Test
    void failuresDoNotBlockLaterPosts() {
        List<String> sent = new ArrayList<>();
        DiscordRelay relay = new DiscordRelay(() -> CFG, NOPLogger.NOP_LOGGER, (url, json) -> {
            sent.add(json);
            return sent.size() == 1
                    ? CompletableFuture.failedFuture(new java.io.IOException("down"))
                    : CompletableFuture.completedFuture(new DiscordRelay.Response(204, 0));
        });
        relay.join(Who.of("Ann"), S1);
        relay.leave(Who.of("Ann"), S1);
        assertEquals(2, sent.size());
        assertTrue(sent.get(1).contains("has left"));
    }

    @Test
    void readsTheTextureIdFromTheTexturesProperty() {
        String json = "{\"timestamp\":1,\"profileName\":\"DEVje\",\"textures\":{\"SKIN\":{\"url\":"
                + "\"http://textures.minecraft.net/texture/3B60A1F6D562F52AAEBBF1434F1DE147933A3AFFE0E764FA49EA057536623CD3\"}}}";
        String prop = java.util.Base64.getEncoder().encodeToString(json.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        assertEquals("3b60a1f6d562f52aaebbf1434f1de147933a3affe0e764fa49ea057536623cd3", DiscordRelay.textureId(prop));
        assertEquals("", DiscordRelay.textureId(""));
        assertEquals("", DiscordRelay.textureId("not base64!"));
        String noSkin = java.util.Base64.getEncoder().encodeToString("{\"textures\":{}}".getBytes());
        assertEquals("", DiscordRelay.textureId(noSkin));
    }

    @Test
    void avatarUsesTheSkinAndFallsBackToTheName() {
        List<JsonObject> sent = new ArrayList<>();
        DiscordConfig cfg = new DiscordConfig(CFG.webhook(), CFG.username(), "https://mc-heads.net/avatar/{skin}/128",
                CFG.chat(), CFG.join(), CFG.switchServer(), CFG.leave(), CFG.botToken(), CFG.channelId(), CFG.toMinecraft(),
                CFG.afk(), CFG.afkReturn(), CFG.death(), CFG.advancement(), CFG.worlds());
        DiscordRelay relay = new DiscordRelay(() -> cfg, NOPLogger.NOP_LOGGER, (url, json) -> {
            sent.add(JsonParser.parseString(json).getAsJsonObject());
            return CompletableFuture.completedFuture(new DiscordRelay.Response(204, 0));
        });
        relay.join(new Who("Ann", "abc123"), S1);
        relay.join(Who.of("Bob"), S1);
        assertEquals("https://mc-heads.net/avatar/abc123/128", sent.get(0).get("avatar_url").getAsString());
        assertEquals("https://mc-heads.net/avatar/Bob/128", sent.get(1).get("avatar_url").getAsString());
    }
}
