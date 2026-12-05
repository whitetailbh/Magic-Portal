package portal;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import forge.deck.Deck;

import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Free, built-in deck learning (no API). For each deck the AI pilots it:
 *  1. reads the list and works out the archetype (aggro, burn, control, ramp, midrange) from the cards;
 *  2. starts the AI on preset Forge profile settings that suit that archetype;
 *  3. keeps experimenting: once a setting version has 4 games, it takes the best version so far, nudges one or
 *     two settings, and tries that; Learning's roll-back drops versions that do clearly worse;
 *  4. learns from the game logs which of its own cards win games and which opposing cards hurt it most
 *     (counterspell decks are told to always counter those);
 *  5. writes a playbook from all of that.
 */
final class LocalLearner {
    static final int TRIAL_GAMES = 4;
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Pattern CAST = Pattern.compile("^STACK_ADD: (.+?) cast (.+?)(?: targeting \\[.*\\])?$");
    private static final Pattern DAMAGE = Pattern.compile("^DAMAGE: (.+?) \\(\\d+\\) deals (\\d+) (?:combat )?damage to (.+?)\\.$");

    record Profile(String archetype, boolean commander, int cards, int lands, int creatures, int counters, int removal, int burn,
                   int ramp, int draw, double avgCmc, List<String> early, List<String> threats, List<String> removalNames,
                   List<String> counterNames, List<String> drawNames, Set<String> names) {}

    static Profile analyse(Deck d) {
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (var section : List.of(forge.deck.DeckSection.Main, forge.deck.DeckSection.Commander)) {
            var pool = d.get(section);
            if (pool == null) continue;
            for (var e : pool) counts.merge(e.getKey().getName(), e.getValue(), Integer::sum);
        }
        boolean hasCommander = d.get(forge.deck.DeckSection.Commander) != null && !d.get(forge.deck.DeckSection.Commander).isEmpty();
        return analyse(counts, hasCommander);
    }

    /** Same analysis from plain "card name → copies" (e.g. a decklist in a game record). */
    static Profile analyse(Map<String, Integer> counts, boolean hasCommander) {
        int cards = 0, lands = 0, creatures = 0, counters = 0, removal = 0, burn = 0, ramp = 0, draw = 0, spells = 0, cmc = 0;
        List<CardInfo.Info> infos = new ArrayList<>();
        Set<String> names = new HashSet<>();
        for (var e : counts.entrySet()) {
                int n = e.getValue();
                CardInfo.Info ci = CardInfo.of(e.getKey());
                names.add(ci.name());
                cards += n;
                if (ci.land()) { lands += n; continue; }
                infos.add(ci);
                spells += n; cmc += ci.cmc() * n;
                if (ci.creature()) creatures += n;
                if (ci.counter()) counters += n;
                if (ci.removal()) removal += n;
                if (ci.burn()) burn += n;
                if (ci.ramp()) ramp += n;
                if (ci.draw()) draw += n;
        }
        boolean cmdr = cards >= 95 || hasCommander;
        double avg = spells == 0 ? 0 : (double) cmc / spells;
        double sp = Math.max(1, spells);
        String arch;
        if (burn >= Math.max(8, sp * 0.25) && avg <= 2.8) arch = "Burn";
        else if (avg <= 2.6 && (creatures + burn) / sp >= 0.55) arch = "Aggro";
        else if (counters >= Math.max(4, sp * 0.08) || ((removal + counters) / sp >= 0.3 && creatures / sp <= 0.3)) arch = "Control";
        else if (ramp >= Math.max(6, sp * 0.12) && avg >= 3.0) arch = "Ramp";
        else arch = "Midrange";
        if (cmdr) arch = arch + " (Commander)";

        List<String> early = infos.stream().filter(i -> i.cmc() > 0 && i.cmc() <= 2 && (i.creature() || i.ramp())).map(CardInfo.Info::name).distinct().limit(6).toList();
        List<String> threats = infos.stream().filter(CardInfo.Info::creature)
                .sorted(Comparator.comparingInt((CardInfo.Info i) -> i.power() + i.cmc()).reversed()).map(CardInfo.Info::name).distinct().limit(5).toList();
        List<String> rem = infos.stream().filter(CardInfo.Info::removal).map(CardInfo.Info::name).distinct().limit(6).toList();
        List<String> ctr = infos.stream().filter(CardInfo.Info::counter).map(CardInfo.Info::name).distinct().limit(5).toList();
        List<String> drw = infos.stream().filter(i -> i.draw() && !i.creature()).map(CardInfo.Info::name).distinct().limit(5).toList();
        return new Profile(arch, cmdr, cards, lands, creatures, counters, removal, burn, ramp, draw, avg, early, threats, rem, ctr, drw, names);
    }

