package portal;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.File;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Free, built-in post-game coach. It replays the game record (a board snapshot per turn plus the rules log)
 * and checks the habits that decide most games: land drops, using your mana, taking free attacks, mulligans,
 * mana screw/flood, where the damage came from. It also compares how your cards performed across your games
 * with the same deck. No API calls; runs in a few milliseconds.
 */
final class LocalCoach {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Pattern TURN = Pattern.compile("^TURN: Turn (\\d+) \\((.*)\\)$");
    private static final Pattern LAND = Pattern.compile("^LAND: (.+?) played (.+?) \\(\\d+\\)");
    private static final Pattern CAST = Pattern.compile("^STACK_ADD: (.+?) cast (.+?)(?: targeting \\[(.*)\\])?$");
    private static final Pattern ATTACK = Pattern.compile("^COMBAT: (.+?) assigned (.+?) \\(\\d+\\) to attack (.+?)\\.$");
    private static final Pattern DAMAGE = Pattern.compile("^DAMAGE: (.+?) \\(\\d+\\) deals (\\d+) (combat )?damage to (.+?)\\.$");
    private static final Pattern MULL = Pattern.compile("^MULLIGAN: You has (mulliganed|kept a hand of (\\d+))");

    private record Moment(int turn, int severity, String title, String body) {}

    private final File gamesDir;
    private final List<MetaDecks.MetaDeck> pro;
    LocalCoach(File gamesDir) { this(gamesDir, List.of()); }
    LocalCoach(File gamesDir, List<MetaDecks.MetaDeck> pro) { this.gamesDir = gamesDir; this.pro = pro == null ? List.of() : pro; }

