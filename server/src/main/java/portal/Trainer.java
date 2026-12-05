package portal;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import forge.ai.AiProfileUtil;
import forge.deck.Deck;
import forge.game.Game;
import forge.game.GameEndReason;
import forge.game.GameLogEntry;
import forge.game.GameRules;
import forge.game.GameType;
import forge.game.Match;
import forge.game.player.RegisteredPlayer;
import forge.gui.GuiBase;
import forge.model.FModel;
import forge.player.GamePlayerUtil;

import java.io.File;
import java.util.*;
import java.util.concurrent.TimeUnit;

/**
 * Offline pre-training (developer tool, not used by the running portal). Plays AI-vs-AI games so the built-in
 * learner can tune each deck before anyone plays it: the learning deck uses its current tuned profile, the opponent
 * a stock Forge profile, and every result goes through the same learning loop the portal uses after real games.
 *
 * Usage: Trainer <forge-gui dir> <output data dir> <decks.json> <games per deck> <shard> <shards> [timeout s] [bo3]
 * With "bo3" it plays best-of-3 matches instead (games = matches per deck): after each game both decks sideboard
 * against what the other showed, and the learning deck records how its sideboard plans did in games 2 and 3.
 * decks.json: [{"name":..., "format":..., "list":"4 Card\n...\nSideboard\n..."}]
 */
public final class Trainer {
    /** "dd/mm/yy" to a day number. */
    static long day(String s) {
        try {
            String[] p = s.split("/");
            return java.time.LocalDate.of(2000 + Integer.parseInt(p[2]), Integer.parseInt(p[1]), Integer.parseInt(p[0])).toEpochDay();
        } catch (Exception e) { return 0; }
    }

