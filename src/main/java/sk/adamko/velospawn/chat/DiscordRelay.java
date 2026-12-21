package sk.adamko.velospawn.chat;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import org.slf4j.Logger;
import sk.adamko.velospawn.config.PluginConfig.DiscordConfig;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Mirrors network events to a Discord webhook in the EssentialsX Discord style: every message is
 * posted under the player's name (e.g. "[s1] - Steve") with their head as the avatar.
 *
 * <p>Posts go out one at a time, in order (join before the first chat line, and so on). A rate-limited
 * post (HTTP 429) is retried once after the delay Discord asks for.
 */
public final class DiscordRelay {

    /** Posts a JSON body to a URL; completes with the HTTP status and Discord's retry delay, if any. */
    @FunctionalInterface
    public interface Sender {
        CompletableFuture<Response> post(String url, String json);
    }

    public record Response(int status, double retryAfterSeconds) {
    }

    /** Where something happened: the server, its display name and the world label ("" if unknown). */
    public record Place(String server, String display, String world) {
        public static Place of(String server, String display) {
            return new Place(server, display, "");
        }
    }

    /**
     * Who an event is about: the player's name and their skin's texture ID ("" if the profile has none).
     * On an offline-mode network the name says nothing about the skin (SkinsRestorer sets it), so the
     * avatar is built from the texture ID the proxy holds for the player.
     */
    public record Who(String name, String skin) {
        public static Who of(String name) {
            return new Who(name, "");
        }
    }

    private static final Pattern PLACEHOLDER = Pattern.compile("\\{([a-z_]+)}");
    /** Inline markdown, plus [ ] so chat can't post masked links. */
    private static final Pattern MARKDOWN = Pattern.compile("([\\\\*_~`|\\[\\]])");
    /** Block markdown that only counts at the start of a line (headings, quotes, lists). */
    private static final Pattern LINE_START = Pattern.compile("(?m)^(\\s*)([#>-])");
    /** The texture ID at the end of a skin URL such as http://textures.minecraft.net/texture/{id}. */
    private static final Pattern TEXTURE_ID = Pattern.compile("/texture/([0-9a-fA-F]+)");
    private static final Pattern RETRY_AFTER = Pattern.compile("\"retry_after\"\\s*:\\s*([0-9.]+)");

    private final Supplier<DiscordConfig> config;
    private final Logger logger;
    private final Sender sender;
    private CompletableFuture<Void> tail = CompletableFuture.completedFuture(null);

    public DiscordRelay(Supplier<DiscordConfig> config, Logger logger, Sender sender) {
        this.config = config;
        this.logger = logger;
        this.sender = sender;
    }

    public DiscordRelay(Supplier<DiscordConfig> config, Logger logger, HttpClient http) {
        this(config, logger, httpSender(http));
    }

    public void chat(Who player, Place at, String message) {
        Map<String, String> vars = vars(player, at, null);
        vars.put("message", message);
        post(config.get().chat(), vars);
    }

    public void join(Who player, Place at) {
        post(config.get().join(), vars(player, at, null));
    }

    public void switchServer(Who player, Place from, Place to) {
        post(config.get().switchServer(), vars(player, to, from));
    }

    public void leave(Who player, Place at) {
        post(config.get().leave(), vars(player, at, null));
    }

    public void afk(Who player, Place at, boolean afk) {
        DiscordConfig cfg = config.get();
        post(afk ? cfg.afk() : cfg.afkReturn(), vars(player, at, null));
    }

    public void death(Who player, Place at, String message) {
        Map<String, String> vars = vars(player, at, null);
        vars.put("message", message);
        post(config.get().death(), vars);
    }

    public void advancement(Who player, Place at, String advancement) {
        Map<String, String> vars = vars(player, at, null);
        vars.put("advancement", advancement);
        post(config.get().advancement(), vars);
    }

    private static Map<String, String> vars(Who player, Place at, Place from) {
        Map<String, String> m = new java.util.HashMap<>();
        m.put("player", player.name());
        // Falls back to the name, which avatar services look up as a premium account.
        m.put("skin", player.skin().isBlank() ? player.name() : player.skin());
        m.put("server", at.server());
        m.put("display", at.display());
        m.put("short", shortName(at.display()));
        m.put("world", at.world());
        m.put("location", location(at));
        m.put("from", from == null ? "" : from.server());
        m.put("from_display", from == null ? "" : from.display());
        m.put("from_short", from == null ? "" : shortName(from.display()));
        m.put("message", "");
        m.put("advancement", "");
        return m;
    }

    /** "Season 2 - Nether", or just "Season 2" while the world isn't known. */
    static String location(Place at) {
        String s = shortName(at.display());
        return at.world().isBlank() ? s : s + " - " + at.world();
    }