    String review(JsonNode g) {
        String me = "You";
        String winner = g.path("winner").asText("");
        boolean won = me.equals(winner);
        int turns = g.path("turns").asInt();
        List<String> log = new ArrayList<>();
        for (JsonNode l : g.path("log")) log.add(l.asText());

        // index the log by turn
        Map<Integer, List<String>> byTurn = new TreeMap<>();
        Map<Integer, String> turnOwner = new HashMap<>();
        int cur = 0;
        int mulligans = 0; Integer keptSize = null;
        for (String l : log) {
            Matcher t = TURN.matcher(l);
            if (t.matches()) { cur = Integer.parseInt(t.group(1)); turnOwner.put(cur, t.group(2)); continue; }
            Matcher m = MULL.matcher(l);
            if (m.find()) { if (m.group(2) != null) keptSize = Integer.parseInt(m.group(2)); else mulligans++; }
            byTurn.computeIfAbsent(cur, k -> new ArrayList<>()).add(l);
        }
        Map<Integer, JsonNode> snap = new HashMap<>();
        for (JsonNode s : g.path("snapshots")) snap.putIfAbsent(s.path("turn").asInt(), s);

        List<Moment> moments = new ArrayList<>();
        Map<String, Integer> issues = new LinkedHashMap<>();
        List<String> good = new ArrayList<>();
        Map<String, Integer> damageToMe = new HashMap<>(), damageByMe = new HashMap<>();
        Map<String, Integer> removalOnMe = new HashMap<>();
        int myTurns = 0, landDropsHit = 0, landDropsPossible = 0, firstSpellTurn = -1, myTurnNo = 0;
        int screwTurns = 0, floodTurns = 0;
        Set<String> myBoardEver = new HashSet<>();

        // damage and removal across the whole game
        for (var e : byTurn.entrySet()) for (String l : e.getValue()) {
            Matcher d = DAMAGE.matcher(l);
            if (d.matches()) {
                int n = Integer.parseInt(d.group(2));
                if (d.group(4).equals(me)) damageToMe.merge(d.group(1), n, Integer::sum);
            }
            Matcher c = CAST.matcher(l);
            if (c.matches() && !c.group(1).equals(me) && c.group(3) != null && CardInfo.of(c.group(2)).removal()) {
                removalOnMe.merge(c.group(2) + " (on " + c.group(3).replaceAll(" \\(\\d+\\)", "") + ")", 1, Integer::sum);
            }
        }

        for (int t = 1; t <= turns; t++) {
            if (!me.equals(turnOwner.get(t))) continue;
            JsonNode s = snap.get(t);
            List<String> events = byTurn.getOrDefault(t, List.of());
            myTurns++; myTurnNo++;
            List<String> landsPlayed = new ArrayList<>(), cast = new ArrayList<>(), attackers = new ArrayList<>();
            for (String l : events) {
                Matcher m;
                if ((m = LAND.matcher(l)).find() && m.group(1).equals(me)) landsPlayed.add(m.group(2));
                else if ((m = CAST.matcher(l)).matches() && m.group(1).equals(me)) cast.add(m.group(2));
                else if ((m = ATTACK.matcher(l)).matches() && m.group(1).equals(me)) attackers.add(m.group(2));
                if ((m = DAMAGE.matcher(l)).matches() && !m.group(4).equals(me) && !m.group(4).matches(".*\\(\\d+\\)$")) {
                    // damage by my sources to opponents (the source is mine when it's on my side of the board)
                    damageByMe.merge(m.group(1), Integer.parseInt(m.group(2)), Integer::sum);
                }
            }
            if (!cast.isEmpty() && firstSpellTurn < 0) firstSpellTurn = myTurnNo;
            if (s == null) continue;
            JsonNode mine = player(s, me);
            if (mine == null) continue;
            List<String> hand = strings(mine.path("hand"));
            List<String> board = strings(mine.path("battlefield"));
            board.forEach(b -> myBoardEver.add(CardInfo.clean(b)));

            int landsOnBoard = 0, sources = 0;
            List<String> readyAttackers = new ArrayList<>(); int readyPower = 0;
            for (String b : board) {
                CardInfo.Info ci = CardInfo.of(b);
                if (ci.land()) landsOnBoard++;
                if (ci.manaSource() && !b.contains("tapped")) sources++;
                if (ci.creature() && !ci.land() && !ci.defender() && ci.power() > 0 && !b.contains("tapped")) { readyAttackers.add(ci.name()); readyPower += ci.power(); }
            }
            boolean landInHand = hand.stream().anyMatch(h -> CardInfo.of(h).land());

            // 1. land drops
            if (landInHand || !landsPlayed.isEmpty()) {
                landDropsPossible++;
                if (!landsPlayed.isEmpty()) landDropsHit++;
                else {
                    issues.merge("land drops", 1, Integer::sum);
                    String land = hand.stream().filter(h -> CardInfo.of(h).land()).findFirst().orElse("a land");
                    moments.add(new Moment(t, 5, "missed land drop",
                            "You had **" + land + "** in hand but didn't play a land this turn. Unless you were deliberately holding it "
                                    + "(a bluff, or a landfall card you planned to play first), always make your land drop: every missed land "
                                    + "is mana you never get back, and it slows down every later turn."));
                }
            }

            // 2. unspent mana with castable sorcery-speed spells in hand
            int available = sources + (landsPlayed.isEmpty() ? 0 : 1);
            int spent = 0;
            List<String> handLeft = new ArrayList<>(hand);
            for (String c : cast) { spent += CardInfo.of(c).cmc(); handLeft.remove(CardInfo.of(c).name()); handLeft.remove(c); }
            for (String l : landsPlayed) handLeft.remove(l);
            int unspent = available - spent;
            if (unspent >= 2) {
                final int budget = unspent;
                List<String> castable = handLeft.stream().map(CardInfo::of)
                        .filter(ci -> ci.spell() && !ci.instantSpeed() && ci.cmc() > 0 && ci.cmc() <= budget)
                        .map(CardInfo.Info::name).distinct().toList();
                if (!castable.isEmpty()) {
                    issues.merge("unused mana", 1, Integer::sum);
                    moments.add(new Moment(t, 2 + Math.min(3, unspent - 1), "mana left unused",
                            "You had about **" + available + " mana** available but spent only " + spent + ", while holding "
                                    + list(castable) + " (mana value " + CardInfo.of(castable.get(0)).cmc() + "). Check colours, but if you could "
                                    + "cast it, deploying it this turn would have used mana that is otherwise wasted. A useful habit: before passing, "
                                    + "count your untapped lands and ask what you can still do with them."));
                } else if (unspent >= 3 && handLeft.stream().map(CardInfo::of).anyMatch(ci -> ci.spell() && ci.instantSpeed())) {
                    good.add("Turn " + t + ": you kept mana open with an instant-speed card in hand: fine, as long as you use it in the opponent's turn.");
                }
            } else if (available >= 3 && unspent <= 0 && !cast.isEmpty()) {
                if (good.size() < 6) good.add("Turn " + t + ": you used all your mana (" + list(cast) + ").");
            }

            // 3. free attacks: ready creatures, no attack, and the opponents had no untapped creatures to block
            if (attackers.isEmpty() && readyPower > 0) {
                int fewestBlockers = Integer.MAX_VALUE; String softest = null;
                for (JsonNode p : s.path("players")) {
                    if (p.path("name").asText().equals(me) || p.path("life").asInt() <= 0) continue;
                    int blockers = 0;
                    for (String b : strings(p.path("battlefield"))) {
                        CardInfo.Info ci = CardInfo.of(b);
                        if (ci.creature() && !ci.land() && !b.contains("tapped")) blockers++;
                    }
                    if (blockers < fewestBlockers) { fewestBlockers = blockers; softest = p.path("name").asText(); }
                }
                if (fewestBlockers == 0) {
                    issues.merge("missed attacks", 1, Integer::sum);
                    moments.add(new Moment(t, 4 + Math.min(2, readyPower / 3), "free attack not taken",
                            "**" + softest + "** had no untapped creatures, but you didn't attack with " + list(readyAttackers)
                                    + " (" + readyPower + " power). Unblockable-in-practice damage is free; take it unless you needed those "
                                    + "creatures back on defence against a big counter-attack."));
                }
            }

            // 4. screw / flood
            if (myTurnNo >= 3 && landsOnBoard + landsPlayed.size() < Math.min(myTurnNo, 4) && !landInHand) screwTurns++;
            long spellsInHand = handLeft.stream().map(CardInfo::of).filter(CardInfo.Info::spell).count();
            if (landsOnBoard >= 6 && spellsInHand == 0 && hand.size() >= 2) floodTurns++;
        }

        // ---- write the review
        StringBuilder md = new StringBuilder();
        md.append("_Built-in coach (free, runs on your portal). It checks the habits that decide most games "
                + "rather than deep strategy._\n\n");

        md.append("## Summary\n");
        String deciding = won ? top(damageByMe) : top(damageToMe);
        if (winner.isEmpty()) md.append("The game ended without a winner after ").append(turns).append(" turns. ");
        else if (won) md.append("**You won** in ").append(turns).append(" turns").append(deciding != null ? ", with **" + deciding + "** doing the most damage" : "").append(". ");
        else if (winner.startsWith("Opponents (")) md.append("You were knocked out on turn ").append(turns).append(deciding != null ? "; **" + deciding + "** did the most damage to you" : "").append(". ");
        else md.append("**").append(winner).append("** won in ").append(turns).append(" turns").append(deciding != null ? "; **" + deciding + "** did the most damage to you" : "").append(". ");
        md.append(mainLesson(issues, screwTurns, floodTurns, mulligans, won)).append("\n\n");

        md.append("## Key moments\n");
        moments.sort(Comparator.comparingInt(Moment::severity).reversed().thenComparingInt(Moment::turn));
        List<Moment> shown = new ArrayList<>(moments.subList(0, Math.min(5, moments.size())));
        shown.sort(Comparator.comparingInt(Moment::turn));
        if (shown.isEmpty()) md.append("No clear mistakes found in land drops, mana use or attacks. Nice, clean game.\n\n");
        for (Moment m : shown) md.append("### Turn ").append(m.turn()).append(" — ").append(m.title()).append("\n").append(m.body()).append("\n\n");
        if (!good.isEmpty()) {
            md.append("**What went well**\n");
            for (String s : good.subList(0, Math.min(4, good.size()))) md.append("- ").append(s).append("\n");
            if (landDropsPossible > 0 && landDropsHit == landDropsPossible) md.append("- You hit every land drop you could.\n");
            md.append("\n");
        }

        md.append(roleSection(g, won, issues, firstSpellTurn));

        md.append("## Game flow\n");
        if (mulligans > 0) md.append("- You mulliganed ").append(mulligans).append(" time").append(mulligans > 1 ? "s" : "")
                .append(keptSize != null ? " and kept " + keptSize : "").append(".\n");
        if (landDropsPossible > 0) md.append("- Land drops: ").append(landDropsHit).append(" of ").append(landDropsPossible).append(" turns where you had a land.\n");
        if (firstSpellTurn > 0) md.append("- First spell on your turn ").append(firstSpellTurn).append(".")
                .append(firstSpellTurn >= 4 ? " That is slow; most decks want to do something by their second or third turn." : "").append("\n");
        if (screwTurns >= 2) md.append("- You were **short on lands** for ").append(screwTurns).append(" turns. If that happens often, play a land or two more, or mulligan hands with fewer than ").append(isCommander(g) ? "three" : "two").append(" lands.\n");
        if (floodTurns >= 2) md.append("- You **flooded** (only lands in hand) for ").append(floodTurns).append(" turns. Card draw or mana sinks help; or try one land fewer.\n");
        if (!damageToMe.isEmpty()) md.append("- Most damage to you: ").append(topN(damageToMe, 3)).append(".\n");
        if (!removalOnMe.isEmpty()) md.append("- Opponent removal used on your cards: ").append(String.join(", ", removalOnMe.keySet())).append(".\n");
        if (!damageByMe.isEmpty()) md.append("- Your best damage dealers: ").append(topN(damageByMe, 3)).append(".\n");
        md.append("\n");

        md.append("## Deck notes\n").append(deckNotes(g)).append("\n");

        if (g.has("match")) md.append(sideboardSection(g, log, won));

        md.append("## Practice focus\n");
        List<String> focus = new ArrayList<>();
        if (issues.containsKey("land drops")) focus.add("**Land first.** At the start of each main phase, play your land before anything else unless you have a reason not to.");
        if (issues.containsKey("unused mana")) focus.add("**Spend your mana.** Before you pass the turn, count untapped lands and look for a play that uses them.");
        if (issues.containsKey("missed attacks")) focus.add("**Take free damage.** When an opponent has no untapped blockers, attacking costs you nothing (watch for flash creatures and tricks).");
        if (screwTurns >= 2 || floodTurns >= 2) focus.add("**Mulligan and land count.** Keep hands with " + (isCommander(g) ? "3–5" : "2–4") + " lands and some early plays.");
        if (firstSpellTurn >= 4) focus.add("**Curve out.** Plan your first three turns from your opening hand.");
        if (focus.isEmpty()) focus.add("Your fundamentals looked solid this game. Try a harder difficulty or a stronger opponent deck.");
        for (String f : focus.subList(0, Math.min(3, focus.size()))) md.append("- ").append(f).append("\n");
        return md.toString();
    }

