package portal;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import forge.deck.Deck;
import forge.deck.DeckgenUtil;
import forge.game.GameFormat;
import forge.gui.GuiBase;
import forge.item.PaperCard;
import forge.model.FModel;
import io.javalin.Javalin;
import io.javalin.http.staticfiles.Location;
import io.javalin.websocket.WsContext;

import java.io.File;
import java.nio.file.Files;
import java.util.*;
import java.util.function.Predicate;

public final class PortalServer {
    private static final ObjectMapper JSON = new ObjectMapper();

    private final Decks decks;
    private final Coach coach = new Coach();
    private final ImageCache images;
    private final MetaDecks meta;
    private final Learning learning;
    private final File dataDir;
    private final Stats stats;
    private final File gamesDir;
    private volatile GameSession session;
    private final Set<WsContext> sockets = Collections.synchronizedSet(new HashSet<>());

    PortalServer(File dataDir, File forgeGuiDir) throws Exception {
        this.dataDir = dataDir;
        decks = new Decks(new File(dataDir, "decks"));
        gamesDir = new File(dataDir, "games");
        gamesDir.mkdirs();
        images = new ImageCache(new File(dataDir, "images"));
        meta = new MetaDecks(new File(dataDir, "meta"), forgeGuiDir, decks);
        learning = new Learning(dataDir, forgeGuiDir);
        learning.installProfiles();
        stats = new Stats(gamesDir);
    }

    public static void main(String[] args) throws Exception {
        String forgeDir = env("FORGE_GUI_DIR", "../forge/forge-gui");
        String webDir = env("PORTAL_WEB_DIR", "web");
        File dataDir = new File(env("PORTAL_DATA_DIR", "data"));
        int port = Integer.parseInt(env("PORT", "7070"));

        System.out.println("Loading Forge card database from " + new File(forgeDir).getAbsolutePath() + " ...");
        GuiBase.setInterface(new PortalGuiBase(new File(forgeDir).getAbsolutePath()));
        long t0 = System.currentTimeMillis();
        FModel.initialize(null, null);
        // highlight playable cards and preview auto-tapped lands, like the desktop client does
        FModel.getPreferences().setPref(forge.localinstance.properties.ForgePreferences.FPref.UI_SHOW_ACTIONABLE_HIGHLIGHTS, true);
        FModel.getPreferences().setPref(forge.localinstance.properties.ForgePreferences.FPref.UI_SHOW_AUTOTAP_PREVIEW, true);
        System.out.printf("Loaded %d cards in %.1fs%n", FModel.getMagicDb().getCommonCards().getUniqueCards().size(), (System.currentTimeMillis() - t0) / 1000.0);

        PortalServer server = new PortalServer(dataDir, new File(forgeDir));
        // knowledge shipped with the portal: championship decks and pre-trained AI learning
        File seed = new File(env("PORTAL_SEED_DIR", new File(new File(webDir).getAbsoluteFile().getParentFile(), "seed").getPath()));
        server.meta.loadPro(new File(seed, "pro-decks.json"));
        server.learning.seed(new File(seed, "learning"));
        server.run(port, new File(webDir).getAbsolutePath());
    }

