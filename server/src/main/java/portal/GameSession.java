package portal;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import forge.deck.Deck;
import forge.deck.DeckSection;
import forge.game.Game;
import forge.game.GameLogEntry;
import forge.game.GameRules;
import forge.game.GameType;
import forge.game.GameView;
import forge.game.card.CardView;
import forge.game.phase.PhaseType;
import forge.game.player.PlayerView;
import forge.game.player.RegisteredPlayer;
import forge.game.spellability.StackItemView;
import forge.gamemodes.match.HostedMatch;
import forge.interfaces.IGameController;
import forge.localinstance.properties.ForgePreferences.FPref;
import forge.model.FModel;
import forge.player.GamePlayerUtil;

import java.io.File;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.*;

/** One game between the browser player and a Forge AI, plus a record of it for the coach. */
public class GameSession {
    public enum Difficulty {
        easy("Cautious", false), medium("Default", false), hard("Hard", true), expert("Hardest", true);
        final String profile; final boolean monteCarlo;
        Difficulty(String profile, boolean monteCarlo) { this.profile = profile; this.monteCarlo = monteCarlo; }
    }

    private static final ObjectMapper JSON = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);

    public final String id;
    private final WebGuiGame gui = new WebGuiGame(this);
    private HostedMatch match;
    private final Deck myDeck;
    private final List<Deck> aiDecks;          // one per AI opponent (up to 3 in Commander)
    private final List<String> aiNames = new ArrayList<>();
    private final List<Learning.Assignment> assignments = new ArrayList<>();
    private volatile boolean humanEliminated = false;
    private final String format;
    private final Difficulty difficulty;
    private final File gamesDir;
    private final List<Map<String, Object>> decisions = Collections.synchronizedList(new ArrayList<>());
    private final List<Map<String, Object>> snapshots = Collections.synchronizedList(new ArrayList<>());
    private volatile boolean finished = false;
    private volatile String lastPrompt = "";
    private int lastSnapshotTurn = -1;
    private volatile Map<String, Object> result;

    private final Learning learning;
    private Learning.Assignment assignment = new Learning.Assignment("Default", 0);

    public GameSession(Deck myDeck, Deck aiDeck, String format, Difficulty difficulty, File gamesDir, Learning learning) {
        this(myDeck, List.of(aiDeck), format, difficulty, gamesDir, learning);
    }

    public GameSession(Deck myDeck, List<Deck> aiDecks, String format, Difficulty difficulty, File gamesDir, Learning learning) {
        this.learning = learning;
        this.id = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneId.systemDefault()).format(Instant.now());
        this.myDeck = myDeck; this.aiDecks = List.copyOf(aiDecks); this.format = format; this.difficulty = difficulty; this.gamesDir = gamesDir;
    }

    public WebGuiGame gui() { return gui; }
    public boolean isFinished() { return finished; }

    public void start() {
        boolean commander = "Commander".equals(format);
        GameType type = commander ? GameType.Commander : GameType.Constructed;
        GameRules rules = new GameRules(type);
        rules.setGamesPerMatch(1);
        rules.setAppliedVariants(EnumSet.of(type));

        // The AI search switch is a global preference that HostedMatch copies onto the game it creates.
        FModel.getPreferences().setPref(FPref.MATCH_AI_FLAT_MONTE_CARLO, difficulty.monteCarlo);
        FModel.getPreferences().setPref(FPref.UI_ENABLE_AI_CHEATS, false);

        RegisteredPlayer human = commander ? RegisteredPlayer.forCommander(myDeck) : new RegisteredPlayer(myDeck);
        human.setPlayer(GamePlayerUtil.getGuiPlayer("You", 0, 0, false));
        List<RegisteredPlayer> players = new ArrayList<>(List.of(human));
        for (int i = 0; i < aiDecks.size(); i++) {
            Deck aiDeck = aiDecks.get(i);
            RegisteredPlayer ai = commander ? RegisteredPlayer.forCommander(aiDeck) : new RegisteredPlayer(aiDeck);
            // the difficulty's stock profile, plus whatever the AI has learned about piloting this deck (not on Easy)
            Learning.Assignment a = learning == null ? new Learning.Assignment(difficulty.profile, 0)
                    : learning.profileFor(aiDeck, difficulty.profile, difficulty != Difficulty.easy);
            assignments.add(a);
            String name = aiDecks.size() == 1 ? "Opponent (" + difficulty + ")" : "Opponent " + (i + 1) + " (" + difficulty + ")";
            aiNames.add(name);
            ai.setPlayer(GamePlayerUtil.createAiPlayer(name, i + 1, a.profile()));
            players.add(ai);
        }
        assignment = assignments.get(0);

        match = new HostedMatch();
        match.startMatch(rules, null, players, human, gui);
    }

    /** Multiplayer: once you're knocked out, end the game rather than making you watch the AIs finish it. */
    void checkEliminated() {
        if (humanEliminated || finished || match == null || aiDecks.size() < 2) return;
        PlayerView me = gui.me;
        if (me == null || !me.getHasLost()) return;
        forge.game.Game game = match.getGame();
        if (game == null || game.isGameOver()) return;
        humanEliminated = true;
        game.getAction().invoke(() -> game.setGameOver(forge.game.GameEndReason.AllHumansLost));
    }

    // ------------------------------------------------------------------ browser actions

    /** Applies one action from the browser. Runs on Forge's GUI thread. */
    public void handle(JsonNode msg) {
        String type = msg.path("type").asText();
        if ("answer".equals(type)) { gui.answer(msg.path("id").asInt(), msg); return; }
        IGameController ctl = gui.getGameController();
        if (ctl == null) return;
        switch (type) {
            case "ok" -> { recordAction("ok", gui.okLabel); ctl.selectButtonOk(); }
            case "cancel" -> { recordAction("cancel", gui.cancelLabel); ctl.selectButtonCancel(); }
            case "card" -> {
                CardView c = findCard(msg.path("id").asInt());
                if (c != null) { recordAction("card", c.getName() + (c.getZone() != null ? " [" + c.getZone().name() + "]" : "")); ctl.selectCard(c, null, null); }
            }
            case "player" -> {
                PlayerView p = findPlayer(msg.path("id").asInt());
                if (p != null) { recordAction("player", p.getName()); ctl.selectPlayer(p, null); }
            }
            case "stack" -> {
                StackItemView si = findStackItem(msg.path("id").asInt());
                if (si != null) { recordAction("stackItem", si.getText()); ctl.selectStackItem(si); }
            }
            case "alphaStrike" -> { recordAction("alphaStrike", "attack with everything"); ctl.alphaStrike(); }
            case "concede" -> { recordAction("concede", ""); ctl.concede(); }
            case "stops" -> {
                gui.setStops(true, phases(msg.path("mine")));
                gui.setStops(false, phases(msg.path("theirs")));
            }
            default -> { }
        }
        gui.markDirty();
    }

    private static List<PhaseType> phases(JsonNode arr) {
        List<PhaseType> out = new ArrayList<>();
        arr.forEach(n -> { try { out.add(PhaseType.valueOf(n.asText())); } catch (IllegalArgumentException ignored) { } });
        return out;
    }

    private GameView view() { return gui.getGameView(); }

    private CardView findCard(int id) {
        GameView g = view();
        if (g == null) return null;
        var sel = gui.getSelection();
        if (sel != null) for (CardView c : sel.cards()) if (c.getId() == id) return c;
        for (PlayerView p : g.getPlayers()) {
            for (var zone : List.of(p.getHand(), p.getBattlefield(), p.getGraveyard(), p.getExile(), p.getCommand(), p.getFlashback(), p.getLibrary(), p.getSideboard())) {
                if (zone == null) continue;
                for (CardView c : zone) if (c.getId() == id) return c;
            }
        }
        if (g.getStack() != null) for (StackItemView si : g.getStack()) if (si.getSourceCard() != null && si.getSourceCard().getId() == id) return si.getSourceCard();
        return null;
    }

    private PlayerView findPlayer(int id) {
        GameView g = view();
        if (g == null) return null;
        for (PlayerView p : g.getPlayers()) if (p.getId() == id) return p;
        return null;
    }

    private StackItemView findStackItem(int id) {
        GameView g = view();
        if (g == null || g.getStack() == null) return null;
        for (StackItemView si : g.getStack()) if (si.getId() == id) return si;
        return null;
    }

    // ------------------------------------------------------------------ recording for the coach

    void onPrompt(String prompt) {
        lastPrompt = prompt;
        GameView g = view();
        if (g == null) return;
        // one board snapshot at the first prompt of each turn, so the coach can see how the game developed
        synchronized (this) {
            if (g.getTurn() != lastSnapshotTurn) {
                lastSnapshotTurn = g.getTurn();
                try { snapshots.add(compactSnapshot()); } catch (RuntimeException ignored) { }
            }
        }
    }

    private void recordAction(String kind, String detail) {
        Map<String, Object> m = baseDecision();
        m.put("prompt", lastPrompt);
        m.put("action", kind);
        m.put("detail", detail);
        decisions.add(m);
    }

    void recordDecision(String kind, Object detail) {
        Map<String, Object> m = baseDecision();
        m.put("action", kind);
        m.put("detail", detail);
        decisions.add(m);
    }

    private Map<String, Object> baseDecision() {
        Map<String, Object> m = new LinkedHashMap<>();
        GameView g = view();
        if (g != null) {
            m.put("turn", g.getTurn());
            m.put("phase", g.getPhase() == null ? null : g.getPhase().nameForUi);
            m.put("activePlayer", g.getPlayerTurn() == null ? null : g.getPlayerTurn().getName());
        }
        return m;
    }

    /** A small text-only picture of the board, cheap enough to store every turn. */
    private Map<String, Object> compactSnapshot() {
        GameView g = view();
        Map<String, Object> s = new LinkedHashMap<>();
        s.put("turn", g.getTurn());
        s.put("activePlayer", g.getPlayerTurn() == null ? null : g.getPlayerTurn().getName());
        List<Map<String, Object>> ps = new ArrayList<>();
        for (PlayerView p : g.getPlayers()) {
            Map<String, Object> m = new LinkedHashMap<>();
            boolean isMe = gui.me != null && p.getId() == gui.me.getId();
            m.put("name", p.getName());
            m.put("life", p.getLife());
            m.put("library", p.getZoneSize(forge.game.zone.ZoneType.Library));
            m.put("handSize", p.getZoneSize(forge.game.zone.ZoneType.Hand));
            if (isMe) m.put("hand", names(p.getHand()));
            m.put("battlefield", boardNames(p.getBattlefield()));
            m.put("graveyard", names(p.getGraveyard()));
            ps.add(m);
        }
        s.put("players", ps);
        return s;
    }

    private static List<String> names(Iterable<CardView> cs) {
        List<String> out = new ArrayList<>();
        if (cs != null) for (CardView c : cs) out.add(c.getName());
        return out;
    }

    private static List<String> boardNames(Iterable<CardView> cs) {
        List<String> out = new ArrayList<>();
        if (cs == null) return out;
        for (CardView c : cs) {
            StringBuilder sb = new StringBuilder(c.getName());
            var st = c.getCurrentState();
            if (st.isCreature()) sb.append(" ").append(st.getPower()).append("/").append(st.getToughness());
            if (c.isTapped()) sb.append(" (tapped)");
            out.add(sb.toString());
        }
        return out;
    }

    void onGameFinished() {
        if (finished) return;
        finished = true;
        try {
            GameView g = view();
            Map<String, Object> rec = new LinkedHashMap<>();
            rec.put("id", id);
            rec.put("format", format);
            rec.put("difficulty", difficulty.name());
            rec.put("aiProfile", assignment.profile());
            rec.put("players", aiDecks.size() + 1);
            rec.put("playerDeck", deckList(myDeck));
            if (aiDecks.size() == 1) rec.put("opponentDeck", deckList(aiDecks.get(0)));
            else {
                // several opponents: a combined name for the records, plus every opponent's list
                rec.put("opponentDeck", Map.of("name", String.join(" + ", aiDecks.stream().map(Deck::getName).toList())));
                List<Map<String, Object>> opp = new ArrayList<>();
                for (int i = 0; i < aiDecks.size(); i++) {
                    Map<String, Object> d = deckList(aiDecks.get(i));
                    d.put("player", i < aiNames.size() ? aiNames.get(i) : "Opponent " + (i + 1));
                    opp.add(d);
                }
                rec.put("opponentDecks", opp);
            }
            if (g != null) {
                String w = g.getWinningPlayerName();
                // knocked out of a multiplayer game: a loss, even though the AIs never finished it
                // (Forge then names an arbitrary surviving AI as the winner, so override it)
                if (aiDecks.size() > 1 && (humanEliminated || (gui.me != null && gui.me.getHasLost()))) w = "Opponents (you were knocked out)";
                else if (w == null && humanEliminated) w = "Opponents (you were knocked out)";
                rec.put("winner", w);
                rec.put("turns", g.getTurn());
                List<String> log = new ArrayList<>();
                if (g.getGameLog() != null) {
                    List<GameLogEntry> entries = new ArrayList<>(g.getGameLog().getLogEntries(null));
                    Collections.reverse(entries); // Forge keeps the newest first
                    for (GameLogEntry e : entries) log.add(e.type().name() + ": " + e.message());
                }
                rec.put("log", log);
            }
            rec.put("snapshots", new ArrayList<>(snapshots));
            rec.put("decisions", new ArrayList<>(decisions));
            gamesDir.mkdirs();
            JSON.writeValue(new File(gamesDir, id + ".json"), rec);
            result = Map.of("id", id, "winner", String.valueOf(rec.get("winner")), "turns", rec.getOrDefault("turns", 0));
            gui.send(Map.of("type", "gameOver", "result", result));
            Object winner = rec.get("winner");
            if (learning != null && g != null && winner != null) {
                String w = String.valueOf(winner);
                boolean knockedOut = w.startsWith("Opponents (");
                for (int i = 0; i < aiDecks.size(); i++) {
                    // knocked out: every AI still in the game counts as having beaten you
                    boolean aiWon = aiDecks.size() == 1 ? !"You".equals(w)
                            : knockedOut ? !aiLost(aiNames.get(i)) : aiNames.get(i).equals(w);
                    learning.afterGame(aiDecks.get(i), myDeck, aiWon, id, difficulty.name(), assignments.get(i).version(), new File(gamesDir, id + ".json"), aiNames.get(i));
                }
            }
        } catch (Exception e) {
            e.printStackTrace();
        }
    }

    private boolean aiLost(String name) {
        var g = match == null ? null : match.getGame();
        if (g == null) return false;
        for (var p : g.getRegisteredPlayers()) if (p.getName().equals(name)) return p.hasLost();
        return false;
    }

    static Map<String, Object> deckList(Deck d) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("name", d.getName());
        for (var e : d) {
            List<String> cards = new ArrayList<>();
            for (var c : e.getValue()) cards.add(c.getValue() + " " + c.getKey().getName());
            m.put(e.getKey() == DeckSection.Main ? "main" : e.getKey().name().toLowerCase(Locale.ROOT), cards);
        }
        return m;
    }

    public void close() {
        gui.cancelAllPrompts();
        if (match != null && !finished) {
            try {
                IGameController ctl = gui.getGameController();
                if (ctl != null) ctl.concede();
            } catch (Exception ignored) { }
        }
    }

    public Learning.Assignment assignment() { return assignment; }

    public Game game() { return match == null ? null : match.getGame(); }
}