    private static String mainLesson(Map<String, Integer> issues, int screw, int flood, int mulls, boolean won) {
        if (issues.getOrDefault("land drops", 0) > 0) return "Biggest lesson: don't miss land drops when you have a land in hand.";
        if (issues.getOrDefault("missed attacks", 0) > 0) return "Biggest lesson: attack when the opponent has nothing to block with.";
        if (issues.getOrDefault("unused mana", 0) > 1) return "Biggest lesson: use your mana every turn; you often had spells you could have cast.";
        if (screw >= 2) return "You were stuck on lands, which often decides a game by itself; look at your land count and mulligans.";
        if (flood >= 2) return "You drew too many lands; consider more card draw or one land fewer.";
        if (mulls >= 2) return "A double mulligan is a big handicap; check that the deck's mana is consistent.";
        return won ? "Solid fundamentals throughout." : "No basic mistakes stood out; the game was decided by the matchup and the cards drawn.";
    }

    private String deckNotes(JsonNode g) {
        StringBuilder sb = new StringBuilder();
        JsonNode deck = g.path("playerDeck");
        List<String> cards = new ArrayList<>();
        int total = 0, lands = 0, creatures = 0, interaction = 0, draw = 0, ramp = 0, cmcSum = 0, spells = 0;
        Iterator<Map.Entry<String, JsonNode>> it = deck.fields();
        while (it.hasNext()) {
            var e = it.next();
            if (!e.getValue().isArray() || e.getKey().equalsIgnoreCase("sideboard")) continue;
            for (JsonNode c : e.getValue()) {
                String line = c.asText();
                Matcher m = Pattern.compile("^(\\d+)\\s+(.+)$").matcher(line);
                int n = 1; String name = line;
                if (m.matches()) { n = Integer.parseInt(m.group(1)); name = m.group(2); }
                CardInfo.Info ci = CardInfo.of(name);
                total += n; cards.add(name);
                if (ci.land()) lands += n;
                else { spells += n; cmcSum += ci.cmc() * n; }
                if (ci.creature()) creatures += n;
                if (ci.removal() || ci.counter()) interaction += n;
                if (ci.draw()) draw += n;
                if (ci.ramp()) ramp += n;
            }
        }
        if (total == 0) return "No deck list in the record.\n";
        double avg = spells == 0 ? 0 : (double) cmcSum / spells;
        sb.append(String.format("- %d cards: %d lands, %d creatures, %d removal/counters, %d card draw, %d ramp. Average mana value %.1f.\n",
                total, lands, creatures, interaction, draw, ramp, avg));
        boolean cmdr = total >= 95;
        int idealLands = cmdr ? (int) Math.round(33 + avg * 1.2) : (int) Math.round(16 + avg * 1.5);
        if (cmdr && ramp >= 10) idealLands -= 2;
        if (Math.abs(lands - idealLands) >= (cmdr ? 2 : 3))
            sb.append("- With that curve, about **").append(idealLands).append(" lands** is typical; you run ").append(lands).append(".\n");
        if (cmdr && interaction < 8) sb.append("- Commander games are long and full of threats; 8–12 removal spells is a common target.\n");
        if (!cmdr && interaction < 4 && creatures < 20) sb.append("- Very little interaction; you may struggle to stop opposing threats.\n");

        sb.append(manaSources(deck, cmdr));
        sb.append(proComparison(g, deck, cmdr));

        // how your cards have performed across your games with this deck
        String deckName = deck.path("name").asText();
        Map<String, int[]> perf = new HashMap<>(); int games = 0;
        File[] files = gamesDir.listFiles((d, n) -> n.endsWith(".json"));
        if (files != null) for (File f : files) {
            try {
                JsonNode r = JSON.readTree(f);
                if (!deckName.equals(r.path("playerDeck").path("name").asText())) continue;
                games++;
                boolean w = "You".equals(r.path("winner").asText());
                Set<String> castHere = new HashSet<>();
                for (JsonNode l : r.path("log")) {
                    Matcher m = CAST.matcher(l.asText());
                    if (m.matches() && m.group(1).equals("You")) castHere.add(m.group(2));
                }
                for (String c : castHere) { int[] p = perf.computeIfAbsent(c, k -> new int[2]); p[0]++; if (w) p[1]++; }
            } catch (Exception ignored) { }
        }
        if (games >= 3) {
            List<Map.Entry<String, int[]>> rows = perf.entrySet().stream().filter(e -> e.getValue()[0] >= 2).toList();
            List<Map.Entry<String, int[]>> best = rows.stream().sorted((a, b) -> Double.compare(rate(b.getValue()), rate(a.getValue()))).limit(3).toList();
            List<Map.Entry<String, int[]>> worst = rows.stream().sorted(Comparator.comparingDouble(e -> rate(e.getValue()))).limit(3).toList();
            sb.append("- Across your ").append(games).append(" games with this deck, you win most when you cast: ").append(fmt(best)).append(".\n");
            if (!worst.isEmpty() && rate(worst.get(0).getValue()) < 0.5)
                sb.append("- Weakest so far: ").append(fmt(worst)).append(". Small samples, but worth watching.\n");
        }
        return sb.toString();
    }