    private static String sha256(String s) {
        try {
            byte[] h = java.security.MessageDigest.getInstance("SHA-256").digest(s.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return java.util.HexFormat.of().formatHex(h);
        } catch (Exception e) { throw new RuntimeException(e); }
    }

    private static String env(String k, String def) { String v = System.getenv(k); return v == null || v.isBlank() ? def : v; }

    void run(int port, String webDir) {
        Javalin app = Javalin.create(cfg -> {
            cfg.staticFiles.add(s -> { s.directory = webDir; s.location = Location.EXTERNAL; });
            cfg.http.maxRequestSize = 5_000_000L;
            cfg.http.asyncTimeout = 300_000L; // coach reviews can take a minute or two
        });

        // Optional password (PORTAL_PASSWORD) so the portal can be opened from a phone without letting the whole network in.
        final String password = System.getenv("PORTAL_PASSWORD");
        final String token = password == null || password.isBlank() ? null : sha256("mtg-portal:" + password);
        final Set<String> open = Set.of("/login.html", "/api/login", "/manifest.json", "/app.css", "/icon-180.png", "/icon-192.png", "/icon-512.png", "/favicon.ico");
        if (token != null) {
            app.before(ctx -> {
                if (open.contains(ctx.path()) || token.equals(ctx.cookie("portal_auth"))) return;
                if (ctx.path().startsWith("/api") || ctx.path().startsWith("/img") || ctx.path().startsWith("/ws")) throw new io.javalin.http.UnauthorizedResponse("Log in first");
                ctx.redirect("/login.html");
                ctx.skipRemainingHandlers();
            });
        }
        app.post("/api/login", ctx -> {
            if (token == null) { ctx.json(Map.of("ok", true)); return; }
            String given = JSON.readTree(ctx.body()).path("password").asText("");
            if (!token.equals(sha256("mtg-portal:" + given))) { Thread.sleep(800); ctx.status(401).json(Map.of("error", "Wrong password")); return; }
            boolean https = "https".equalsIgnoreCase(ctx.header("X-Forwarded-Proto")) || "https".equalsIgnoreCase(ctx.scheme());
            ctx.res().addHeader("Set-Cookie", "portal_auth=" + token + "; Path=/; Max-Age=31536000; HttpOnly; SameSite=Lax" + (https ? "; Secure" : ""));
            ctx.json(Map.of("ok", true));
        });

        app.get("/img", ctx -> {
            File f = images.get(ctx.queryParam("name"), ctx.queryParam("set"), ctx.queryParam("v"), "1".equals(ctx.queryParam("back")));
            if (f == null) { ctx.status(404); return; }
            ctx.header("Cache-Control", "max-age=604800").contentType("image/jpeg").result(Files.readAllBytes(f.toPath()));
        });
        app.get("/api/formats", ctx -> ctx.json(Decks.FORMATS));
        app.get("/api/decks", ctx -> {
            var records = stats.summaryByDeck();
            List<Map<String, Object>> out = new ArrayList<>();
            for (var d : decks.list()) {
                Map<String, Object> m = new LinkedHashMap<>(d);
                m.put("record", records.getOrDefault((String) d.get("name"), Map.of("wins", 0, "losses", 0, "games", 0)));
                out.add(m);
            }
            ctx.json(out);
        });
        app.get("/api/stats/{deck}", ctx -> ctx.json(stats.forDeck(ctx.pathParam("deck"))));
        app.get("/api/decks/{name}", ctx -> {
            Deck d = decks.load(ctx.pathParam("name"));
            if (d == null) { ctx.status(404).json(Map.of("error", "No such deck")); return; }
            ctx.json(decks.detail(d));
        });
        app.delete("/api/decks/{name}", ctx -> ctx.json(Map.of("deleted", decks.delete(ctx.pathParam("name")))));
        app.post("/api/decks/import", ctx -> {
            JsonNode body = JSON.readTree(ctx.body());
            String name = body.path("name").asText("").trim();
            String url = body.path("url").asText("").trim();
            String text = body.path("text").asText("");
            Deck deck;
            List<String> unknown = List.of();
            if (!url.isEmpty()) {
                try { deck = decks.fromUrl(url); }
                catch (Exception e) { ctx.status(400).json(Map.of("error", "Could not import from URL: " + e.getMessage())); return; }
                if (!name.isEmpty()) deck.setName(name);
            } else {
                if (name.isEmpty()) name = "Imported deck";
                Decks.ImportResult r = decks.parse(name, text);
                deck = r.deck(); unknown = r.unknown();
            }
            if (deck.getMain().isEmpty()) { ctx.status(400).json(Map.of("error", "No recognisable cards found", "unknown", unknown)); return; }
            decks.save(deck);
            images.prefetch(deck);
            Map<String, Object> out = new LinkedHashMap<>(decks.detail(deck));
            out.put("unknown", unknown);
            ctx.json(out);
        });
        app.get("/api/cards/search", ctx -> {
            String q = ctx.queryParam("q");
            if (q == null || q.length() < 2) { ctx.json(List.of()); return; }
            String lq = q.toLowerCase(Locale.ROOT);
            List<String> out = new ArrayList<>();
            for (PaperCard c : FModel.getMagicDb().getCommonCards().getUniqueCards()) {
                if (c.getName().toLowerCase(Locale.ROOT).contains(lq)) { out.add(c.getName()); if (out.size() >= 20) break; }
            }
            ctx.json(out);
        });

        app.get("/api/games", ctx -> {
            List<Map<String, Object>> out = new ArrayList<>();
            File[] files = gamesDir.listFiles((d, n) -> n.endsWith(".json"));
            if (files != null) {
                Arrays.sort(files, Comparator.comparing(File::getName).reversed());
                for (File f : files) {
                    JsonNode n = JSON.readTree(f);
                    out.add(Map.of("id", n.path("id").asText(), "winner", n.path("winner").asText(), "turns", n.path("turns").asInt(),
                            "format", n.path("format").asText(), "difficulty", n.path("difficulty").asText(),
                            "playerDeck", n.path("playerDeck").path("name").asText(), "opponentDeck", n.path("opponentDeck").path("name").asText()));
                }
            }
            ctx.json(out);
        });
        app.get("/api/games/{id}", ctx -> {
            File f = new File(gamesDir, Decks.safe(ctx.pathParam("id")) + ".json");
            if (!f.exists()) { ctx.status(404); return; }
            ctx.contentType("application/json").result(Files.readString(f.toPath()));
        });

        app.get("/api/games/{id}/coach", ctx -> {
            File f = Coach.reviewFile(gamesDir, ctx.pathParam("id"));
            if (!f.exists()) { ctx.status(404).json(Map.of("error", "No review yet")); return; }
            ctx.json(Map.of("review", Files.readString(f.toPath())));
        });
        app.post("/api/games/{id}/coach", ctx -> {
            String id = ctx.pathParam("id");
            boolean regenerate = "true".equals(ctx.queryParam("regenerate"));
            ctx.future(() -> java.util.concurrent.CompletableFuture.supplyAsync(() -> {
                try {
                    // built-in coach unless Claude is chosen (in settings, or for this one review) and a key is set
                    String eng = ctx.queryParam("engine");
                    boolean claude = Learning.hasApiKey() && ("claude".equals(eng) || (eng == null && learning.useClaude()));
                    if (!claude) {
                        File rec = new File(gamesDir, Decks.safe(id) + ".json");
                        if (!rec.exists()) throw new IllegalArgumentException("No such game: " + id);
                        File out = Coach.reviewFile(gamesDir, id);
                        if (out.exists() && !regenerate) return Map.of("review", Files.readString(out.toPath()));
                        String md = new LocalCoach(gamesDir, meta.allPro()).review(JSON.readTree(rec));
                        Files.writeString(out.toPath(), md);
                        return Map.of("review", md);
                    }
                    return Map.of("review", coach.review(gamesDir, id, regenerate, playerPlaybook(id)));
                } catch (Exception e) {
                    return Map.of("error", ClaudeClient.friendlyError(e));
                }
            }).thenAccept(r -> { if (r.containsKey("error")) ctx.status(400); ctx.json(r); }));
        });

        // ---- online meta decks
        app.get("/api/meta/{format}", ctx -> {
            String f = ctx.pathParam("format");
            List<Map<String, Object>> proRows = new ArrayList<>();
            for (MetaDecks.MetaDeck m : meta.pro(f)) {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("id", m.id()); row.put("label", m.label()); row.put("event", m.event()); row.put("date", m.date());
                row.put("place", m.place()); row.put("colors", m.colors()); row.put("name", m.deck().getName()); row.put("player", m.player());
                proRows.add(row);
            }
            if (!MetaDecks.supports(f)) { ctx.json(Map.of("supported", false, "decks", List.of(), "pro", proRows)); return; }
            boolean refresh = "true".equals(ctx.queryParam("refresh"));
            ctx.future(() -> java.util.concurrent.CompletableFuture.supplyAsync(() -> {
                try {
                    List<Map<String, Object>> out = new ArrayList<>();
                    for (MetaDecks.MetaDeck m : meta.list(f, refresh)) {
                        Map<String, Object> row = new LinkedHashMap<>();
                        row.put("id", m.id()); row.put("label", m.label()); row.put("event", m.event()); row.put("date", m.date());
                        row.put("place", m.place()); row.put("colors", m.colors()); row.put("name", m.deck().getName());
                        out.add(row);
                    }
                    return Map.<String, Object>of("supported", true, "decks", out, "pro", proRows);
                } catch (Exception e) { return Map.<String, Object>of("supported", true, "decks", List.of(), "pro", proRows, "error", String.valueOf(e.getMessage())); }
            }).thenAccept(ctx::json));
        });
        app.get("/api/meta/{format}/{id}", ctx -> {
            MetaDecks.MetaDeck m = meta.find(ctx.pathParam("format"), ctx.pathParam("id"));
            if (m == null) { ctx.status(404).json(Map.of("error", "Not found")); return; }
            Map<String, Object> out = new LinkedHashMap<>(decks.detail(m.deck()));
            out.put("event", m.event()); out.put("date", m.date()); out.put("place", m.place());
            out.put("learning", learning.summary(m.deck()));
            ctx.json(out);
        });
        app.post("/api/meta/{format}/{id}/save", ctx -> {
            MetaDecks.MetaDeck m = meta.find(ctx.pathParam("format"), ctx.pathParam("id"));
            if (m == null) { ctx.status(404).json(Map.of("error", "Not found")); return; }
            decks.save(m.deck());
            images.prefetch(m.deck());
            ctx.json(Map.of("saved", m.deck().getName()));
        });

        // ---- what the AI has learned about a deck
        app.get("/api/learning", ctx -> {
            Deck d = deckFromSpec(ctx.queryParam("deck"), ctx.queryParam("format"));
            if (d == null) { ctx.status(404).json(Map.of("error", "No such deck")); return; }
            ctx.json(learning.summary(d));
        });
        app.post("/api/learning/study", ctx -> {
            JsonNode body = JSON.readTree(ctx.body());
            Deck d = deckFromSpec(body.path("deck").asText(), body.path("format").asText());
            if (d == null) { ctx.status(404).json(Map.of("error", "No such deck")); return; }
            learning.studyAsync(d);
            ctx.json(Map.of("started", true));
        });
        app.get("/api/settings", ctx -> ctx.json(settingsJson()));
        app.post("/api/settings", ctx -> {
            JsonNode body = JSON.readTree(ctx.body());
            if (body.has("learning")) learning.setEnabled(body.get("learning").asBoolean(), dataDir);
            if (body.has("engine")) learning.setEngine(body.get("engine").asText());
            ctx.json(settingsJson());
        });

        app.post("/api/game/start", ctx -> {
            JsonNode body = JSON.readTree(ctx.body());
            String format = body.path("format").asText("Casual");
            Deck mine = decks.load(body.path("deck").asText());
            if (mine == null) { ctx.status(400).json(Map.of("error", "Pick one of your decks first")); return; }
            // "opponents": [spec, ...] for multiplayer Commander (up to 3 AIs); "opponent": spec for a normal 1-on-1
            List<String> specs = new ArrayList<>();
            if (body.path("opponents").isArray()) body.path("opponents").forEach(n -> specs.add(n.asText("generated")));
            if (specs.isEmpty()) specs.add(body.path("opponent").asText("generated"));
            if (specs.size() > 3) { ctx.status(400).json(Map.of("error", "At most 3 opponents")); return; }
            if (specs.size() > 1 && !"Commander".equals(format)) { ctx.status(400).json(Map.of("error", "Multiplayer games are for Commander")); return; }
            List<Deck> opponents = new ArrayList<>();
            for (String spec : specs) {
                try {
                    Deck d = opponentDeck(spec, format);
                    if (d == null) throw new IllegalStateException("no deck");
                    // the same precon twice would share a name; tell them apart
                    if (opponents.stream().anyMatch(o -> o.getName().equals(d.getName()))) { Deck c = new Deck(d, d.getName() + " #" + (opponents.size() + 1)); opponents.add(c); }
                    else opponents.add(d);
                } catch (Exception e) { ctx.status(400).json(Map.of("error", "Could not build an opponent's deck: " + e.getMessage())); return; }
            }
            Deck theirs = opponents.get(0);
            GameSession.Difficulty diff = GameSession.Difficulty.valueOf(body.path("difficulty").asText("medium"));

            GameSession old = session;
            if (old != null) old.close();
            GameSession s = new GameSession(mine, opponents, format, diff, gamesDir, learning).bestOf(body.path("bestOf").asInt(1));
            images.prefetch(mine); opponents.forEach(images::prefetch);
            s.gui().setOutbox(this::broadcast);
            session = s;
            GuiBase.getInterface().invokeInEdtLater(s::start);
            var learned = learning.summary(theirs);
            ctx.json(Map.of("id", s.id, "opponentDeck", String.join(" + ", opponents.stream().map(Deck::getName).toList()), "difficulty", diff.name(), "bestOf", s.bestOf(),
                    "aiGamesWithDeck", learned.get("aiGames"), "tuningVersion", learned.get("tuningVersion")));
        });

        app.ws("/ws", ws -> {
            ws.onConnect(ctx -> {
                if (token != null && !token.equals(ctx.cookie("portal_auth"))) { ctx.closeSession(4401, "Log in first"); return; }
                ctx.session.setIdleTimeout(java.time.Duration.ofHours(4));
                sockets.add(ctx);
                GameSession s = session;
                if (s != null) s.gui().setOutbox(this::broadcast); // re-sends any open prompt + fresh state
                if (s != null && s.lastResult() != null) ctx.send(JSON.writeValueAsString(Map.of("type", "gameOver", "result", s.lastResult())));
            });
            ws.onClose(sockets::remove);
            ws.onMessage(ctx -> {
                JsonNode msg = JSON.readTree(ctx.message());
                GameSession s = session;
                if (s == null) return;
                if ("answer".equals(msg.path("type").asText())) s.handle(msg); // answers unblock the game thread directly
                else GuiBase.getInterface().invokeInEdtLater(() -> s.handle(msg));
            });
        });

        String host = System.getenv("PORTAL_HOST"); // 127.0.0.1 when a reverse proxy (Caddy) handles the outside world
        if (host == null || host.isBlank()) app.start(port); else app.start(host, port);
        System.out.println("MTG Portal running at http://localhost:" + port);
        // Addresses a phone or tablet on the same Wi-Fi can use.
        if (host == null || host.isBlank() || host.equals("0.0.0.0")) try {
            for (var ni : Collections.list(java.net.NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp() || ni.isLoopback() || ni.isVirtual()) continue;
                for (var a : Collections.list(ni.getInetAddresses()))
                    if (a instanceof java.net.Inet4Address && !a.isLoopbackAddress())
                        System.out.println("  on your phone (same Wi-Fi / Tailscale): http://" + a.getHostAddress() + ":" + port + "   [" + ni.getDisplayName() + "]");
            }
        } catch (Exception ignored) { }
        if (System.getenv("PORTAL_PUBLIC_URL") != null) System.out.println("  Public address: " + System.getenv("PORTAL_PUBLIC_URL"));
        System.out.println(token == null ? "  No PORTAL_PASSWORD set: anyone on your network can open the portal."
                                         : "  Password protection is on (PORTAL_PASSWORD).");
    }

    /** "My Deck Name" or "meta:{id}" (with a format). */
    private Deck deckFromSpec(String spec, String format) throws Exception {
        if (spec == null || spec.isEmpty()) return null;
        if (spec.startsWith("meta:")) { var m = meta.find(format, spec.substring(5)); return m == null ? null : m.deck(); }
        return decks.load(spec.startsWith("deck:") ? spec.substring(5) : spec);
    }

    private Map<String, Object> settingsJson() {
        return Map.of("learning", learning.isEnabled(), "engine", learning.engine(), "hasApiKey", Learning.hasApiKey());
    }

    /** The playbook for the deck the human used in a game, if the AI has ever studied that deck. */
    private String playerPlaybook(String gameId) {
        try {
            JsonNode rec = JSON.readTree(new File(gamesDir, Decks.safe(gameId) + ".json"));
            Deck d = decks.load(rec.path("playerDeck").path("name").asText());
            return d == null ? null : learning.playbook(d);
        } catch (Exception e) { return null; }
    }

    private void broadcast(Map<String, Object> msg) {
        String text;
        try { text = JSON.writeValueAsString(msg); } catch (Exception e) { e.printStackTrace(); return; }
        synchronized (sockets) {
            for (WsContext c : sockets) if (c.session.isOpen()) c.send(text);
        }
    }

    /** "deck:Name" = one of your saved decks; "generated" = a deck Forge builds for the format. */
    private Deck opponentDeck(String spec, String format) throws Exception {
        if (spec.equals("meta:random")) return meta.random(format).deck();
        if (spec.equals("pro:random")) return meta.randomPro(format).deck();
        if (spec.startsWith("meta:")) {
            MetaDecks.MetaDeck m = meta.find(format, spec.substring(5));
            if (m == null) throw new IllegalArgumentException("That meta deck is no longer in the recent list");
            return m.deck();
        }
        if (spec.startsWith("deck:")) {
            Deck d = decks.load(spec.substring(5));
            if (d == null) throw new IllegalArgumentException("No saved deck named " + spec.substring(5));
            return d;
        }
        GameFormat gf = Decks.gameFormat(format);
        if ("Commander".equals(format)) return DeckgenUtil.generateCommanderDeck(true, forge.game.GameType.Commander);
        Deck d = null;
        if (gf != null) {
            try { d = DeckgenUtil.buildLDACArchetypeDeck(gf, true); } catch (Exception e) { System.err.println("Archetype deck generation failed: " + e); }
        }
        if (d == null) {
            Predicate<PaperCard> filter = gf == null ? c -> true : gf.getFilterPrinted();
            d = DeckgenUtil.getRandomColorDeck(filter, true);
        }
        return d;
    }
}