    static String base(Profile p) { return p.archetype().replace(" (Commander)", ""); }

    /** Starting Forge AI settings for an archetype. */
    static Map<String, String> preset(Profile p) {
        Map<String, String> m = new LinkedHashMap<>();
        switch (base(p)) {
            case "Burn" -> {
                m.put("PLAY_AGGRO", "true"); m.put("CHANCE_TO_ATTACK_INTO_TRADE", "70"); m.put("ATTACK_INTO_TRADE_WHEN_TAPPED_OUT", "true");
                m.put("CHANCE_TO_CHAIN_TWO_DAMAGE_SPELLS", "75"); m.put("HOLD_X_DAMAGE_SPELLS_THRESHOLD", "3"); m.put("AI_IN_DANGER_THRESHOLD", "3");
            }
            case "Aggro" -> {
                m.put("PLAY_AGGRO", "true"); m.put("CHANCE_TO_ATTACK_INTO_TRADE", "70"); m.put("ATTACK_INTO_TRADE_WHEN_TAPPED_OUT", "true");
                m.put("CHANCE_TO_ATKTRADE_WHEN_OPP_HAS_MANA", "40"); m.put("TRY_TO_HOLD_COMBAT_TRICKS_UNTIL_BLOCK", "true"); m.put("AI_IN_DANGER_THRESHOLD", "3");
                if (p.burn() > 0) m.put("CHANCE_TO_CHAIN_TWO_DAMAGE_SPELLS", "50");
            }
            case "Control" -> {
                m.put("PLAY_AGGRO", "false"); m.put("CHANCE_TO_ATTACK_INTO_TRADE", "20"); m.put("RESERVE_MANA_FOR_MAIN2_CHANCE", "60");
                m.put("AI_IN_DANGER_THRESHOLD", "6"); m.put("AI_IN_DANGER_MAX_THRESHOLD", "10");
                if (p.counters() > 0) {
                    m.put("MIN_SPELL_CMC_TO_COUNTER", "2"); m.put("CHANCE_TO_COUNTER_CMC_2", "60"); m.put("CHANCE_TO_COUNTER_CMC_3", "90");
                    m.put("ALWAYS_COUNTER_OTHER_COUNTERSPELLS", "true"); m.put("ALWAYS_COUNTER_REMOVAL_SPELLS", "false");
                }
                m.put("FLASH_CHANCE_TO_CAST_FOR_ETB_BEFORE_MAIN1", "70"); m.put("FLASH_CHANCE_TO_RESPOND_TO_STACK_WITH_ETB", "40");
                m.put("ACTIVELY_DESTROY_ARTS_AND_NONAURA_ENCHS", "true");
            }
            case "Ramp" -> {
                m.put("CHANCE_TO_ATTACK_INTO_TRADE", "30"); m.put("RESERVE_MANA_FOR_MAIN2_CHANCE", "20"); m.put("AI_IN_DANGER_THRESHOLD", "5");
                m.put("TOKEN_GENERATION_ABILITY_CHANCE", "80"); m.put("TRY_TO_AVOID_ATTACKING_INTO_CERTAIN_BLOCK", "true");
            }
            default -> {
                m.put("CHANCE_TO_ATTACK_INTO_TRADE", "45"); m.put("TRY_TO_HOLD_COMBAT_TRICKS_UNTIL_BLOCK", "true");
                m.put("RESERVE_MANA_FOR_MAIN2_CHANCE", "30"); m.put("ACTIVELY_DESTROY_ARTS_AND_NONAURA_ENCHS", "true");
                m.put("TRY_TO_AVOID_ATTACKING_INTO_CERTAIN_BLOCK", "true");
            }
        }
        if (p.commander()) { m.put("AI_IN_DANGER_THRESHOLD", "12"); m.put("AI_IN_DANGER_MAX_THRESHOLD", "18"); }
        return m;
    }