    /** "Season 1 · 2023" → "Season 1": the display name up to the first "·". */
    static String shortName(String display) {
        int dot = display.indexOf('·');
        return dot < 0 ? display.trim() : display.substring(0, dot).trim();
    }

    private void post(String template, Map<String, String> vars) {
        DiscordConfig cfg = config.get();
        if (!cfg.enabled() || template == null || template.isBlank()) {
            return;
        }
        // Names and chat can contain _ or * (Discord markdown); escape them in the message text only.
        Map<String, String> escaped = new java.util.HashMap<>();
        vars.forEach((k, v) -> escaped.put(k, escapeMarkdown(v)));
        String json = payload(fill(template, escaped), fill(cfg.username(), vars), fill(cfg.avatar(), vars)).toString();
        String url = cfg.webhook();
        synchronized (this) {
            tail = tail.thenCompose(v -> send(url, json, true)).exceptionally(t -> null);
        }
    }

    private CompletableFuture<Void> send(String url, String json, boolean mayRetry) {
        CompletableFuture<Response> f;
        try {
            f = sender.post(url, json);
        } catch (RuntimeException e) {
            logger.warn("Discord webhook misconfigured: {}", e.toString());
            return CompletableFuture.completedFuture(null);
        }
        return f.handle((resp, t) -> {
            if (t != null) {
                logger.warn("Discord webhook failed: {}", t.toString());
            } else if (resp.status() == 429 && mayRetry) {
                long ms = (long) Math.ceil(Math.max(0.5, resp.retryAfterSeconds()) * 1000);
                return CompletableFuture.supplyAsync(() -> null,
                                CompletableFuture.delayedExecutor(ms, TimeUnit.MILLISECONDS))
                        .thenCompose(v -> send(url, json, false));
            } else if (resp.status() >= 300) {
                logger.warn("Discord webhook returned HTTP {}", resp.status());
            }
            return CompletableFuture.<Void>completedFuture(null);
        }).thenCompose(x -> x);
    }

    static JsonObject payload(String content, String username, String avatar) {
        JsonObject body = new JsonObject();
        body.addProperty("content", truncate(content, 2000));
        if (!username.isBlank()) {
            // Discord allows 1–80 characters and refuses names containing "discord".
            body.addProperty("username", truncate(username.replaceAll("(?i)discord", "d1scord"), 80));
        }
        if (!avatar.isBlank()) {
            body.addProperty("avatar_url", avatar);
        }
        JsonObject mentions = new JsonObject();
        mentions.add("parse", new JsonArray()); // nobody can @everyone from Minecraft
        body.add("allowed_mentions", mentions);
        return body;
    }

    /**
     * The skin's texture ID from a game profile's "textures" property (Base64 JSON with
     * textures.SKIN.url), or "" when there is no skin or the value can't be read.
     */
    public static String textureId(String texturesProperty) {
        if (texturesProperty == null || texturesProperty.isBlank()) {
            return "";
        }
        try {
            String json = new String(java.util.Base64.getDecoder().decode(texturesProperty.trim()),
                    java.nio.charset.StandardCharsets.UTF_8);
            JsonObject skin = com.google.gson.JsonParser.parseString(json).getAsJsonObject()
                    .getAsJsonObject("textures").getAsJsonObject("SKIN");
            Matcher m = TEXTURE_ID.matcher(skin.get("url").getAsString());
            return m.find() ? m.group(1).toLowerCase(java.util.Locale.ROOT) : "";
        } catch (RuntimeException e) {
            return "";
        }
    }

    static String fill(String template, Map<String, String> vars) {
        Matcher m = PLACEHOLDER.matcher(template);
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            String value = vars.get(m.group(1));
            m.appendReplacement(sb, Matcher.quoteReplacement(value != null ? value : m.group()));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    static String escapeMarkdown(String s) {
        String inline = MARKDOWN.matcher(s).replaceAll("\\\\$1");
        return LINE_START.matcher(inline).replaceAll("$1\\\\$2");
    }

    private static String truncate(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max - 1) + "…";
    }

    private static Sender httpSender(HttpClient http) {
        return (url, json) -> {
            HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(10))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(json))
                    .build();
            return http.sendAsync(req, HttpResponse.BodyHandlers.ofString()).thenApply(r -> {
                double retry = 0;
                if (r.statusCode() == 429) {
                    Matcher m = RETRY_AFTER.matcher(r.body());
                    if (m.find()) {
                        retry = Double.parseDouble(m.group(1));
                    }
                }
                return new Response(r.statusCode(), retry);
            });
        };
    }
}
