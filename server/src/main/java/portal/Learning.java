package portal;

import com.anthropic.core.JsonValue;
import com.anthropic.models.beta.messages.BetaJsonOutputFormat;
import com.anthropic.models.beta.messages.BetaMessage;
import com.anthropic.models.beta.messages.BetaOutputConfig;
import com.anthropic.models.beta.messages.MessageCreateParams;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import forge.ai.AiProfileUtil;
import forge.deck.Deck;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * How the AI gets better with a deck over time.
 *
 * For every deck the AI pilots we keep a "brain" in data/learning/{key}/: its results, a playbook Claude writes
 * (game plan, mulligans, key cards, matchup notes) and a set of Forge AI profile settings Claude tunes for the
 * deck (how aggressively to attack, what to counter, when to hold tricks...). Forge's AI does the rules-level
 * play; the tuned profile changes its style. Every tuning is versioned with its own win/loss record, and a
 * version that does clearly worse than an earlier one is rolled back before Claude proposes the next one.
 */
public final class Learning {
    private static final ObjectMapper JSON = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);

    /** The profile settings Claude may tune, with allowed values and what they do. */
    record Knob(String name, String kind, int min, int max, String help) {}
    static final List<Knob> KNOBS = List.of(
            new Knob("PLAY_AGGRO", "bool", 0, 0, "Play all-out aggro: attack into possible trades whenever it can."),
            new Knob("CHANCE_TO_ATTACK_INTO_TRADE", "int", 0, 100, "% chance to attack into a likely trade when not playing all-out aggro."),
            new Knob("ATTACK_INTO_TRADE_WHEN_TAPPED_OUT", "bool", 0, 0, "Also attack into trades when tapped out (no bluff possible)."),
            new Knob("CHANCE_TO_ATKTRADE_WHEN_OPP_HAS_MANA", "int", 0, 100, "% chance to attack into trades when the opponent has mana open for tricks."),
            new Knob("TRY_TO_AVOID_ATTACKING_INTO_CERTAIN_BLOCK", "bool", 0, 0, "Avoid attacks that will certainly be blocked unprofitably."),
            new Knob("TRY_TO_HOLD_COMBAT_TRICKS_UNTIL_BLOCK", "bool", 0, 0, "Hold pump spells/tricks until blockers are declared."),
            new Knob("CHANCE_TO_HOLD_COMBAT_TRICKS_UNTIL_BLOCK", "int", 0, 100, "% chance to hold a trick until blocks."),
            new Knob("MIN_CHANCE_TO_RANDOMLY_TRADE_ON_BLOCK", "int", 0, 100, "Lower bound % to accept an even trade when blocking."),
            new Knob("MAX_CHANCE_TO_RANDOMLY_TRADE_ON_BLOCK", "int", 0, 100, "Upper bound % to accept an even trade when blocking."),
            new Knob("RESERVE_MANA_FOR_MAIN2_CHANCE", "int", 0, 100, "% chance to keep mana for the second main phase (play spells after combat)."),
            new Knob("HOLD_LAND_DROP_FOR_MAIN2_IF_UNUSED", "int", 0, 100, "% chance to hold the land drop until main 2 when it isn't needed (hides information)."),
            new Knob("MULLIGAN_THRESHOLD", "int", 3, 6, "Hand size at which it stops mulliganing."),
            new Knob("MIN_SPELL_CMC_TO_COUNTER", "int", 0, 6, "Don't counter spells cheaper than this."),
            new Knob("CHANCE_TO_COUNTER_CMC_1", "int", 0, 100, "% chance to counter a mana value 1 spell."),
            new Knob("CHANCE_TO_COUNTER_CMC_2", "int", 0, 100, "% chance to counter a mana value 2 spell."),
            new Knob("CHANCE_TO_COUNTER_CMC_3", "int", 0, 100, "% chance to counter a mana value 3 spell."),
            new Knob("ALWAYS_COUNTER_OTHER_COUNTERSPELLS", "bool", 0, 0, "Always counter counterspells."),
            new Knob("ALWAYS_COUNTER_DAMAGE_SPELLS", "bool", 0, 0, "Always counter burn."),
            new Knob("ALWAYS_COUNTER_REMOVAL_SPELLS", "bool", 0, 0, "Always counter removal."),
            new Knob("ALWAYS_COUNTER_PUMP_SPELLS", "bool", 0, 0, "Always counter pump spells."),
            new Knob("ALWAYS_COUNTER_AURAS", "bool", 0, 0, "Always counter auras."),
            new Knob("ALWAYS_COUNTER_SPELLS_FROM_NAMED_CARDS", "names", 0, 0, "Exact card names, separated by ';', that it should always counter (key threats it has met)."),
            new Knob("CHANCE_TO_CHAIN_TWO_DAMAGE_SPELLS", "int", 0, 100, "% chance to fire two burn spells in a row at the same target."),
            new Knob("HOLD_X_DAMAGE_SPELLS_THRESHOLD", "int", 1, 10, "Hold X burn spells until they can deal at least this much."),
            new Knob("ACTIVELY_DESTROY_ARTS_AND_NONAURA_ENCHS", "bool", 0, 0, "Use removal on artifacts/enchantments proactively."),
            new Knob("TOKEN_GENERATION_ABILITY_CHANCE", "int", 0, 100, "% chance to use token-making abilities when available."),
            new Knob("USE_BERSERK_AGGRESSIVELY", "bool", 0, 0, "Use Berserk-style effects aggressively."),
            new Knob("AI_IN_DANGER_THRESHOLD", "int", 2, 10, "Life at which it starts playing defensively."),
            new Knob("AI_IN_DANGER_MAX_THRESHOLD", "int", 2, 14, "Upper life bound for the defensive mode (randomised between the two)."),
            new Knob("FLASH_CHANCE_TO_CAST_FOR_ETB_BEFORE_MAIN1", "int", 0, 100, "% chance to cast flash creatures in the opponent's turn for value."),
            new Knob("FLASH_CHANCE_TO_RESPOND_TO_STACK_WITH_ETB", "int", 0, 100, "% chance to flash in a creature in response to a spell."));
    private static final Map<String, Knob> KNOB_BY_NAME = new LinkedHashMap<>();
    static { for (Knob k : KNOBS) KNOB_BY_NAME.put(k.name(), k); }

    private final File dir;
    private final File profilesDir;
    private final File forgeAiDir;
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "learning"); t.setDaemon(true); return t;
    });
    private volatile boolean enabled = true;
    /** "builtin" (free, runs locally) or "claude" (uses the Anthropic API). */
    private volatile String engine = "builtin";
    private final File settingsFile;
    private final Map<String, String> status = Collections.synchronizedMap(new HashMap<>());

    public Learning(File dataDir, File forgeGuiDir) {
        this.dir = new File(dataDir, "learning");
        this.profilesDir = new File(dataDir, "ai-profiles");
        this.forgeAiDir = new File(forgeGuiDir, "res/ai");
        dir.mkdirs();
        settingsFile = new File(dataDir, "settings.json");
        try {
            if (settingsFile.exists()) {
                JsonNode st = JSON.readTree(settingsFile);
                enabled = st.path("learning").asBoolean(true);
                engine = "claude".equals(st.path("engine").asText()) ? "claude" : "builtin";
            }
        } catch (Exception ignored) { }
    }

    public boolean isEnabled() { return enabled; }
    public void setEnabled(boolean on, File dataDir) { enabled = on; saveSettings(); }
    public String engine() { return engine; }
    public void setEngine(String e) { engine = "claude".equals(e) ? "claude" : "builtin"; saveSettings(); }
    /** True when an Anthropic API key is configured, so the Claude engine can be offered. */
    public static boolean hasApiKey() {
        String k = System.getenv("ANTHROPIC_API_KEY");
        return k != null && !k.isBlank();
    }
    public boolean useClaude() { return "claude".equals(engine) && hasApiKey(); }
    private void saveSettings() {
        try { JSON.writeValue(settingsFile, Map.of("learning", enabled, "engine", engine)); } catch (Exception ignored) { }
    }

    /**
     * Copies pre-trained deck brains shipped with the portal (seed/learning/{key}) into the data folder, for decks
     * that have no brain yet. Existing brains (your own games) are never overwritten.
     */
    public void seed(File seedDir) {
        File[] keys = seedDir.listFiles(File::isDirectory);
        if (keys == null) return;
        int n = 0, upgraded = 0;
        for (File k : keys) {
            File target = new File(dir, k.getName());
            File existing = new File(target, "brain.json");
            if (existing.exists()) {
                // already installed: add sideboard plans learned in later training, without touching your own games
                try {
                    JsonNode seedBrain = JSON.readTree(new File(k, "brain.json"));
                    ObjectNode mine = (ObjectNode) JSON.readTree(existing);
                    if (seedBrain.has("sideboard") && !mine.has("sideboard")) {
                        mine.set("sideboard", seedBrain.get("sideboard"));
                        JSON.writeValue(existing, mine);
                        upgraded++;
                    }
                } catch (Exception ignored) { }
                continue;
            }
            target.mkdirs();
            File[] files = k.listFiles();
            if (files != null) for (File f : files) {
                try { Files.copy(f.toPath(), new File(target, f.getName()).toPath()); } catch (Exception ignored) { }
            }
            n++;
        }
        if (n > 0) System.out.println("Installed pre-trained AI knowledge for " + n + " decks");
        if (upgraded > 0) System.out.println("Added learned sideboard plans to " + upgraded + " decks");
    }

    /** Copies Forge's stock profiles into our own profile folder (where tuned ones are added) and loads them. */
    public void installProfiles() throws Exception {
        profilesDir.mkdirs();
        File[] stock = forgeAiDir.listFiles((d, n) -> n.endsWith(".ai"));
        if (stock != null) for (File f : stock) Files.copy(f.toPath(), new File(profilesDir, f.getName()).toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        AiProfileUtil.loadAllProfiles(profilesDir.getAbsolutePath());
    }

    // ------------------------------------------------------------------ deck identity & storage

    public static String key(Deck d) {
        List<String> lines = new ArrayList<>();
        for (var e : d.getMain()) lines.add(e.getValue() + " " + e.getKey().getName());
        Collections.sort(lines);
        try {
            byte[] h = MessageDigest.getInstance("SHA-1").digest(String.join("\n", lines).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(h).substring(0, 12);
        } catch (Exception e) { throw new IllegalStateException(e); }
    }

    /** Same as key(Deck), from name → count. */
    static String keyOfList(Map<String, Integer> main) {
        List<String> lines = new ArrayList<>();
        main.forEach((k, v) -> lines.add(v + " " + k));
        Collections.sort(lines);
        try {
            byte[] h = MessageDigest.getInstance("SHA-1").digest(String.join("\n", lines).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(h).substring(0, 12);
        } catch (Exception e) { throw new IllegalStateException(e); }
    }

    private File brainFile(String key) { return new File(dir, key + "/brain.json"); }
    private File playbookFile(String key) { return new File(dir, key + "/playbook.md"); }

    private synchronized ObjectNode load(Deck d) {
        String key = key(d);
        File f = brainFile(key);
        try {
            if (f.exists()) return (ObjectNode) JSON.readTree(f);
        } catch (Exception e) { System.err.println("Unreadable " + f + ": " + e); }
        ObjectNode b = JSON.createObjectNode();
        b.put("key", key);
        b.put("name", d.getName());
        b.put("archetype", "");
        ArrayNode list = b.putArray("decklist");
        GameSession.deckList(d).forEach((section, cards) -> {
            if (cards instanceof List<?> l) for (Object c : l) list.add(("main".equals(section) ? "" : section + ": ") + c);
        });
        b.putArray("games");
        ArrayNode versions = b.putArray("tunings");
        ObjectNode v0 = versions.addObject();
        v0.put("version", 0); v0.putObject("overrides"); v0.put("rationale", "Forge's stock settings for the chosen difficulty.");
        b.put("current", 0);
        return b;
    }

    private synchronized void save(ObjectNode b) {
        File f = brainFile(b.path("key").asText());
        f.getParentFile().mkdirs();
        try { JSON.writeValue(f, b); } catch (Exception e) { e.printStackTrace(); }
    }

    private static ObjectNode version(ObjectNode b, int v) {
        for (JsonNode n : b.withArray("tunings")) if (n.path("version").asInt() == v) return (ObjectNode) n;
        return (ObjectNode) b.withArray("tunings").get(0);
    }

    // ------------------------------------------------------------------ using what was learned

    public record Assignment(String profile, int version) {}

    /** The AI profile to use for this deck: the difficulty's stock profile plus the deck's current tuning. */
    public synchronized Assignment profileFor(Deck d, String baseProfile, boolean tune) {
        ObjectNode b = load(d);
        int v = b.path("current").asInt(0);
        JsonNode overrides = version(b, v).path("overrides");
        if (!tune || v == 0 || overrides.isEmpty()) return new Assignment(baseProfile, v);
        String name = baseProfile + "-" + b.path("key").asText() + "-v" + v;
        File out = new File(profilesDir, name + ".ai");
        try {
            if (!out.exists()) {
                List<String> lines = new ArrayList<>(Files.readAllLines(new File(profilesDir, baseProfile + ".ai").toPath()));
                Set<String> set = new HashSet<>();
                overrides.fieldNames().forEachRemaining(set::add);
                lines.removeIf(l -> { int i = l.indexOf('='); return i > 0 && set.contains(l.substring(0, i).trim()); });
                lines.add("");
                lines.add("# Tuned by MTG Portal for deck " + b.path("name").asText() + " (version " + v + ")");
                overrides.fields().forEachRemaining(e -> lines.add(e.getKey() + "=" + e.getValue().asText()));
                Files.write(out.toPath(), lines);
                AiProfileUtil.loadAllProfiles(profilesDir.getAbsolutePath());
            }
            return new Assignment(name, v);
        } catch (Exception e) {
            System.err.println("Could not build tuned profile: " + e);
            return new Assignment(baseProfile, 0);
        }
    }

    public String playbook(Deck d) {
        File f = playbookFile(key(d));
        try { return f.exists() ? Files.readString(f.toPath()) : null; } catch (Exception e) { return null; }
    }

    // ------------------------------------------------------------------ learning from results

    /** Records a finished game for a deck the AI piloted, then (if enabled) lets Claude update the playbook and tuning. */
    public void afterGame(Deck aiDeck, Deck opponentDeck, boolean aiWon, String gameId, String difficulty, int tuningVersion, File gameRecord) {
        afterGame(aiDeck, opponentDeck, aiWon, gameId, difficulty, tuningVersion, gameRecord, null);
    }

    public void afterGame(Deck aiDeck, Deck opponentDeck, boolean aiWon, String gameId, String difficulty, int tuningVersion, File gameRecord, String aiName) {
        synchronized (this) {
            ObjectNode b = load(aiDeck);
            ObjectNode g = b.withArray("games").addObject();
            g.put("id", gameId); g.put("date", Instant.now().toString()); g.put("won", aiWon);
            g.put("difficulty", difficulty); g.put("opponentDeck", opponentDeck.getName()); g.put("tuningVersion", tuningVersion);
            if (aiName != null) g.put("aiName", aiName);
            save(b);
        }
        if (enabled) worker.execute(() -> study(aiDeck, gameRecord));
    }

    /** Same as afterGame, but learns right away on the calling thread (used by the offline Trainer). */
    void afterGameNow(Deck aiDeck, Deck opponentDeck, boolean aiWon, String gameId, int tuningVersion, File gameRecord, String aiName) {
        synchronized (this) {
            ObjectNode b = load(aiDeck);
            ObjectNode g = b.withArray("games").addObject();
            g.put("id", gameId); g.put("date", Instant.now().toString()); g.put("won", aiWon);
            g.put("difficulty", "TRAINING"); g.put("opponentDeck", opponentDeck.getName()); g.put("tuningVersion", tuningVersion);
            g.put("aiName", aiName);
            save(b);
        }
        studyLocal(aiDeck, gameRecord);
    }

    File brainDir(Deck d) { return brainFile(key(d)).getParentFile(); }

    // ------------------------------------------------------------------ best-of-3 sideboarding

    /** The plan the AI will try for its deck after seeing {@code oppSeen} (cards the opponent showed in earlier games). */
    public synchronized SideboardPlanner.Plan sideboardPlan(Deck aiDeck, String opponentDeckName, Map<String, Integer> oppSeen, Random rnd) {
        Map<String, Integer> main = SideboardPlanner.counts(aiDeck.getMain());
        Map<String, Integer> side = SideboardPlanner.counts(aiDeck.has(forge.deck.DeckSection.Sideboard) ? aiDeck.get(forge.deck.DeckSection.Sideboard) : null);
        SideboardPlanner.Plan h = SideboardPlanner.heuristic(main, side, oppSeen, SideboardPlanner.maxSwaps(main));
        ObjectNode b = load(aiDeck);
        return SideboardPlanner.choose(b.with("sideboard"), SideboardPlanner.keys(opponentDeckName, oppSeen), h, side, rnd);
    }

    /** The best plan the brain knows (used to advise a human playing this deck). */
    public synchronized SideboardPlanner.Plan bestSideboardPlan(Deck deck, String opponentDeckName, Map<String, Integer> oppSeen, int[] stats) {
        Map<String, Integer> main = SideboardPlanner.counts(deck.getMain());
        Map<String, Integer> side = SideboardPlanner.counts(deck.has(forge.deck.DeckSection.Sideboard) ? deck.get(forge.deck.DeckSection.Sideboard) : null);
        SideboardPlanner.Plan h = SideboardPlanner.heuristic(main, side, oppSeen, SideboardPlanner.maxSwaps(main));
        File f = brainFile(key(deck));
        if (!f.exists()) return h;
        ObjectNode b = load(deck);
        if (!b.has("sideboard")) return h;
        return SideboardPlanner.best(b.with("sideboard"), SideboardPlanner.keys(opponentDeckName, oppSeen), h, stats);
    }

    /** Records how a sideboard plan did in a post-sideboard game. */
    public synchronized void recordSideboard(Deck aiDeck, String opponentDeckName, Map<String, Integer> oppSeen, SideboardPlanner.Plan plan, boolean won) {
        ObjectNode b = load(aiDeck);
        SideboardPlanner.record(b.with("sideboard"), SideboardPlanner.keys(opponentDeckName, oppSeen), plan, won);
        save(b);
    }

    /** Lines describing the best learned sideboard plans of a deck (for playbooks and the knowledge view). */
    public synchronized List<String> sideboardSummary(Deck d) {
        File f = brainFile(key(d));
        if (!f.exists()) return List.of();
        ObjectNode b = load(d);
        return b.has("sideboard") ? SideboardPlanner.summary(b.with("sideboard")) : List.of();
    }

    /** Asks Claude to study a deck (and optionally its latest game) and update the playbook and tuning. */
    public void studyAsync(Deck d) { worker.execute(() -> study(d, null)); }

    public String status(Deck d) { return status.get(key(d)); }

    private void study(Deck d, File gameRecord) {
        if (!useClaude()) { studyLocal(d, gameRecord); return; }
        String key = key(d);
        status.put(key, "studying");
        try {
            ObjectNode b;
            String rollback = null;
            synchronized (this) {
                b = load(d);
                rollback = maybeRollBack(b);
                save(b);
            }
            String prompt = buildPrompt(b, d, gameRecord, rollback);
            Map<String, Object> schema = schema();
            MessageCreateParams params = MessageCreateParams.builder()
                    .model(ClaudeClient.MODEL)
                    .maxTokens(16000L)
                    .system(SYSTEM)
                    .outputConfig(BetaOutputConfig.builder()
                            .effort(BetaOutputConfig.Effort.MEDIUM)
                            .format(BetaJsonOutputFormat.builder()
                                    .type(JsonValue.from("json_schema"))
                                    .schema(BetaJsonOutputFormat.Schema.builder().putAllAdditionalProperties(toJsonValues(schema)).build())
                                    .build())
                            .build())
                    .addBeta("server-side-fallback-2026-07-01")
                    .putAdditionalBodyProperty("fallbacks", JsonValue.from("default"))
                    .addUserMessage(prompt)
                    .build();
            BetaMessage msg = ClaudeClient.get().beta().messages().create(params);
            StringBuilder text = new StringBuilder();
            msg.content().forEach(c -> c.text().ifPresent(t -> text.append(t.text())));
            String reason = msg.stopReason().map(Object::toString).orElse("");
            if (!"end_turn".equals(reason)) throw new IllegalStateException("Claude stopped early (" + reason + ")");
            apply(d, JSON.readTree(text.toString()));
            status.put(key, "updated " + Instant.now());
        } catch (Exception e) {
            System.err.println("Deck study failed: " + e);
            status.put(key, "error: " + ClaudeClient.friendlyError(e));
        }
    }

    /** The free, built-in engine: see {@link LocalLearner}. */
    private void studyLocal(Deck d, File gameRecord) {
        String key = key(d);
        status.put(key, "studying");
        try {
            ObjectNode out;
            synchronized (this) {
                ObjectNode b = load(d);
                String rollback = maybeRollBack(b);
                LocalLearner.Profile p = LocalLearner.analyse(d);
                if (gameRecord != null && gameRecord.exists()) LocalLearner.absorbGame(b, JSON.readTree(gameRecord), p);
                Map<Integer, int[]> rec = new HashMap<>();
                for (JsonNode g : b.withArray("games")) {
                    int[] r = rec.computeIfAbsent(g.path("tuningVersion").asInt(0), k -> new int[2]);
                    r[0]++; if (g.path("won").asBoolean()) r[1]++;
                }
                int cur = b.path("current").asInt(0);
                Map<String, String> curOverrides = new LinkedHashMap<>();
                version(b, cur).path("overrides").fields().forEachRemaining(f -> curOverrides.put(f.getKey(), f.getValue().asText()));
                out = LocalLearner.decide(b, p, rollback, KNOB_BY_NAME, rec, cur, curOverrides, new Random());
                save(b);
            }
            apply(d, out);
            status.put(key, "updated " + Instant.now());
        } catch (Exception e) {
            e.printStackTrace();
            status.put(key, "error: " + e.getMessage());
        }
    }

    /** If the current tuning has done clearly worse than an earlier one over enough games, go back to the better one. */
    private String maybeRollBack(ObjectNode b) {
        int cur = b.path("current").asInt(0);
        Map<Integer, int[]> rec = new HashMap<>();
        for (JsonNode g : b.withArray("games")) {
            int[] r = rec.computeIfAbsent(g.path("tuningVersion").asInt(0), k -> new int[2]);
            r[0]++; if (g.path("won").asBoolean()) r[1]++;
        }
        int[] c = rec.getOrDefault(cur, new int[2]);
        if (c[0] < 4) return null;
        double curRate = (double) c[1] / c[0];
        int best = cur; double bestRate = curRate;
        for (var e : rec.entrySet()) {
            int[] r = e.getValue();
            if (r[0] >= 4 && (double) r[1] / r[0] > bestRate + 0.15) { best = e.getKey(); bestRate = (double) r[1] / r[0]; }
        }
        if (best == cur) return null;
        b.put("current", best);
        return String.format("Tuning v%d won %d of %d games, clearly worse than v%d (%.0f%%), so it was rolled back to v%d.",
                cur, c[1], c[0], best, bestRate * 100, best);
    }

    private synchronized void apply(Deck d, JsonNode out) throws Exception {
        ObjectNode b = load(d);
        String archetype = out.path("archetype").asText("").trim();
        if (!archetype.isEmpty()) b.put("archetype", archetype);
        String playbook = out.path("playbook").asText("").trim();
        if (!playbook.isEmpty()) {
            File f = playbookFile(b.path("key").asText());
            f.getParentFile().mkdirs();
            Files.writeString(f.toPath(), playbook);
        }
        ObjectNode overrides = JSON.createObjectNode();
        for (JsonNode t : out.path("tuning")) {
            Knob k = KNOB_BY_NAME.get(t.path("name").asText());
            if (k == null) continue;
            String v = t.path("value").asText("").trim();
            switch (k.kind()) {
                case "bool" -> { if (v.equalsIgnoreCase("true") || v.equalsIgnoreCase("false")) overrides.put(k.name(), v.toLowerCase(Locale.ROOT)); }
                case "int" -> { try { int n = Integer.parseInt(v); overrides.put(k.name(), String.valueOf(Math.max(k.min(), Math.min(k.max(), n)))); } catch (NumberFormatException ignored) { } }
                default -> overrides.put(k.name(), v.replaceAll("[\\r\\n=]", " "));
            }
        }
        JsonNode cur = version(b, b.path("current").asInt(0)).path("overrides");
        if (!overrides.equals(cur)) {
            int next = 0;
            for (JsonNode n : b.withArray("tunings")) next = Math.max(next, n.path("version").asInt() + 1);
            ObjectNode v = b.withArray("tunings").addObject();
            v.put("version", next);
            v.set("overrides", overrides);
            v.put("rationale", out.path("rationale").asText(""));
            v.put("created", Instant.now().toString());
            b.put("current", next);
        }
        save(b);
    }

    // ------------------------------------------------------------------ prompt

    private static final String SYSTEM = """
            You are the strategy brain behind a Forge AI opponent in a Magic: The Gathering practice app. Forge's AI \
            already plays legal Magic and makes moment-to-moment decisions; you shape how it plays a specific deck by \
            (1) writing a concise playbook for the deck and (2) choosing values for a whitelisted set of Forge AI \
            profile settings. The settings apply on top of the difficulty's stock profile, so only include settings you \
            want to change from the stock value, and keep the list focused (usually 3 to 10 settings).

            Base your choices on how the deck actually wins: aggro decks should attack into trades and chain burn; \
            control decks should counter the threats that matter, hold tricks and play defensively; combo decks should \
            protect their pieces. When game results are available, learn from them: what lost games, which opposing \
            cards were the problem (good candidates for ALWAYS_COUNTER_SPELLS_FROM_NAMED_CARDS if the deck has \
            counterspells), and whether earlier tuning versions did better. Change things gradually; do not swing every \
            setting at once after a single game.

            The playbook is Markdown under about 400 words with these sections: ## Game plan, ## Mulligans, \
            ## Key cards and sequencing, ## Matchup notes (only from games actually played; say so if none yet). \
            It is shown to the human player, so write it as advice for someone piloting the deck.""";

    private String buildPrompt(ObjectNode b, Deck d, File gameRecord, String rollback) throws Exception {
        StringBuilder sb = new StringBuilder();
        sb.append("Deck: ").append(b.path("name").asText()).append("\n");
        if (!b.path("archetype").asText().isEmpty()) sb.append("Archetype (your earlier label): ").append(b.path("archetype").asText()).append("\n");
        sb.append("\n<decklist>\n");
        for (JsonNode l : b.withArray("decklist")) sb.append(l.asText()).append("\n");
        sb.append("</decklist>\n\n<tunable_settings>\n");
        for (Knob k : KNOBS) {
            String range = switch (k.kind()) { case "bool" -> "true/false"; case "int" -> k.min() + "-" + k.max(); default -> "card names separated by ';'"; };
            sb.append(k.name()).append(" (").append(range).append(", Forge default ")
              .append(forge.ai.AiProps.valueOf(k.name()).getDefault().isEmpty() ? "empty" : forge.ai.AiProps.valueOf(k.name()).getDefault())
              .append("): ").append(k.help()).append("\n");
        }
        sb.append("</tunable_settings>\n\n<tuning_history>\n");
        Map<Integer, int[]> rec = new TreeMap<>();
        for (JsonNode g : b.withArray("games")) {
            int[] r = rec.computeIfAbsent(g.path("tuningVersion").asInt(0), k -> new int[2]);
            r[0]++; if (g.path("won").asBoolean()) r[1]++;
        }
        for (JsonNode v : b.withArray("tunings")) {
            int[] r = rec.getOrDefault(v.path("version").asInt(), new int[2]);
            sb.append("v").append(v.path("version").asInt()).append(": ").append(v.path("overrides").toString())
              .append(" — record ").append(r[1]).append("-").append(r[0] - r[1])
              .append(v.path("version").asInt() == b.path("current").asInt() ? " (current)" : "").append("\n");
        }
        if (rollback != null) sb.append("Note: ").append(rollback).append("\n");
        sb.append("</tuning_history>\n\n<recent_games>\n");
        ArrayNode games = b.withArray("games");
        for (int i = Math.max(0, games.size() - 15); i < games.size(); i++) {
            JsonNode g = games.get(i);
            sb.append(g.path("won").asBoolean() ? "WIN " : "LOSS").append(" vs ").append(g.path("opponentDeck").asText())
              .append(" (").append(g.path("difficulty").asText()).append(", tuning v").append(g.path("tuningVersion").asInt()).append(")\n");
        }
        sb.append("</recent_games>\n");
        String pb = playbook(d);
        if (pb != null) sb.append("\n<current_playbook>\n").append(pb).append("\n</current_playbook>\n");
        if (gameRecord != null && gameRecord.exists()) {
            ObjectNode rec2 = (ObjectNode) JSON.readTree(gameRecord);
            rec2.remove("decisions");
            ArrayNode log = JSON.createArrayNode();
            rec2.path("log").forEach(l -> { String s = l.asText(); if (!s.startsWith("PHASE:") && !s.startsWith("MANA:")) log.add(s); });
            rec2.set("log", log);
            sb.append("\nThe game that just ended. Your deck was piloted by the AI, the player named \"Opponent (...)\"; ")
              .append("\"You\" is the human. The human's hand is visible in the snapshots, but the AI could not see it during play.\n<game_record>\n")
              .append(JSON.writeValueAsString(rec2)).append("\n</game_record>\n");
        } else {
            sb.append("\nNo game has been played with this deck yet: study the list and set it up for its first games.\n");
        }
        sb.append("\nReturn the archetype name, the updated playbook, the full set of settings to override for the next games, and a one-paragraph rationale.");
        return sb.toString();
    }

    private static Map<String, Object> schema() {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("type", "object");
        item.put("additionalProperties", false);
        item.put("required", List.of("name", "value"));
        item.put("properties", Map.of(
                "name", Map.of("type", "string", "enum", new ArrayList<>(KNOB_BY_NAME.keySet())),
                "value", Map.of("type", "string")));
        Map<String, Object> props = new LinkedHashMap<>();
        props.put("archetype", Map.of("type", "string", "description", "Short archetype name, e.g. 'Grixis Reanimator'"));
        props.put("playbook", Map.of("type", "string", "description", "Markdown playbook"));
        props.put("tuning", Map.of("type", "array", "items", item));
        props.put("rationale", Map.of("type", "string"));
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("type", "object");
        root.put("additionalProperties", false);
        root.put("required", List.of("archetype", "playbook", "tuning", "rationale"));
        root.put("properties", props);
        return root;
    }

    private static Map<String, JsonValue> toJsonValues(Map<String, Object> m) {
        Map<String, JsonValue> out = new LinkedHashMap<>();
        m.forEach((k, v) -> out.put(k, JsonValue.from(v)));
        return out;
    }

    // ------------------------------------------------------------------ for the UI

    public Map<String, Object> summary(Deck d) {
        ObjectNode b = load(d);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("key", b.path("key").asText());
        m.put("archetype", b.path("archetype").asText());
        int games = b.withArray("games").size(), wins = 0;
        for (JsonNode g : b.withArray("games")) if (g.path("won").asBoolean()) wins++;
        m.put("aiGames", games);
        int training = 0;
        for (JsonNode g : b.withArray("games")) if ("TRAINING".equals(g.path("difficulty").asText())) training++;
        m.put("trainingGames", training);
        m.put("aiWins", wins);
        ObjectNode cur = version(b, b.path("current").asInt(0));
        m.put("tuningVersion", cur.path("version").asInt());
        m.put("tuning", JSON.convertValue(cur.path("overrides"), Map.class));
        m.put("rationale", cur.path("rationale").asText());
        m.put("playbook", playbook(d));
        m.put("sideboardPlans", b.has("sideboard") ? SideboardPlanner.summary(b.with("sideboard")) : List.of());
        m.put("status", status(d));
        m.put("learningEnabled", enabled);
        m.put("engine", useClaude() ? "claude" : "builtin");
        return m;
    }
}