    // ------------------------------------------------------------------ expert knowledge

    /** Best-of-3: how you sideboarded, what the opponent did, and the plan for the next game. */
    private String sideboardSection(JsonNode g, List<String> log, boolean won) {
        JsonNode mi = g.path("match");
        int game = mi.path("game").asInt(1);
        StringBuilder sb = new StringBuilder("## Sideboarding (game ").append(game).append(" of a best of ").append(mi.path("bestOf").asInt(3))
                .append(", match score ").append(mi.path("score").asText()).append(" — you first)\n");
        JsonNode pd = g.path("playerDeck");
        Map<String, Integer> main = counts(pd), side = new LinkedHashMap<>();
        for (JsonNode c : pd.path("sideboard")) {
            Matcher mm = Pattern.compile("^(\\d+)\\s+(.+)$").matcher(c.asText());
            if (mm.matches()) side.merge(mm.group(2), Integer.parseInt(mm.group(1)), Integer::sum);
        }
        String opp = g.path("opponentDeck").path("name").asText("");
        Map<String, Integer> oppSeen = SideboardPlanner.seenCards(log, opponentName(g));
        if (side.isEmpty()) {
            sb.append("- Your deck has no sideboard. Add up to 15 cards (answers to the decks you lose to most) to get the most out of best-of-3 matches.\n\n");
            return sb.toString();
        }
        SideboardPlanner.Plan rec = SideboardPlanner.heuristic(main, side, oppSeen, SideboardPlanner.maxSwaps(main));
        if (game > 1) {
            SideboardPlanner.Plan mine = planOf(mi.path("yourSideboard"));
            sb.append("- You ").append(mine.empty() ? "kept your main deck unchanged" : "sideboarded " + mine.describe()).append(".\n");
            if (!mine.empty()) {
                Map<String, Integer> cast = new LinkedHashMap<>();
                for (String l : log) { var m = java.util.regex.Pattern.compile("^STACK_ADD: You cast (.+?)(?: targeting.*)?$").matcher(l); if (m.find() && mine.in().containsKey(m.group(1))) cast.merge(m.group(1), 1, Integer::sum); }
                if (!cast.isEmpty()) sb.append("- Sideboard cards you got to cast: ").append(SideboardPlanner.fmt(cast)).append(".\n");
                else sb.append("- None of the cards you brought in were cast this game").append(won ? "." : " — check whether they were stuck in your library or too slow for this matchup.").append("\n");
            }
            SideboardPlanner.Plan ai = planOf(mi.path("opponentSideboard"));
            if (!ai.empty()) sb.append("- Your opponent sideboarded ").append(ai.describe()).append(".\n");
            Set<String> recIn = rec.in().keySet(), mineIn = mine.in().keySet();
            Set<String> missed = new LinkedHashSet<>(recIn); missed.removeAll(mineIn);
            Set<String> extra = new LinkedHashSet<>(mineIn); extra.removeAll(recIn);
            if (!missed.isEmpty()) {
                sb.append("- Worth considering: ").append(String.join(", ", missed)).append(".\n");
                for (String r : rec.reasons()) for (String c : missed) if (r.startsWith("+" + c + " ")) { sb.append("  - ").append(r).append("\n"); break; }
            }
            if (!extra.isEmpty() && !won) sb.append("- Less clearly useful in this matchup: ").append(String.join(", ", extra)).append(".\n");
        }
        // your plan history against this opponent
        try {
            var store = SideboardPlanner.loadStore(new File(gamesDir.getParentFile(), "sideboard/" + Learning.keyOfList(main) + ".json"));
            int games = 0, wins = 0;
            for (JsonNode n : store.path("vs:" + opp).path("plans")) { games += n.path("games").asInt(); wins += n.path("wins").asInt(); }
            if (games >= 2) sb.append("- Your post-sideboard record against ").append(opp).append(": ").append(wins).append("–").append(games - wins).append(".\n");
        } catch (Exception ignored) { }
        if (!mi.path("matchOver").asBoolean(false)) {
            sb.append("\n**Plan for game ").append(game + 1).append(":** ");
            if (rec.empty()) sb.append("stay with your main deck — none of your sideboard cards is clearly better against what they showed.\n");
            else {
                sb.append(rec.describe()).append(".\n");
                for (String r : rec.reasons()) sb.append("  - ").append(r).append("\n");
            }
            sb.append("  - ").append(won ? "You won this game, so they're likely to play first next game; favour cheap interaction over slow cards."
                    : "You lost this game, so you'll likely be on the play; proactive threats get better.").append("\n");
        }
        sb.append("\n");
        return sb.toString();
    }