    /** The settings worth experimenting with for this deck. */
    private static List<String> searchSpace(Profile p) {
        List<String> k = new ArrayList<>(List.of("CHANCE_TO_ATTACK_INTO_TRADE", "CHANCE_TO_ATKTRADE_WHEN_OPP_HAS_MANA", "RESERVE_MANA_FOR_MAIN2_CHANCE",
                "MIN_CHANCE_TO_RANDOMLY_TRADE_ON_BLOCK", "MAX_CHANCE_TO_RANDOMLY_TRADE_ON_BLOCK", "CHANCE_TO_HOLD_COMBAT_TRICKS_UNTIL_BLOCK",
                "TRY_TO_AVOID_ATTACKING_INTO_CERTAIN_BLOCK"));
        if (!p.commander()) k.add("AI_IN_DANGER_THRESHOLD");
        switch (base(p)) {
            case "Aggro", "Burn" -> k.addAll(List.of("PLAY_AGGRO", "ATTACK_INTO_TRADE_WHEN_TAPPED_OUT"));
            case "Control" -> k.addAll(List.of("FLASH_CHANCE_TO_CAST_FOR_ETB_BEFORE_MAIN1", "FLASH_CHANCE_TO_RESPOND_TO_STACK_WITH_ETB", "ACTIVELY_DESTROY_ARTS_AND_NONAURA_ENCHS"));
            default -> k.addAll(List.of("ACTIVELY_DESTROY_ARTS_AND_NONAURA_ENCHS", "TOKEN_GENERATION_ABILITY_CHANCE"));
        }
        if (p.burn() > 0) k.addAll(List.of("CHANCE_TO_CHAIN_TWO_DAMAGE_SPELLS", "HOLD_X_DAMAGE_SPELLS_THRESHOLD"));
        if (p.counters() > 0) k.addAll(List.of("MIN_SPELL_CMC_TO_COUNTER", "CHANCE_TO_COUNTER_CMC_1", "CHANCE_TO_COUNTER_CMC_2", "CHANCE_TO_COUNTER_CMC_3",
                "ALWAYS_COUNTER_OTHER_COUNTERSPELLS", "ALWAYS_COUNTER_REMOVAL_SPELLS", "ALWAYS_COUNTER_DAMAGE_SPELLS"));
        return k;
    }

    private static String current(Map<String, String> m, String knob) {
        if (m.containsKey(knob)) return m.get(knob);
        try { return forge.ai.AiProps.valueOf(knob).getDefault(); } catch (Exception e) { return ""; }
    }

    /** Nudges one or two settings of {@code base}; describes the change in {@code why}. */
    static Map<String, String> mutate(Map<String, String> base, Profile p, Map<String, Learning.Knob> knobs, Random rnd, List<String> why) {
        Map<String, String> m = new LinkedHashMap<>(base);
        List<String> space = new ArrayList<>(searchSpace(p));
        Collections.shuffle(space, rnd);
        int changes = rnd.nextInt(3) == 0 ? 2 : 1;
        for (String name : space) {
            if (changes == 0) break;
            Learning.Knob k = knobs.get(name);
            if (k == null) continue;
            String before = current(m, name), after;
            if ("bool".equals(k.kind())) after = String.valueOf(!"true".equalsIgnoreCase(before));
            else if ("int".equals(k.kind())) {
                int v; try { v = Integer.parseInt(before.trim()); } catch (Exception e) { v = (k.min() + k.max()) / 2; }
                int span = k.max() - k.min();
                int step = span >= 50 ? 10 + rnd.nextInt(16) : 1;
                int nv = v + (rnd.nextBoolean() ? step : -step);
                if (nv > k.max() || nv < k.min()) nv = v - (nv - v); // bounce off the limit
                nv = Math.max(k.min(), Math.min(k.max(), nv));
                if (nv == v) continue;
                after = String.valueOf(nv);
            } else continue;
            m.put(name, after);
            why.add(name + " " + (before.isEmpty() ? "default" : before) + " → " + after);
            changes--;
        }
        // keep paired ranges consistent
        fixPair(m, "MIN_CHANCE_TO_RANDOMLY_TRADE_ON_BLOCK", "MAX_CHANCE_TO_RANDOMLY_TRADE_ON_BLOCK");
        fixPair(m, "AI_IN_DANGER_THRESHOLD", "AI_IN_DANGER_MAX_THRESHOLD");
        return m;
    }

    private static void fixPair(Map<String, String> m, String lo, String hi) {
        try {
            int a = Integer.parseInt(current(m, lo).trim()), b = Integer.parseInt(current(m, hi).trim());
            if (a > b) m.put(hi, String.valueOf(a));
        } catch (Exception ignored) { }
    }

