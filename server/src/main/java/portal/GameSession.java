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

    // best-of-3: the decks actually registered for play (copies, so sideboarding never changes the saved decks)
    private int bestOf = 1;
    private Deck playMyDeck;
    private final List<Deck> playAiDecks = new ArrayList<>();
    private int gamesDone = 0;
    private volatile boolean abandoned = false;
    private final Map<String, Integer> humanSeen = new LinkedHashMap<>();   // what the AI has seen you play
    private final Map<String, Integer> aiSeen = new LinkedHashMap<>();      // what you have seen the AI play
    private SideboardPlanner.Plan aiPlan = SideboardPlanner.none();
    private Map<String, Integer> aiPlanSeen = Map.of();
    private SideboardPlanner.Plan humanPlan = SideboardPlanner.none();
    private Map<String, Integer> humanPlanSeen = Map.of();
    private final List<Map<String, Object>> matchGames = new ArrayList<>();
    private final Random rnd = new Random();

    public GameSession(Deck myDeck, Deck aiDeck, String format, Difficulty difficulty, File gamesDir, Learning learning) {
        this(myDeck, List.of(aiDeck), format, difficulty, gamesDir, learning);
    }

    public GameSession(Deck myDeck, List<Deck> aiDecks, String format, Difficulty difficulty, File gamesDir, Learning learning) {
        this.learning = learning;
        this.id = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneId.systemDefault()).format(Instant.now());
        this.myDeck = myDeck; this.aiDecks = List.copyOf(aiDecks); this.format = format; this.difficulty = difficulty; this.gamesDir = gamesDir;
    }

    public WebGuiGame gui() { return gui; }

    /** Best of 1 or 3 (two-player games only). */
    public GameSession bestOf(int n) { this.bestOf = (n >= 3 && aiDecks.size() == 1) ? 3 : 1; return this; }
    public int bestOf() { return bestOf; }

    /** The id of the game being played: the match id, plus "-g2"/"-g3" for later games of a match. */
    String gameId() { return bestOf == 1 || gamesDone == 0 ? id : id + "-g" + (gamesDone + 1); }
    public boolean isFinished() { return finished; }
    /** The last game's result while it's still on screen (between games of a match, or after the last one). */
    public Map<String, Object> lastResult() {
        Game g = game();
        return (g == null || g.isGameOver()) && !abandoned ? result : null;
    }

    public void start() {
        boolean commander = "Commander".equals(format);
        GameType type = commander ? GameType.Commander : GameType.Constructed;
        GameRules rules = new GameRules(type);
        rules.setGamesPerMatch(bestOf);
        rules.setAISideboardingEnabled(false);   // the portal sideboards for the AI (see prepareNextGame)
        rules.setAppliedVariants(EnumSet.of(type));

        // The AI search switch is a global preference that HostedMatch copies onto the game it creates.
        FModel.getPreferences().setPref(FPref.MATCH_AI_FLAT_MONTE_CARLO, difficulty.monteCarlo);
        FModel.getPreferences().setPref(FPref.UI_ENABLE_AI_CHEATS, false);

        playMyDeck = bestOf > 1 ? copy(myDeck) : myDeck;
        RegisteredPlayer human = commander ? RegisteredPlayer.forCommander(playMyDeck) : new RegisteredPlayer(playMyDeck);
        human.setPlayer(GamePlayerUtil.getGuiPlayer("You", 0, 0, false));
        List<RegisteredPlayer> players = new ArrayList<>(List.of(human));
        for (int i = 0; i < aiDecks.size(); i++) {
            Deck aiDeck = aiDecks.get(i);
            Deck play = bestOf > 1 ? copy(aiDeck) : aiDeck;
            playAiDecks.add(play);
            RegisteredPlayer ai = commander ? RegisteredPlayer.forCommander(play) : new RegisteredPlayer(play);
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

    private static Deck copy(Deck d) {
        Deck c = new Deck(d, d.getName());
        c.setName(d.getName());
        return c;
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
        if ("nextGame".equals(type)) { nextGame(); return; }
        if ("endMatch".equals(type)) { abandonMatch(); return; }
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
        forge.game.Match fm = match == null ? null : match.getMatch();
        int played = fm == null ? gamesDone + 1 : fm.getOutcomes().size();
        if (played <= gamesDone) return;              // already recorded (finishGame can fire twice)
        String gid = gameId();
        gamesDone = played;
        boolean matchOver = bestOf == 1 || abandoned || fm == null || fm.isMatchOver();
        if (matchOver) finished = true;
        try {
            GameView g = view();
            Map<String, Object> rec = new LinkedHashMap<>();
            rec.put("id", gid);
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
            @SuppressWarnings("unchecked") List<String> logLines = (List<String>) rec.getOrDefault("log", List.of());
            boolean youWon = "You".equals(String.valueOf(rec.get("winner")));
            if (bestOf > 1) {
                Map<String, Object> mi = new LinkedHashMap<>();
                mi.put("id", id); mi.put("game", played); mi.put("bestOf", bestOf);
                int you = 0, them = 0;
                for (var g0 : matchGames) if (Boolean.TRUE.equals(g0.get("youWon"))) you++; else if (!Boolean.TRUE.equals(g0.get("draw"))) them++;
                boolean draw = rec.get("winner") == null || "null".equals(String.valueOf(rec.get("winner")));
                if (youWon) you++; else if (!draw) them++;
                mi.put("score", you + "-" + them);
                mi.put("matchOver", matchOver);
                if (played > 1) {
                    mi.put("yourSideboard", planMap(humanPlan));
                    mi.put("opponentSideboard", planMap(aiPlan));
                }
                rec.put("match", mi);
                Map<String, Object> gsum = new LinkedHashMap<>();
                gsum.put("id", gid); gsum.put("game", played); gsum.put("youWon", youWon); gsum.put("draw", draw);
                gsum.put("turns", rec.getOrDefault("turns", 0));
                matchGames.add(gsum);
                rec.put("matchGames", new ArrayList<>(matchGames));
            }
            gamesDir.mkdirs();
            JSON.writeValue(new File(gamesDir, gid + ".json"), rec);
            Object winner = rec.get("winner");
            if (bestOf > 1) afterMatchGame(played, youWon, winner, logLines, matchOver);
            Map<String, Object> res = new LinkedHashMap<>();
            res.put("id", gid); res.put("winner", String.valueOf(winner)); res.put("turns", rec.getOrDefault("turns", 0));
            if (bestOf > 1) {
                res.put("matchId", id); res.put("game", played); res.put("bestOf", bestOf);
                res.put("score", ((Map<?, ?>) rec.get("match")).get("score")); res.put("matchOver", matchOver);
                res.put("games", new ArrayList<>(matchGames));
            }
            result = res;
            gui.send(Map.of("type", "gameOver", "result", result));
            if (learning != null && g != null && winner != null) {
                String w = String.valueOf(winner);
                boolean knockedOut = w.startsWith("Opponents (");
                for (int i = 0; i < aiDecks.size(); i++) {
                    // knocked out: every AI still in the game counts as having beaten you
                    boolean aiWon = aiDecks.size() == 1 ? !"You".equals(w)
                            : knockedOut ? !aiLost(aiNames.get(i)) : aiNames.get(i).equals(w);
                    learning.afterGame(aiDecks.get(i), myDeck, aiWon, gid, difficulty.name(), assignments.get(i).version(), new File(gamesDir, gid + ".json"), aiNames.get(i));
                }
            }
        } catch (Exception e) {
            e.printStackTrace();
        }
        // a fresh record for the next game of the match
        snapshots.clear(); decisions.clear();
        synchronized (this) { lastSnapshotTurn = -1; }
    }

    private static Map<String, Object> planMap(SideboardPlanner.Plan p) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("in", p.in()); m.put("out", p.out());
        if (!p.reasons().isEmpty()) m.put("reasons", p.reasons());
        m.put("source", p.source());
        return m;
    }

    // ------------------------------------------------------------------ best-of-3 sideboarding

    /** After a game of a match: learn how the sideboard plans did, then plan the AI's sideboarding for the next game. */
    private void afterMatchGame(int played, boolean youWon, Object winner, List<String> log, boolean matchOver) {
        boolean draw = winner == null || "null".equals(String.valueOf(winner));
        if (played > 1 && !draw) {
            if (learning != null) learning.recordSideboard(aiDecks.get(0), myDeck.getName(), aiPlanSeen, aiPlan, !youWon);
            // your own plan store: which of your sideboard plans won against this opponent
            File f = SideboardPlanner.userFile(gamesDir.getParentFile(), myDeck);
            var store = SideboardPlanner.loadStore(f);
            SideboardPlanner.record(store, SideboardPlanner.keys(aiDecks.get(0).getName(), humanPlanSeen), humanPlan, youWon);
            SideboardPlanner.saveStore(f, store);
        }
        SideboardPlanner.seenCards(log, "You").forEach((k, v) -> humanSeen.merge(k, v, Math::max));
        if (!aiNames.isEmpty()) SideboardPlanner.seenCards(log, aiNames.get(0)).forEach((k, v) -> aiSeen.merge(k, v, Math::max));
        if (matchOver) return;
        // the AI's plan for the next game, from what it has seen of your deck
        aiPlanSeen = new LinkedHashMap<>(humanSeen);
        Deck ai = aiDecks.get(0);
        if (learning != null) aiPlan = learning.sideboardPlan(ai, myDeck.getName(), aiPlanSeen, rnd);
        else {
            var main = SideboardPlanner.counts(ai.getMain());
            aiPlan = SideboardPlanner.heuristic(main, SideboardPlanner.counts(ai.has(DeckSection.Sideboard) ? ai.get(DeckSection.Sideboard) : null),
                    aiPlanSeen, SideboardPlanner.maxSwaps(main));
        }
        SideboardPlanner.apply(playAiDecks.get(0), ai, aiPlan);
    }

    /** Browser: start the next game of the match (the sideboarding dialog opens first). */
    public void nextGame() {
        if (finished || match == null || bestOf == 1) return;
        match.continueMatch();
    }

    /** Browser: stop the match early. */
    public void abandonMatch() {
        abandoned = true;
        if (!finished) {
            finished = true;
            gui.send(Map.of("type", "matchAbandoned"));
        }
    }

    /** What to suggest when you sideboard: your own best plan, else what the AI learned for this deck, else the heuristic. */
    Map<String, Object> humanSideboardAdvice(Map<String, Integer> main, Map<String, Integer> side) {
        Map<String, Object> m = new LinkedHashMap<>();
        Map<String, Integer> seen = new LinkedHashMap<>(aiSeen);
        String opp = aiDecks.get(0).getName();
        SideboardPlanner.Plan h = SideboardPlanner.heuristic(main, side, seen, SideboardPlanner.maxSwaps(main));
        int[] st = new int[2];
        SideboardPlanner.Plan best = h;
        String source = "Suggested from the cards your opponent showed";
        var store = SideboardPlanner.loadStore(SideboardPlanner.userFile(gamesDir.getParentFile(), myDeck));
        SideboardPlanner.Plan mine = SideboardPlanner.best(store, SideboardPlanner.keys(opp, seen), h, st);
        if (mine != h) { best = mine; source = "Your best plan so far against this opponent (won " + st[1] + " of " + st[0] + ")"; }
        else if (learning != null) {
            int[] s2 = new int[2];
            SideboardPlanner.Plan learned = learning.bestSideboardPlan(myDeck, opp, seen, s2);
            if (learned != h && s2[0] >= 3) { best = learned; source = "What the trainer learned for this deck (won " + s2[1] + " of " + s2[0] + " games after sideboarding)"; }
        }
        m.put("in", best.in()); m.put("out", best.out()); m.put("reasons", best.reasons()); m.put("source", source);
        m.put("opponentArchetype", SideboardPlanner.archetypeOf(seen));
        m.put("seen", seen.keySet());
        return m;
    }

    /** Records the plan you actually used for the coming game. */
    void humanSideboarded(Map<String, Integer> newMain) {
        humanPlan = SideboardPlanner.diff(SideboardPlanner.counts(myDeck.getMain()), newMain);
        humanPlanSeen = new LinkedHashMap<>(aiSeen);
    }

    int gamesDone() { return gamesDone; }
    Map<String, Integer> originalMain() { return SideboardPlanner.counts(myDeck.getMain()); }
    Map<String, Integer> originalSide() { return SideboardPlanner.counts(myDeck.has(DeckSection.Sideboard) ? myDeck.get(DeckSection.Sideboard) : null); }
    String matchScore() {
        int you = 0, them = 0;
        for (var g0 : matchGames) if (Boolean.TRUE.equals(g0.get("youWon"))) you++; else if (!Boolean.TRUE.equals(g0.get("draw"))) them++;
        return you + "-" + them;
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