    public static void main(String[] a) throws Exception {
        File forgeGui = new File(a[0]);
        File data = new File(a[1]);
        File decksJson = new File(a[2]);
        int games = Integer.parseInt(a[3]);
        int shard = Integer.parseInt(a[4]), shards = Integer.parseInt(a[5]);
        int timeout = a.length > 6 ? Integer.parseInt(a[6]) : 150;
        boolean bo3 = a.length > 7 && a[7].equals("bo3");

        GuiBase.setInterface(new PortalGuiBase(forgeGui.getAbsolutePath()));
        FModel.initialize(null, null);
        data.mkdirs();
        Learning learning = new Learning(data, forgeGui);
        learning.installProfiles();
        Decks parser = new Decks(new File(data, "decks"));
        ObjectMapper json = new ObjectMapper();

        // load the deck pool, grouped by format
        Map<String, List<Deck>> byFormat = new LinkedHashMap<>();
        Map<Deck, Long> dates = new IdentityHashMap<>();
        List<Deck> all = new ArrayList<>();
        for (JsonNode n : json.readTree(decksJson)) {
            Decks.ImportResult r = parser.parse(n.path("name").asText(), n.path("list").asText());
            if (r.deck() == null || !r.unknown().isEmpty()) {
                System.out.println("skip " + n.path("name").asText() + " unknown cards " + (r.deck() == null ? "?" : r.unknown()));
                continue;
            }
            String fmt = n.path("format").asText();
            byFormat.computeIfAbsent(fmt, k -> new ArrayList<>()).add(r.deck());
            dates.put(r.deck(), day(n.path("date").asText()));
            all.add(r.deck());
        }
        Random rnd = new Random(1000 + shard);
        File games_ = new File(data, "training-games");
        games_.mkdirs();
        int idx = 0;
        for (var fe : byFormat.entrySet()) {
            List<Deck> pool = fe.getValue();
            for (Deck d : pool) {
                if (idx++ % shards != shard) continue;
                // sparring partners: same format, events within about a year (the metagame the deck was built for)
                List<Deck> era = new ArrayList<>();
                for (Deck o : fe.getValue()) if (o != d && Math.abs(dates.getOrDefault(o, 0L) - dates.getOrDefault(d, 0L)) <= 400) era.add(o);
                if (era.size() < 3) for (Deck o : fe.getValue()) if (o != d && !era.contains(o)) era.add(o);
                if (era.isEmpty()) continue;
                int wins = 0, played = 0;
                long t0 = System.currentTimeMillis();
                if (bo3) {
                    int[] r = matches(learning, d, era, games, timeout, rnd);
                    System.out.printf("[%s] %s: matches %d-%d, post-sideboard games %d-%d in %.0fs%n", fe.getKey(), d.getName(), r[0], r[1], r[2], r[3],
                            (System.currentTimeMillis() - t0) / 1000.0);
                    continue;
                }
                for (int g = 0; g < games; g++) {
                    Deck opp;
                    opp = era.get(rnd.nextInt(era.size()));
                    Learning.Assignment as = learning.profileFor(d, "Default", true);
                    String me = "Learner", them = "Sparring";
                    GameRules rules = new GameRules(GameType.Constructed);
                    rules.setGamesPerMatch(1);
                    List<RegisteredPlayer> players = new ArrayList<>();
                    RegisteredPlayer p1 = new RegisteredPlayer(d); p1.setPlayer(GamePlayerUtil.createAiPlayer(me, 0, as.profile()));
                    RegisteredPlayer p2 = new RegisteredPlayer(opp); p2.setPlayer(GamePlayerUtil.createAiPlayer(them, 1, "Default"));
                    players.add(p1); players.add(p2);
                    Match match = new Match(rules, players, "Training");
                    Game game = match.createGame();
                    game.setNoGUIUser();
                    boolean timedOut = false;
                    var exec = java.util.concurrent.Executors.newSingleThreadExecutor(r -> { Thread t = new Thread(r, "sim"); t.setDaemon(true); return t; });
                    var fut = exec.submit(() -> match.startGame(game));
                    try {
                        fut.get(timeout, TimeUnit.SECONDS);
                    } catch (java.util.concurrent.TimeoutException e) {
                        timedOut = true;
                        fut.cancel(true);
                    } catch (Throwable e) {
                        System.out.println("game error: " + e);
                        timedOut = true;
                    } finally {
                        if (!game.isGameOver()) game.setGameOver(GameEndReason.Draw);
                        exec.shutdownNow();
                    }
                    if (timedOut || game.getOutcome() == null || game.getOutcome().isDraw()) continue;
                    boolean won = game.getOutcome().getWinningLobbyPlayer() != null && me.equals(game.getOutcome().getWinningLobbyPlayer().getName());
                    played++; if (won) wins++;
                    // record shaped like a portal game record, so the learner reads it the same way
                    String id = "train-" + shard + "-" + System.nanoTime();
                    Map<String, Object> rec = new LinkedHashMap<>();
                    rec.put("id", id);
                    List<String> log = new ArrayList<>();
                    List<GameLogEntry> entries = new ArrayList<>(game.getGameLog().getLogEntries(null));
                    Collections.reverse(entries);
                    for (GameLogEntry e : entries) log.add(e.type().name() + ": " + e.message());
                    rec.put("log", log);
                    rec.put("turns", game.getPhaseHandler().getTurn());
                    File f = new File(games_, id + ".json");
                    json.writeValue(f, rec);
                    learning.afterGameNow(d, opp, won, id, as.version(), f, me);
                    f.delete();
                }
                System.out.printf("[%s] %s: %d-%d in %.0fs, now tuning v%d%n", fe.getKey(), d.getName(), wins, played - wins,
                        (System.currentTimeMillis() - t0) / 1000.0, learning.profileFor(d, "Default", false).version());
            }
        }
        System.out.println("done");
        System.exit(0);
    }

    record Result(boolean firstWon, List<String> log) {}