    /** Folds a finished game into the brain's card stats and threat list (once per game). */
    static void absorbGame(ObjectNode brain, JsonNode rec, Profile p) {
        String id = rec.path("id").asText();
        ArrayNode done = brain.withArray("absorbed");
        for (JsonNode n : done) if (n.asText().equals(id)) return;
        done.add(id);
        while (done.size() > 200) done.remove(0);

        String ai = null; boolean won = false;
        for (JsonNode g : brain.withArray("games")) if (g.path("id").asText().equals(id)) { ai = g.path("aiName").asText(null); won = g.path("won").asBoolean(); }
        if (ai == null) {
            for (JsonNode s : rec.path("snapshots")) { for (JsonNode pl : s.path("players")) if (!"You".equals(pl.path("name").asText())) { ai = pl.path("name").asText(); break; } break; }
        }
        if (ai == null) return;

        ObjectNode cardStats = brain.with("cardStats");
        ObjectNode threats = brain.with("threats");
        Set<String> castHere = new HashSet<>();
        for (JsonNode l : rec.path("log")) {
            String line = l.asText();
            Matcher m = CAST.matcher(line);
            if (m.matches() && m.group(1).equals(ai) && p.names().contains(m.group(2))) castHere.add(m.group(2));
            Matcher d = DAMAGE.matcher(line);
            if (d.matches() && d.group(3).equals(ai) && !p.names().contains(d.group(1))) {
                // weight damage from lost games double: those cards beat us
                int dmg = Integer.parseInt(d.group(2)) * (won ? 1 : 2);
                threats.put(d.group(1), threats.path(d.group(1)).asInt() + dmg);
            }
        }
        for (String c : castHere) {
            ArrayNode a = cardStats.has(c) ? (ArrayNode) cardStats.get(c) : cardStats.putArray(c);
            if (a.size() < 2) { a.removeAll(); a.add(0); a.add(0); }
            a.set(0, a.get(0).asInt() + 1);
            if (won) a.set(1, a.get(1).asInt() + 1);
        }
    }

    static List<String> topThreats(ObjectNode brain, int n) {
        List<Map.Entry<String, Integer>> rows = new ArrayList<>();
        brain.with("threats").fields().forEachRemaining(e -> rows.add(Map.entry(e.getKey(), e.getValue().asInt())));
        rows.sort(Map.Entry.<String, Integer>comparingByValue().reversed());
        return rows.stream().limit(n).map(Map.Entry::getKey).toList();
    }

    /**
     * Decides the next tuning and playbook. Returns the same shape the Claude engine produces:
     * {archetype, playbook, tuning:[{name,value}], rationale}.
     */
    static ObjectNode decide(ObjectNode brain, Profile p, String rollback, Map<String, Learning.Knob> knobs, Map<Integer, int[]> record,
                             int currentVersion, Map<String, String> currentOverrides, Random rnd) {
        Map<String, String> next = currentOverrides;
        String rationale = null;
        int[] cur = record.getOrDefault(currentVersion, new int[2]);
        if (rollback != null) {
            rationale = rollback;
        } else if (currentVersion == 0 && !brain.path("builtinStarted").asBoolean()) {
            next = preset(p);
            brain.put("builtinStarted", true);
            rationale = "Starting settings for a " + p.archetype() + " deck (detected from the list: " + p.creatures() + " creatures, "
                    + p.removal() + " removal, " + p.counters() + " counterspells, average mana value " + String.format("%.1f", p.avgCmc()) + ").";
        } else if (cur[0] >= TRIAL_GAMES) {
            // best version so far with enough games (ties go to the current one)
            int best = currentVersion; double bestRate = (double) cur[1] / cur[0];
            for (var e : record.entrySet()) {
                int[] r = e.getValue();
                if (r[0] >= TRIAL_GAMES && (double) r[1] / r[0] > bestRate) { best = e.getKey(); bestRate = (double) r[1] / r[0]; }
            }
            Map<String, String> baseOverrides = new LinkedHashMap<>();
            for (JsonNode v : brain.withArray("tunings")) if (v.path("version").asInt() == best)
                v.path("overrides").fields().forEachRemaining(f -> baseOverrides.put(f.getKey(), f.getValue().asText()));
            List<String> why = new ArrayList<>();
            next = mutate(baseOverrides, p, knobs, rnd, why);
            rationale = String.format("v%d went %d-%d. Building on v%d (best so far, %.0f%% wins), trying: %s. After %d games it is kept if it does at least as well.",
                    currentVersion, cur[1], cur[0] - cur[1], best, bestRate * 100, why.isEmpty() ? "no change" : String.join(", ", why), TRIAL_GAMES);
        }
        // counterspell decks: always counter the cards that hurt this deck most
        if (p.counters() > 0 && rationale != null) {
            List<String> t = topThreats(brain, 4);
            if (!t.isEmpty()) {
                next = new LinkedHashMap<>(next);
                next.put("ALWAYS_COUNTER_SPELLS_FROM_NAMED_CARDS", String.join(";", t));
            }
        }
        ObjectNode out = JSON.createObjectNode();
        out.put("archetype", p.archetype());
        out.put("playbook", playbook(brain, p, record));
        ArrayNode tuning = out.putArray("tuning");
        next.forEach((k, v) -> { ObjectNode o = tuning.addObject(); o.put("name", k); o.put("value", v); });
        out.put("rationale", rationale == null ? "" : rationale);
        return out;
    }