    private static String opponentName(JsonNode g) {
        for (JsonNode l : g.path("log")) {
            var m = java.util.regex.Pattern.compile("^STACK_ADD: (Opponent.*?) cast ").matcher(l.asText());
            if (m.find()) return m.group(1);
        }
        return "Opponent (" + g.path("difficulty").asText("medium") + ")";
    }

    private static SideboardPlanner.Plan planOf(JsonNode n) {
        Map<String, Integer> in = new LinkedHashMap<>(), out = new LinkedHashMap<>();
        n.path("in").fields().forEachRemaining(e -> in.put(e.getKey(), e.getValue().asInt()));
        n.path("out").fields().forEachRemaining(e -> out.put(e.getKey(), e.getValue().asInt()));
        List<String> reasons = new ArrayList<>();
        n.path("reasons").forEach(r -> reasons.add(r.asText()));
        return SideboardPlanner.plan(in, out, reasons, n.path("source").asText(""));
    }

    /** Card name → copies for the main deck (and commander) of a decklist in a game record. */
    static Map<String, Integer> counts(JsonNode deck) {
        Map<String, Integer> m = new LinkedHashMap<>();
        Iterator<Map.Entry<String, JsonNode>> it = deck.fields();
        while (it.hasNext()) {
            var e = it.next();
            if (!e.getValue().isArray() || e.getKey().equalsIgnoreCase("sideboard")) continue;
            for (JsonNode c : e.getValue()) {
                Matcher mm = Pattern.compile("^(\\d+)\\s+(.+)$").matcher(c.asText());
                if (mm.matches()) m.merge(mm.group(2), Integer.parseInt(mm.group(1)), Integer::sum);
                else m.merge(c.asText(), 1, Integer::sum);
            }
        }
        return m;
    }