    /** One AI-vs-AI game; null if it timed out or was a draw. */
    static Result play(Deck a, String profA, Deck b, String profB, int timeout) {
        GameRules rules = new GameRules(GameType.Constructed);
        rules.setGamesPerMatch(1);
        List<RegisteredPlayer> players = new ArrayList<>();
        RegisteredPlayer p1 = new RegisteredPlayer(a); p1.setPlayer(GamePlayerUtil.createAiPlayer("Learner", 0, profA));
        RegisteredPlayer p2 = new RegisteredPlayer(b); p2.setPlayer(GamePlayerUtil.createAiPlayer("Sparring", 1, profB));
        players.add(p1); players.add(p2);
        Match match = new Match(rules, players, "Training");
        Game game = match.createGame();
        game.setNoGUIUser();
        boolean bad = false;
        var exec = java.util.concurrent.Executors.newSingleThreadExecutor(r -> { Thread t = new Thread(r, "sim"); t.setDaemon(true); return t; });
        var fut = exec.submit(() -> match.startGame(game));
        try { fut.get(timeout, TimeUnit.SECONDS); }
        catch (java.util.concurrent.TimeoutException e) { bad = true; fut.cancel(true); }
        catch (Throwable e) { System.out.println("game error: " + e); bad = true; }
        finally { if (!game.isGameOver()) game.setGameOver(GameEndReason.Draw); exec.shutdownNow(); }
        if (bad || game.getOutcome() == null || game.getOutcome().isDraw()) return null;
        boolean won = game.getOutcome().getWinningLobbyPlayer() != null && "Learner".equals(game.getOutcome().getWinningLobbyPlayer().getName());
        List<String> log = new ArrayList<>();
        List<GameLogEntry> entries = new ArrayList<>(game.getGameLog().getLogEntries(null));
        Collections.reverse(entries);
        for (GameLogEntry e : entries) log.add(e.type().name() + ": " + e.message());
        return new Result(won, log);
    }

    /** Best-of-3 matches for deck {@code d}: returns {matches won, lost, post-sideboard games won, lost}. */
    static int[] matches(Learning learning, Deck d, List<Deck> era, int n, int timeout, Random rnd) {
        int[] r = new int[4];
        String profD = learning.profileFor(d, "Default", true).profile();
        for (int m = 0; m < n; m++) {
            Deck opp = era.get(rnd.nextInt(era.size()));
            String profO = learning.profileFor(opp, "Default", true).profile();
            Deck playD = new Deck(d, d.getName()), playO = new Deck(opp, opp.getName());
            Map<String, Integer> seenO = new LinkedHashMap<>(), seenD = new LinkedHashMap<>();
            SideboardPlanner.Plan planD = SideboardPlanner.none();
            Map<String, Integer> planSeen = Map.of();
            int wd = 0, wo = 0, tries = 0;
            while (wd < 2 && wo < 2 && tries++ < 5) {
                Result g = play(playD, profD, playO, profO, timeout);
                if (g == null) continue;
                boolean post = wd + wo > 0;
                if (g.firstWon()) wd++; else wo++;
                if (post) {
                    learning.recordSideboard(d, opp.getName(), planSeen, planD, g.firstWon());
                    r[g.firstWon() ? 2 : 3]++;
                }
                SideboardPlanner.seenCards(g.log(), "Sparring").forEach((k, v) -> seenO.merge(k, v, Math::max));
                SideboardPlanner.seenCards(g.log(), "Learner").forEach((k, v) -> seenD.merge(k, v, Math::max));
                if (wd >= 2 || wo >= 2) break;
                // both sides sideboard for the next game: the learner explores, the sparring deck uses its best known plan
                planSeen = new LinkedHashMap<>(seenO);
                planD = learning.sideboardPlan(d, opp.getName(), planSeen, rnd);
                SideboardPlanner.apply(playD, d, planD);
                SideboardPlanner.apply(playO, opp, learning.bestSideboardPlan(opp, d.getName(), seenD, null));
            }
            if (wd >= 2) r[0]++; else if (wo >= 2) r[1]++;
        }
        return r;
    }
}