    static String playbook(ObjectNode brain, Profile p, Map<Integer, int[]> record) {
        StringBuilder sb = new StringBuilder();
        sb.append("## Game plan\n");
        sb.append(switch (base(p)) {
            case "Burn" -> "Point damage at the opponent's face. Use creatures early, then finish with burn; only spend burn on creatures that would stop you winning the race.";
            case "Aggro" -> "Curve out with cheap creatures and attack every turn. Trade aggressively, use removal to clear blockers, and finish before bigger decks take over.";
            case "Control" -> "Survive the early game, answer threats one for one, and win late with card advantage. Keep mana open in the opponent's turn and save counters for spells that matter.";
            case "Ramp" -> "Spend the early turns building mana, then land big threats a turn or two ahead of schedule. Block conservatively until your payoffs arrive.";
            default -> "Play efficient threats on curve, use removal on whatever stops your plan, and switch between attacking and defending depending on the matchup.";
        });
        if (p.commander()) sb.append(" In multiplayer, avoid becoming the biggest threat too early, and hit the player most likely to win.");
        sb.append("\n\n## Mulligans\n");
        sb.append(String.format("This deck runs %d lands in %d cards. Keep hands with %s lands and at least one early play%s.\n\n",
                p.lands(), p.cards(), p.commander() ? "3–5" : "2–4",
                p.early().isEmpty() ? "" : " (" + String.join(", ", p.early().subList(0, Math.min(3, p.early().size()))) + ")"));
        sb.append("## Key cards and sequencing\n");
        if (!p.early().isEmpty()) sb.append("- Early plays: ").append(String.join(", ", p.early())).append(".\n");
        if (!p.threats().isEmpty()) sb.append("- Main threats: ").append(String.join(", ", p.threats())).append(".\n");
        if (!p.removalNames().isEmpty()) {
            if (base(p).equals("Burn")) sb.append("- Burn: ").append(String.join(", ", p.removalNames())).append(". Aim at the opponent unless a creature would stop you winning the race.\n");
            else sb.append("- Removal: ").append(String.join(", ", p.removalNames())).append(". Save it for creatures you can't otherwise beat.\n");
        }
        if (!p.counterNames().isEmpty()) sb.append("- Counters: ").append(String.join(", ", p.counterNames())).append(". Hold mana up for them.\n");
        if (!p.drawNames().isEmpty()) sb.append("- Card draw: ").append(String.join(", ", p.drawNames())).append(". Cast it when you have spare mana, not instead of developing.\n");
        List<Map.Entry<String, int[]>> perf = new ArrayList<>();
        brain.with("cardStats").fields().forEachRemaining(e -> { if (e.getValue().get(0).asInt() >= 2) perf.add(Map.entry(e.getKey(), new int[]{e.getValue().get(0).asInt(), e.getValue().get(1).asInt()})); });
        if (perf.size() >= 3) {
            perf.sort((a, b) -> Double.compare((double) b.getValue()[1] / b.getValue()[0], (double) a.getValue()[1] / a.getValue()[0]));
            List<String> best = new ArrayList<>();
            for (var e : perf.subList(0, Math.min(4, perf.size()))) best.add(e.getKey() + " (won " + e.getValue()[1] + "/" + e.getValue()[0] + ")");
            sb.append("- From the AI's games, it wins most when it casts: ").append(String.join(", ", best)).append(".\n");
        }
        sb.append("\n## Matchup notes\n");
        Map<String, int[]> vs = new TreeMap<>();
        for (JsonNode g : brain.withArray("games")) {
            int[] r = vs.computeIfAbsent(g.path("opponentDeck").asText("?"), k -> new int[2]);
            r[0]++; if (g.path("won").asBoolean()) r[1]++;
        }
        if (vs.isEmpty()) sb.append("No games played yet.\n");
        else for (var e : vs.entrySet()) sb.append("- vs ").append(e.getKey()).append(": AI ").append(e.getValue()[1]).append("-").append(e.getValue()[0] - e.getValue()[1]).append("\n");
        List<String> t = topThreats(brain, 5);
        if (!t.isEmpty()) sb.append("- Opposing cards that have hurt this deck most: ").append(String.join(", ", t)).append(".\n");
        return sb.toString();
    }
}
