package portal;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.File;
import java.util.*;

/** Win/loss records for your decks, built from the saved game records in data/games. */
public final class Stats {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final File gamesDir;

    public Stats(File gamesDir) { this.gamesDir = gamesDir; }

    record Game(String deck, String opponent, String difficulty, String format, boolean won, int turns, String id) {}

    private List<Game> games() {
        List<Game> out = new ArrayList<>();
        File[] files = gamesDir.listFiles((d, n) -> n.endsWith(".json"));
        if (files == null) return out;
        for (File f : files) {
            try {
                JsonNode n = JSON.readTree(f);
                String winner = n.path("winner").asText("");
                if (winner.isEmpty() || "null".equals(winner)) continue; // unfinished / draw
                out.add(new Game(n.path("playerDeck").path("name").asText(), archetype(n.path("opponentDeck").path("name").asText()),
                        n.path("difficulty").asText(), n.path("format").asText() + (n.path("players").asInt(2) > 2 ? " (" + n.path("players").asInt() + "-player)" : ""), "You".equals(winner), n.path("turns").asInt(), n.path("id").asText()));
            } catch (Exception ignored) { }
        }
        out.sort(Comparator.comparing(Game::id));
        return out;
    }

    /** Tournament decks are named "Archetype (date place)"; group them by archetype. */
    static String archetype(String name) { return name.replaceFirst("\\s*\\(\\d{4}-\\d{2}-\\d{2}[^)]*\\)\\s*$", ""); }

    private static Map<String, Object> record(List<Game> gs) {
        int w = (int) gs.stream().filter(Game::won).count();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("wins", w); m.put("losses", gs.size() - w); m.put("games", gs.size());
        m.put("winRate", gs.isEmpty() ? null : Math.round(100.0 * w / gs.size()));
        return m;
    }

    private static List<Map<String, Object>> breakdown(List<Game> gs, java.util.function.Function<Game, String> by) {
        Map<String, List<Game>> groups = new TreeMap<>();
        for (Game g : gs) groups.computeIfAbsent(by.apply(g), k -> new ArrayList<>()).add(g);
        List<Map<String, Object>> out = new ArrayList<>();
        groups.forEach((k, v) -> { Map<String, Object> m = new LinkedHashMap<>(); m.put("name", k); m.putAll(record(v)); out.add(m); });
        out.sort(Comparator.comparing(m -> -((Integer) m.get("games"))));
        return out;
    }

    /** Record per deck: { deckName -> {wins, losses, games, winRate} }. */
    public Map<String, Map<String, Object>> summaryByDeck() {
        Map<String, List<Game>> by = new HashMap<>();
        for (Game g : games()) by.computeIfAbsent(g.deck(), k -> new ArrayList<>()).add(g);
        Map<String, Map<String, Object>> out = new HashMap<>();
        by.forEach((k, v) -> out.put(k, record(v)));
        return out;
    }

    /** Full breakdown for one deck: overall, by difficulty, by opponent archetype, by format, last 10 results. */
    public Map<String, Object> forDeck(String deck) {
        List<Game> gs = games().stream().filter(g -> g.deck().equals(deck)).toList();
        Map<String, Object> m = new LinkedHashMap<>(record(gs));
        m.put("byDifficulty", breakdown(gs, Game::difficulty));
        m.put("byOpponent", breakdown(gs, Game::opponent));
        m.put("byFormat", breakdown(gs, Game::format));
        List<String> recent = new ArrayList<>();
        for (int i = gs.size() - 1; i >= 0 && recent.size() < 10; i--) recent.add(gs.get(i).won() ? "W" : "L");
        m.put("recent", recent); // newest first
        return m;
    }
}