    private static int speedRank(LocalLearner.Profile p) {
        return switch (LocalLearner.base(p)) { case "Burn" -> 5; case "Aggro" -> 4; case "Midrange" -> 3; case "Ramp" -> 2; default -> 1; };
    }

    /**
     * Mike Flores' "Who's the Beatdown?" (1999): in any matchup one deck must be the aggressor and the other the
     * controller, and misjudging your role is a classic way to lose. The faster, lower-curve deck is the beatdown.
     */
    private String roleSection(JsonNode g, boolean won, Map<String, Integer> issues, int firstSpellTurn) {
        Map<String, Integer> mine = counts(g.path("playerDeck"));
        if (mine.isEmpty()) return "";
        boolean cmdr = isCommander(g);
        LocalLearner.Profile me = LocalLearner.analyse(mine, cmdr);
        List<JsonNode> opps = new ArrayList<>();
        if (g.path("opponentDecks").isArray() && g.path("opponentDecks").size() > 0) g.path("opponentDecks").forEach(opps::add);
        else opps.add(g.path("opponentDeck"));
        LocalLearner.Profile fastest = null;
        for (JsonNode o : opps) {
            Map<String, Integer> c = counts(o);
            if (c.size() < 10) continue;
            LocalLearner.Profile p = LocalLearner.analyse(c, cmdr);
            if (fastest == null || speedRank(p) > speedRank(fastest) || speedRank(p) == speedRank(fastest) && p.avgCmc() < fastest.avgCmc()) fastest = p;
        }
        if (fastest == null) return "";
        int a = speedRank(me), b = speedRank(fastest);
        boolean beatdown = a > b || (a == b && me.avgCmc() + 0.3 < fastest.avgCmc());
        boolean mirror = a == b && Math.abs(me.avgCmc() - fastest.avgCmc()) <= 0.3;
        StringBuilder sb = new StringBuilder("## Your role this game\n");
        sb.append(String.format("Your deck looks like **%s** (average mana value %.1f); %s looks like **%s** (%.1f). ",
                LocalLearner.base(me), me.avgCmc(), opps.size() > 1 ? "the fastest opponent" : "the opponent", LocalLearner.base(fastest), fastest.avgCmc()));
        if (mirror) sb.append("That's close to a mirror: the player who gets ahead on board or cards first usually gets to be the beatdown, so fight for tempo early.");
        else if (beatdown) {
            sb.append("Following Mike Flores' classic *Who's the Beatdown?* principle, **you are the beatdown**: you win by ending the game before their stronger late game takes over. "
                    + "Spend removal on blockers, keep attacking, and don't hold back creatures \"just in case\".");
            if (issues.containsKey("missed attacks")) sb.append(" Skipping free attacks hurts the beatdown deck most.");
            if (firstSpellTurn >= 3) sb.append(" A slow start is costly in this role; mulligan towards hands with early plays.");
        } else {
            sb.append("Following Mike Flores' classic *Who's the Beatdown?* principle, **you are the control deck**: your cards are better in a long game, so your job is to survive. "
                    + "Trade creatures, block early, use removal on their threats, and treat your life total as a resource you spend slowly.");
            if (!won) sb.append(" When the control deck loses, it's usually from racing instead of stabilising, or tapping out for threats while the aggressor still had gas.");
        }
        return sb.append("\n\n").toString();
    }

