package portal;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import forge.deck.CardPool;
import forge.deck.Deck;
import forge.deck.DeckSection;
import forge.item.PaperCard;

import java.io.File;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Best-of-3 sideboarding, shared by the AI and the coach.
 *
 * 1. A heuristic plan: what the opponent was seen playing (creatures, flyers, artifacts/enchantments, graveyard
 *    use, burn, counterspells...) gives each card role a value; cards in the main deck that do little against
 *    them are swapped for sideboard cards that do more (Forge's card-role reading, see SideboardAdvisor.rolesOf).
 * 2. Learning: every plan that was actually played is stored with its results in games 2 and 3, per opponent deck
 *    and per opponent archetype. Choosing a plan balances trying new ones with using the ones that won (UCB1).
 */
final class SideboardPlanner {
    private static final ObjectMapper JSON = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);
    private static final Pattern CAST = Pattern.compile("^STACK_ADD: (.+?) cast (.+?)(?: targeting \\[.*\\])?$");
    private static final Pattern LAND = Pattern.compile("^LAND: (.+?) played (.+?) \\(\\d+\\)");
    private static final Pattern GY_WORDS = Pattern.compile("\\b(from your graveyard|flashback|dredge|unearth|escape|delve|embalm|eternalize|disturb|cards? in your graveyard)\\b");

    record Plan(String id, Map<String, Integer> in, Map<String, Integer> out, List<String> reasons, String source) {
        boolean empty() { return in.isEmpty(); }
        int size() { return in.values().stream().mapToInt(Integer::intValue).sum(); }
        String describe() {
            if (empty()) return "no changes";
            return "in: " + fmt(in) + "; out: " + fmt(out);
        }
    }

    static String fmt(Map<String, Integer> m) {
        List<String> out = new ArrayList<>();
        m.forEach((k, v) -> out.add(v + " " + k));
        return String.join(", ", out);
    }

    static String idOf(Map<String, Integer> in, Map<String, Integer> out) {
        return "in:" + canon(in) + "|out:" + canon(out);
    }
    private static String canon(Map<String, Integer> m) {
        List<String> l = new ArrayList<>();
        new TreeMap<>(m).forEach((k, v) -> l.add(k + "*" + v));
        return String.join(",", l);
    }
    static Plan plan(Map<String, Integer> in, Map<String, Integer> out, List<String> reasons, String source) {
        return new Plan(idOf(in, out), new LinkedHashMap<>(in), new LinkedHashMap<>(out), reasons, source);
    }
    static Plan none() { return plan(Map.of(), Map.of(), List.of("no changes"), "none"); }

    // ------------------------------------------------------------------ what the opponent showed

    /** Cards a player was seen casting or playing in a game log (what an opponent knows after the game). */
    static Map<String, Integer> seenCards(Iterable<String> log, String player) {
        Map<String, Integer> seen = new LinkedHashMap<>();
        for (String l : log) {
            Matcher m = CAST.matcher(l);
            if (m.matches() && m.group(1).equals(player)) seen.merge(m.group(2), 1, Integer::sum);
            Matcher ld = LAND.matcher(l);
            if (ld.find() && ld.group(1).equals(player)) seen.merge(ld.group(2), 1, Integer::sum);
        }
        return seen;
    }

    static Map<String, Integer> counts(CardPool pool) {
        Map<String, Integer> m = new LinkedHashMap<>();
        if (pool != null) for (var e : pool) m.merge(e.getKey().getName(), e.getValue(), Integer::sum);
        return m;
    }

    private record Opp(double creatureShare, double flyerShare, double artEnch, int graveyard, boolean aggro, boolean burn,
                       boolean slow, String archetype) {}

    private static Opp opp(Map<String, Integer> seen) {
        int spells = 0, creatures = 0, flyers = 0, artEnch = 0, gy = 0, burn = 0, cmc = 0;
        for (var e : seen.entrySet()) {
            CardInfo.Info ci = CardInfo.of(e.getKey());
            if (!ci.spell()) continue;
            int n = e.getValue();
            spells += n; cmc += ci.cmc() * n;
            if (ci.creature()) creatures += n;
            if (ci.flyer()) flyers += n;
            if (ci.artifactOrEnchantment()) artEnch += n;
            if (GY_WORDS.matcher(ci.text()).find()) gy += n;
            if (ci.burn()) burn += n;
        }
        LocalLearner.Profile p = LocalLearner.analyse(seen, false);
        String arch = LocalLearner.base(p);
        double s = Math.max(1, spells);
        return new Opp(creatures / s, creatures == 0 ? 0 : (double) flyers / creatures, artEnch / s, gy,
                arch.equals("Aggro") || arch.equals("Burn"), burn >= 3, arch.equals("Control") || arch.equals("Ramp"), arch);
    }

    static String archetypeOf(Map<String, Integer> seen) { return opp(seen).archetype(); }

    // ------------------------------------------------------------------ heuristic plan

    private static double need(String role, Opp o) {
        return switch (role) {
            case "CREATURE_REMOVAL" -> 0.5 + 1.5 * o.creatureShare();
            case "MASS_REMOVAL" -> 0.3 + 2.0 * Math.max(0, o.creatureShare() - 0.4) / 0.6 + (o.aggro() ? 0.4 : 0);
            case "COUNTERSPELL" -> o.aggro() ? 0.45 : 0.5 + 1.3 * (1 - o.creatureShare()) + (o.slow() ? 0.3 : 0);
            case "ARTIFACT_ENCHANTMENT_HATE" -> Math.min(2.2, 0.2 + 3.0 * o.artEnch());
            case "GRAVEYARD_HATE" -> o.graveyard() >= 3 ? 0.4 + Math.min(1.8, o.graveyard() * 0.3) : 0.15;
            case "FLYER_DEFENSE" -> 0.3 + 2.0 * o.flyerShare() * o.creatureShare();
            case "HAND_DISRUPTION" -> o.slow() ? 1.4 : 0.7;
            case "LIFEGAIN" -> o.burn() ? 1.6 : o.aggro() ? 1.2 : 0.3;
            default -> 1.0;
        };
    }

    private static final Map<String, String> ROLE_LABEL = Map.of(
            "CREATURE_REMOVAL", "creature removal", "MASS_REMOVAL", "sweeper", "COUNTERSPELL", "counterspell",
            "ARTIFACT_ENCHANTMENT_HATE", "artifact/enchantment removal", "GRAVEYARD_HATE", "graveyard hate",
            "FLYER_DEFENSE", "answers flyers", "HAND_DISRUPTION", "hand disruption", "LIFEGAIN", "life gain");

    private static double value(CardInfo.Info ci, Opp o, String[] bestRole) {
        double v = ci.creature() ? 1.0 : 0.25;
        if (ci.roles().isEmpty()) {
            v = 1.0;
            if (o.slow() && ci.creature() && ci.cmc() <= 4) v = 1.15;          // threats are good against control
            if (o.aggro() && ci.cmc() >= 5 && !ci.creature()) v = 0.7;         // slow cards are bad against aggro
            return v;
        }
        for (String r : ci.roles()) {
            double n = need(r, o);
            if (n > v) { v = n; if (bestRole != null) bestRole[0] = r; }
        }
        if (o.aggro() && ci.cmc() >= 5) v -= 0.3;
        return v;
    }

    private static String reasonFor(String role, Opp o) {
        if (role == null) return "better in this matchup";
        String why = switch (role) {
            case "CREATURE_REMOVAL" -> "they play many creatures";
            case "MASS_REMOVAL" -> "they go wide with creatures";
            case "COUNTERSPELL" -> "they rely on key spells";
            case "ARTIFACT_ENCHANTMENT_HATE" -> "they rely on artifacts/enchantments";
            case "GRAVEYARD_HATE" -> "they use their graveyard";
            case "FLYER_DEFENSE" -> "they attack in the air";
            case "HAND_DISRUPTION" -> "they're a slower deck with key cards";
            case "LIFEGAIN" -> "they try to burn or race you";
            default -> "better in this matchup";
        };
        return ROLE_LABEL.getOrDefault(role, role) + ": " + why;
    }

    /** The heuristic plan against the cards seen, at most {@code maxSwaps} cards. */
    static Plan heuristic(Map<String, Integer> main, Map<String, Integer> side, Map<String, Integer> oppSeen, int maxSwaps) {
        if (side.isEmpty() || oppSeen.isEmpty()) return none();
        Opp o = opp(oppSeen);
        Set<Character> colours = new HashSet<>();
        for (String c : main.keySet()) { CardInfo.Info ci = CardInfo.of(c); if (ci.spell()) for (char ch : ci.colours().toCharArray()) colours.add(ch); }
        List<String> mainLeft = new ArrayList<>(), sideLeft = new ArrayList<>();
        main.forEach((k, v) -> { for (int i = 0; i < v; i++) mainLeft.add(k); });
        side.forEach((k, v) -> { for (int i = 0; i < v; i++) sideLeft.add(k); });
        Map<String, Integer> in = new LinkedHashMap<>(), out = new LinkedHashMap<>();
        List<String> reasons = new ArrayList<>();
        Map<String, Integer> roleDone = new HashMap<>();
        for (int round = 0; round < maxSwaps; round++) {
            String bestIn = null, bestOut = null, bestRole = null; double bestGain = 0.3;
            for (String inC : new LinkedHashSet<>(sideLeft)) {
                CardInfo.Info ii = CardInfo.of(inC);
                if (!ii.spell()) continue;                                         // lands stay where they are
                boolean fits = true;
                for (char ch : ii.colours().toCharArray()) if (!colours.contains(ch)) fits = false;
                if (!fits) continue;
                String[] r = new String[1];
                double vin = value(ii, o, r) - (r[0] == null ? 0 : 0.5 * roleDone.getOrDefault(r[0], 0));
                for (String outC : new LinkedHashSet<>(mainLeft)) {
                    CardInfo.Info oi = CardInfo.of(outC);
                    if (!oi.spell() || in.containsKey(outC)) continue;
                    double gain = vin - value(oi, o, null);
                    // threats and engine cards (no interaction role) only make way for a clearly better card;
                    // situational cards that are weak in this matchup are the usual ones to cut
                    if (oi.roles().isEmpty() && gain < 0.55) continue;
                    if (gain > bestGain + 1e-9) { bestGain = gain; bestIn = inC; bestOut = outC; bestRole = r[0]; }
                }
            }
            if (bestIn == null) break;
            in.merge(bestIn, 1, Integer::sum); out.merge(bestOut, 1, Integer::sum);
            sideLeft.remove(bestIn); mainLeft.remove(bestOut);
            if (bestRole != null) roleDone.merge(bestRole, 1, Integer::sum);
            reasons.add("+" + bestIn + " for " + bestOut + " (" + reasonFor(bestRole, o) + ")");
        }
        if (in.isEmpty()) return none();
        return plan(in, out, reasons, "heuristic");
    }

    static int maxSwaps(Map<String, Integer> main) {
        int n = main.values().stream().mapToInt(Integer::intValue).sum();
        return Math.max(2, Math.min(7, n / 8));
    }

    /** The first {@code k} swaps of a plan (in the order they were chosen). */
    static Plan prefix(Plan p, int k) {
        if (k >= p.size()) return p;
        Map<String, Integer> in = new LinkedHashMap<>(), out = new LinkedHashMap<>();
        List<String> reasons = new ArrayList<>();
        // reasons are one per swap in order: "+In for Out (...)"
        Pattern sw = Pattern.compile("^\\+(.+?) for (.+?) \\(");
        for (int i = 0; i < p.reasons().size() && i < k; i++) {
            Matcher m = sw.matcher(p.reasons().get(i));
            if (!m.find()) continue;
            in.merge(m.group(1), 1, Integer::sum); out.merge(m.group(2), 1, Integer::sum);
            reasons.add(p.reasons().get(i));
        }
        return in.isEmpty() ? none() : plan(in, out, reasons, p.source() + "-" + k);
    }

    // ------------------------------------------------------------------ applying a plan

    /** Resets {@code play} to the original main/sideboard, then applies the plan (cards move between the two). */
    static void apply(Deck play, Deck original, Plan p) {
        CardPool main = new CardPool(); main.addAll(original.getMain());
        CardPool side = new CardPool(); if (original.has(DeckSection.Sideboard)) side.addAll(original.get(DeckSection.Sideboard));
        for (var e : p.out().entrySet()) {
            PaperCard pc = find(main, e.getKey());
            for (int i = 0; i < e.getValue() && pc != null && main.count(pc) > 0; i++) { main.remove(pc, 1); side.add(pc, 1); }
        }
        for (var e : p.in().entrySet()) {
            PaperCard pc = find(side, e.getKey());
            for (int i = 0; i < e.getValue() && pc != null && side.count(pc) > 0; i++) { side.remove(pc, 1); main.add(pc, 1); }
        }
        play.getMain().clear(); play.getMain().addAll(main);
        play.getOrCreate(DeckSection.Sideboard).clear(); play.getOrCreate(DeckSection.Sideboard).addAll(side);
    }

    static PaperCard find(CardPool pool, String name) {
        for (var e : pool) if (e.getKey().getName().equals(name)) return e.getKey();
        return null;
    }

    /** What changed between the original main deck and a new one. */
    static Plan diff(Map<String, Integer> originalMain, Map<String, Integer> newMain) {
        Map<String, Integer> in = new LinkedHashMap<>(), out = new LinkedHashMap<>();
        Set<String> names = new TreeSet<>(originalMain.keySet()); names.addAll(newMain.keySet());
        for (String n : names) {
            int d = newMain.getOrDefault(n, 0) - originalMain.getOrDefault(n, 0);
            if (d > 0) in.put(n, d); else if (d < 0) out.put(n, -d);
        }
        return plan(in, out, List.of(), "player");
    }

    // ------------------------------------------------------------------ learning which plans win

    /** Plans recorded in {@code store} under {@code key}. */
    private static ArrayNode plans(ObjectNode store, String key) {
        ObjectNode k = store.with(key);
        return k.withArray("plans");
    }

    private static Plan fromNode(JsonNode n) {
        Map<String, Integer> in = new LinkedHashMap<>(), out = new LinkedHashMap<>();
        n.path("in").fields().forEachRemaining(e -> in.put(e.getKey(), e.getValue().asInt()));
        n.path("out").fields().forEachRemaining(e -> out.put(e.getKey(), e.getValue().asInt()));
        List<String> reasons = new ArrayList<>();
        n.path("reasons").forEach(r -> reasons.add(r.asText()));
        return plan(in, out, reasons, n.path("source").asText("learned"));
    }

    private static int[] stats(ObjectNode store, String key, String id) {
        if (!store.has(key)) return new int[2];
        for (JsonNode n : plans(store, key)) if (n.path("id").asText().equals(id)) return new int[]{n.path("games").asInt(), n.path("wins").asInt()};
        return new int[2];
    }

    private static int total(ObjectNode store, String key) {
        int t = 0;
        if (store.has(key)) for (JsonNode n : plans(store, key)) t += n.path("games").asInt();
        return t;
    }

    /** The key whose statistics to trust: the specific opponent once it has enough games, else the archetype. */
    private static String statsKey(ObjectNode store, List<String> keys) {
        for (String k : keys) if (total(store, k) >= 6) return k;
        return keys.get(keys.size() - 1);
    }

    /**
     * Chooses a plan to try (AI): the heuristic plan and its smaller versions, no changes, the plans that did best
     * before, and a variation of the best one; untried ones first, then UCB1.
     */
    static Plan choose(ObjectNode store, List<String> keys, Plan heuristic, Map<String, Integer> side, Random rnd) {
        Map<String, Plan> cands = new LinkedHashMap<>();
        cands.put(heuristic.id(), heuristic);
        if (heuristic.size() >= 2) { Plan h = prefix(heuristic, (heuristic.size() + 1) / 2); cands.putIfAbsent(h.id(), h); }
        Plan none = none(); cands.putIfAbsent(none.id(), none);
        String sk = statsKey(store, keys);
        List<Plan> stored = new ArrayList<>();
        if (store.has(sk)) for (JsonNode n : plans(store, sk)) stored.add(fromNode(n));
        stored.sort(Comparator.comparingDouble((Plan p) -> -score(stats(store, sk, p.id()))));
        for (Plan p : stored.subList(0, Math.min(3, stored.size()))) cands.putIfAbsent(p.id(), p);
        if (!stored.isEmpty() && stats(store, sk, stored.get(0).id())[0] >= 4) {
            Plan v = variant(stored.get(0), heuristic, rnd);
            if (v != null) cands.putIfAbsent(v.id(), v);
        }
        List<Plan> untried = cands.values().stream().filter(p -> stats(store, sk, p.id())[0] == 0).toList();
        if (!untried.isEmpty()) return untried.get(0);
        int n = 0;
        for (Plan p : cands.values()) n += stats(store, sk, p.id())[0];
        Plan best = null; double bestU = -1;
        for (Plan p : cands.values()) {
            int[] s = stats(store, sk, p.id());
            double u = (double) s[1] / s[0] + 0.8 * Math.sqrt(Math.log(Math.max(2, n)) / s[0]);
            if (u > bestU) { bestU = u; best = p; }
        }
        return best;
    }

    /** One small change to a plan: drop a swap, or add the heuristic's next swap. */
    private static Plan variant(Plan best, Plan heuristic, Random rnd) {
        Map<String, Integer> in = new LinkedHashMap<>(best.in()), out = new LinkedHashMap<>(best.out());
        List<String> reasons = new ArrayList<>(best.reasons());
        if (!in.isEmpty() && rnd.nextBoolean()) {
            String i = new ArrayList<>(in.keySet()).get(rnd.nextInt(in.size()));
            String o = new ArrayList<>(out.keySet()).get(rnd.nextInt(out.size()));
            in.merge(i, -1, Integer::sum); out.merge(o, -1, Integer::sum);
            in.values().removeIf(v -> v <= 0); out.values().removeIf(v -> v <= 0);
            reasons.add("tested without one +" + i + " / -" + o);
        } else {
            Pattern sw = Pattern.compile("^\\+(.+?) for (.+?) \\(");
            for (String r : heuristic.reasons()) {
                Matcher m = sw.matcher(r);
                if (!m.find()) continue;
                String i = m.group(1), o = m.group(2);
                if (in.getOrDefault(i, 0) < heuristic.in().getOrDefault(i, 0) && !in.containsKey(o)) {
                    in.merge(i, 1, Integer::sum); out.merge(o, 1, Integer::sum); reasons.add(r);
                    break;
                }
            }
        }
        Plan v = plan(in, out, reasons, "variant");
        return v.id().equals(best.id()) ? null : v;
    }

    /** Bayesian-smoothed win rate (a new plan starts at 50%). */
    static double score(int[] s) { return (s[1] + 1.0) / (s[0] + 2.0); }

    /** The plan to recommend (coach): the best proven plan if it has at least 3 games, else the heuristic. */
    static Plan best(ObjectNode store, List<String> keys, Plan heuristic, int[] statsOut) {
        String sk = statsKey(store, keys);
        Plan best = null; double bs = -1; int[] bstats = null;
        if (store.has(sk)) for (JsonNode n : plans(store, sk)) {
            int[] s = {n.path("games").asInt(), n.path("wins").asInt()};
            if (s[0] < 3) continue;
            double sc = score(s);
            if (sc > bs) { bs = sc; best = fromNode(n); bstats = s; }
        }
        int[] hs = stats(store, sk, heuristic.id());
        if (best == null || (hs[0] >= 3 && score(hs) >= bs)) { if (statsOut != null) { statsOut[0] = hs[0]; statsOut[1] = hs[1]; } return heuristic; }
        if (statsOut != null) { statsOut[0] = bstats[0]; statsOut[1] = bstats[1]; }
        return best;
    }

    /** Records the result of a game played with {@code plan} under every key. */
    static void record(ObjectNode store, List<String> keys, Plan plan, boolean won) {
        for (String key : keys) {
            ArrayNode arr = plans(store, key);
            ObjectNode node = null;
            for (JsonNode n : arr) if (n.path("id").asText().equals(plan.id())) node = (ObjectNode) n;
            if (node == null) {
                node = arr.addObject();
                node.put("id", plan.id());
                node.set("in", JSON.valueToTree(plan.in()));
                node.set("out", JSON.valueToTree(plan.out()));
                node.set("reasons", JSON.valueToTree(plan.reasons()));
                node.put("source", plan.source());
                node.put("games", 0); node.put("wins", 0);
            }
            node.put("games", node.path("games").asInt() + 1);
            if (won) node.put("wins", node.path("wins").asInt() + 1);
            // keep the store small: at most 12 plans per key, dropping the least-played losers
            if (arr.size() > 12) {
                int worst = -1; double ws = 2;
                for (int i = 0; i < arr.size(); i++) {
                    JsonNode n = arr.get(i);
                    if (n.path("id").asText().equals(plan.id())) continue;
                    double s = score(new int[]{n.path("games").asInt(), n.path("wins").asInt()});
                    if (s < ws) { ws = s; worst = i; }
                }
                if (worst >= 0) arr.remove(worst);
            }
        }
    }

    /** Keys a plan is filed under: the specific opponent deck, then its archetype. */
    static List<String> keys(String opponentDeckName, Map<String, Integer> oppSeen) {
        List<String> k = new ArrayList<>();
        if (opponentDeckName != null && !opponentDeckName.isBlank()) k.add("vs:" + opponentDeckName);
        k.add("arch:" + archetypeOf(oppSeen));
        return k;
    }

    // ------------------------------------------------------------------ your own plans (coach)

    static File userFile(File dataDir, Deck d) { return new File(dataDir, "sideboard/" + Learning.key(d) + ".json"); }

    static ObjectNode loadStore(File f) {
        try { if (f.exists()) return (ObjectNode) JSON.readTree(f); } catch (Exception ignored) { }
        return JSON.createObjectNode();
    }

    static void saveStore(File f, ObjectNode store) {
        try { f.getParentFile().mkdirs(); JSON.writeValue(f, store); } catch (Exception e) { e.printStackTrace(); }
    }

    /** Summary lines of the best learned plans per opponent archetype (for playbooks). */
    static List<String> summary(ObjectNode store) {
        List<String> out = new ArrayList<>();
        store.fields().forEachRemaining(e -> {
            if (!e.getKey().startsWith("arch:")) return;
            Plan best = null; int[] bs = null; double sc = -1;
            for (JsonNode n : e.getValue().path("plans")) {
                int[] s = {n.path("games").asInt(), n.path("wins").asInt()};
                if (s[0] < 3) continue;
                if (score(s) > sc) { sc = score(s); best = fromNode(n); bs = s; }
            }
            if (best != null) out.add("vs " + e.getKey().substring(5) + ": " + best.describe() + " (won " + bs[1] + " of " + bs[0] + " post-sideboard games)");
        });
        return out;
    }
}
