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
    private final File gamesDir;
    private volatile GameSession session;
    private final Set<WsContext> sockets = Collections.synchronizedSet(new HashSet<>());

    PortalServer(File dataDir) {
        decks = new Decks(new File(dataDir, "decks"));
        gamesDir = new File(dataDir, "games");
        gamesDir.mkdirs();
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

        new PortalServer(dataDir).run(port, new File(webDir).getAbsolutePath());
    }

    private static String env(String k, String def) { String v = System.getenv(k); return v == null || v.isBlank() ? def : v; }

    void run(int port, String webDir) {
        Javalin app = Javalin.create(cfg -> {
            cfg.staticFiles.add(s -> { s.directory = webDir; s.location = Location.EXTERNAL; });
            cfg.http.maxRequestSize = 5_000_000L;
            cfg.http.asyncTimeout = 300_000L; // coach reviews can take a minute or two
        });

        app.get("/api/formats", ctx -> ctx.json(Decks.FORMATS));
        app.get("/api/decks", ctx -> ctx.json(decks.list()));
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
                    return Map.of("review", coach.review(gamesDir, id, regenerate));
                } catch (Exception e) {
                    String m = String.valueOf(e.getMessage());
                    if (m.toLowerCase(Locale.ROOT).contains("api key") || m.toLowerCase(Locale.ROOT).contains("auth"))
                        m = "The coach needs Anthropic API credentials: run `ant auth login` or set ANTHROPIC_API_KEY before starting the server. (" + m + ")";
                    return Map.of("error", m);
                }
            }).thenAccept(r -> { if (r.containsKey("error")) ctx.status(400); ctx.json(r); }));
        });

        app.post("/api/game/start", ctx -> {
            JsonNode body = JSON.readTree(ctx.body());
            String format = body.path("format").asText("Casual");
            Deck mine = decks.load(body.path("deck").asText());
            if (mine == null) { ctx.status(400).json(Map.of("error", "Pick one of your decks first")); return; }
            Deck theirs;
            try { theirs = opponentDeck(body.path("opponent").asText("generated"), format); }
            catch (Exception e) { ctx.status(400).json(Map.of("error", "Could not build the opponent's deck: " + e.getMessage())); return; }
            GameSession.Difficulty diff = GameSession.Difficulty.valueOf(body.path("difficulty").asText("medium"));

            GameSession old = session;
            if (old != null) old.close();
            GameSession s = new GameSession(mine, theirs, format, diff, gamesDir);
            s.gui().setOutbox(this::broadcast);
            session = s;
            GuiBase.getInterface().invokeInEdtLater(s::start);
            ctx.json(Map.of("id", s.id, "opponentDeck", theirs.getName(), "difficulty", diff.name()));
        });

        app.ws("/ws", ws -> {
            ws.onConnect(ctx -> {
                ctx.session.setIdleTimeout(java.time.Duration.ofHours(4));
                sockets.add(ctx);
                GameSession s = session;
                if (s != null) s.gui().setOutbox(this::broadcast); // re-sends any open prompt + fresh state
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

        app.start(port);
        System.out.println("MTG Portal running at http://localhost:" + port);
    }

    private void broadcast(Map<String, Object> msg) {
        String text;
        try { text = JSON.writeValueAsString(msg); } catch (Exception e) { e.printStackTrace(); return; }
        synchronized (sockets) {
            for (WsContext c : sockets) if (c.session.isOpen()) c.send(text);
        }
    }

    /** "deck:Name" = one of your saved decks; "generated" = a deck Forge builds for the format. */
    private Deck opponentDeck(String spec, String format) {
        if (spec.startsWith("deck:")) {
            Deck d = decks.load(spec.substring(5));
            if (d == null) throw new IllegalArgumentException("No saved deck named " + spec.substring(5));
            return d;
        }
        GameFormat gf = Decks.gameFormat(format);
        if ("Commander".equals(format)) return DeckgenUtil.getCommanderDeck();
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