    /**
     * Frank Karsten's coloured-source guideline (60-card decks, about 90% to cast the spell on curve): e.g. C on
     * turn 1 = 14 sources, CC on turn 2 = 21, 1CC on turn 3 = 18. Commander numbers are scaled for 99 cards.
     */
    private static final Map<String, Integer> KARSTEN = Map.ofEntries(
            Map.entry("1/1", 14), Map.entry("1/2", 13), Map.entry("1/3", 12), Map.entry("1/4", 10), Map.entry("1/5", 9),
            Map.entry("2/2", 21), Map.entry("2/3", 18), Map.entry("2/4", 16), Map.entry("2/5", 15),
            Map.entry("3/3", 23), Map.entry("3/4", 20), Map.entry("3/5", 19));

    private String manaSources(JsonNode deck, boolean cmdr) {
        Map<String, Integer> c = counts(deck);
        Map<Character, Integer> sources = new LinkedHashMap<>();
        for (var e : c.entrySet()) {
            CardInfo.Info ci = CardInfo.of(e.getKey());
            if (!ci.land() && !(cmdr && ci.manaSource())) continue;
            for (char col : ci.produces().toCharArray()) sources.merge(col, e.getValue(), Integer::sum);
        }
        StringBuilder sb = new StringBuilder();
        for (char col : "WUBRG".toCharArray()) {
            int need = 0; String card = null, cost = null; int turn = 0;
            for (var e : c.entrySet()) {
                CardInfo.Info ci = CardInfo.of(e.getKey());
                if (!ci.spell() || ci.cmc() == 0 || ci.cmc() > 5) continue;
                if (!cmdr && e.getValue() < 2) continue; // one-ofs don't drive a 60-card mana base
                int pips = Math.min(3, ci.pips(col));
                if (pips == 0) continue;
                Integer n = KARSTEN.get(pips + "/" + Math.max(pips, ci.cmc()));
                if (n == null) continue;
                if (cmdr) n = (int) Math.round(n * 1.55);
                if (n > need) { need = n; card = ci.name(); cost = ci.cost(); turn = Math.max(pips, ci.cmc()); }
            }
            int have = sources.getOrDefault(col, 0);
            if (card != null && have < need - 1) {
                sb.append(String.format("- **Colour sources (%s):** casting %s (%s) on turn %d reliably takes about **%d %s sources** by Frank Karsten's mana-base maths; you have %d. "
                        + "Expect to be stuck with it in hand more often than you'd like.\n", colourName(col), card, cost, turn, need, colourName(col).toLowerCase(Locale.ROOT), have));
            }
        }
        return sb.toString();
    }

    private static String colourName(char c) {
        return switch (c) { case 'W' -> "White"; case 'U' -> "Blue"; case 'B' -> "Black"; case 'R' -> "Red"; default -> "Green"; };
    }

    /** Compares the deck with World Championship / Pro Tour top-8 decks of the same style in the same format. */
    private String proComparison(JsonNode g, JsonNode deck, boolean cmdr) {
        if (cmdr || pro.isEmpty()) return "";
        String format = g.path("format").asText();
        Map<String, Integer> mine = counts(deck);
        LocalLearner.Profile me = LocalLearner.analyse(mine, false);
        List<LocalLearner.Profile> same = new ArrayList<>(); List<String> names = new ArrayList<>();
        for (MetaDecks.MetaDeck m : pro) {
            if (!m.format().equals(format)) continue;
            LocalLearner.Profile p = LocalLearner.analyse(m.deck());
            if (LocalLearner.base(p).equals(LocalLearner.base(me))) { same.add(p); names.add(m.deck().getName()); }
        }
        if (same.size() < 2) return "";
        double lands = same.stream().mapToInt(LocalLearner.Profile::lands).average().orElse(0);
        double cmc = same.stream().mapToDouble(LocalLearner.Profile::avgCmc).average().orElse(0);
        double inter = same.stream().mapToInt(p -> p.removal() + p.counters()).average().orElse(0);
        double crea = same.stream().mapToInt(LocalLearner.Profile::creatures).average().orElse(0);
        StringBuilder sb = new StringBuilder();
        sb.append(String.format("- **Compared with %d %s decks that made a World Championship / Pro Tour top 8 in %s** (e.g. %s): they average %.1f lands, mana value %.1f, %.0f creatures and %.0f removal/counters.",
                same.size(), LocalLearner.base(me).toLowerCase(Locale.ROOT), format, names.get(0), lands, cmc, crea, inter));
        List<String> diffs = new ArrayList<>();
        if (Math.abs(me.lands() - lands) >= 2) diffs.add(String.format("you run %d lands (%s)", me.lands(), me.lands() > lands ? "more" : "fewer"));
        if (Math.abs(me.avgCmc() - cmc) >= 0.4) diffs.add(String.format("your curve is %s (%.1f)", me.avgCmc() > cmc ? "higher" : "lower", me.avgCmc()));
        if (me.removal() + me.counters() + 4 <= inter) diffs.add("you have noticeably less interaction (" + (me.removal() + me.counters()) + ")");
        if (!diffs.isEmpty()) sb.append(" By comparison ").append(String.join(", ", diffs)).append(".");
        return sb.append("\n").toString();
    }

    private static double rate(int[] p) { return p[0] == 0 ? 0 : (double) p[1] / p[0]; }
    private static String fmt(List<Map.Entry<String, int[]>> rows) {
        List<String> out = new ArrayList<>();
        for (var e : rows) out.add(e.getKey() + " (won " + e.getValue()[1] + " of " + e.getValue()[0] + ")");
        return out.isEmpty() ? "not enough data yet" : String.join(", ", out);
    }

    private static boolean isCommander(JsonNode g) { return g.path("format").asText().startsWith("Commander"); }
    private static JsonNode player(JsonNode s, String name) {
        for (JsonNode p : s.path("players")) if (p.path("name").asText().equals(name)) return p;
        return null;
    }
    private static List<String> strings(JsonNode arr) {
        List<String> out = new ArrayList<>();
        for (JsonNode n : arr) out.add(n.asText());
        return out;
    }
    private static String list(List<String> xs) {
        List<String> b = xs.stream().map(CardInfo::clean).distinct().map(x -> "**" + x + "**").toList();
        if (b.size() <= 1) return b.isEmpty() ? "" : b.get(0);
        return String.join(", ", b.subList(0, b.size() - 1)) + " and " + b.get(b.size() - 1);
    }
    private static String top(Map<String, Integer> m) {
        return m.entrySet().stream().max(Map.Entry.comparingByValue()).map(Map.Entry::getKey).orElse(null);
    }
    private static String topN(Map<String, Integer> m, int n) {
        List<String> out = new ArrayList<>();
        m.entrySet().stream().sorted(Map.Entry.<String, Integer>comparingByValue().reversed()).limit(n)
                .forEach(e -> out.add(e.getKey() + " (" + e.getValue() + ")"));
        return String.join(", ", out);
    }
}
