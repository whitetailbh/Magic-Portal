package portal;

import forge.card.MagicColor;
import forge.game.GameEntityView;
import forge.game.GameView;
import forge.game.card.CardView;
import forge.game.card.CardView.CardStateView;
import forge.game.card.CounterType;
import forge.game.combat.CombatView;
import forge.game.player.PlayerView;
import forge.game.spellability.StackItemView;
import forge.game.zone.ZoneType;
import forge.gamemodes.match.Selection;
import forge.trackable.TrackableObject;

import java.util.*;

/** Turns Forge's GameView into a plain JSON-friendly map for the browser, hiding what the player may not see. */
public final class StateSerializer {
    private StateSerializer() {}

    public static Map<String, Object> serialize(WebGuiGame gui) {
        GameView g = gui.getGameView();
        Map<String, Object> s = new LinkedHashMap<>();
        if (g == null) return s;
        PlayerView me = gui.me;
        s.put("turn", g.getTurn());
        s.put("phase", g.getPhase() == null ? null : g.getPhase().name());
        s.put("phaseName", g.getPhase() == null ? "" : g.getPhase().nameForUi);
        s.put("activePlayerId", g.getPlayerTurn() == null ? null : g.getPlayerTurn().getId());
        s.put("meId", me == null ? null : me.getId());
        s.put("gameOver", g.isGameOver());
        if (g.isGameOver()) s.put("winner", g.getWinningPlayerName());

        List<Map<String, Object>> players = new ArrayList<>();
        for (PlayerView p : g.getPlayers()) players.add(player(gui, p, me != null && p.getId() == me.getId()));
        s.put("players", players);

        List<Map<String, Object>> stack = new ArrayList<>();
        if (g.getStack() != null) {
            for (StackItemView si : g.getStack()) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("id", si.getId());
                m.put("text", si.getText());
                if (si.getSourceCard() != null) m.put("card", card(gui, si.getSourceCard()));
                m.put("controllerId", si.getActivatingPlayer() == null ? null : si.getActivatingPlayer().getId());
                stack.add(m);
            }
        }
        s.put("stack", stack);

        CombatView combat = g.getCombat();
        List<Map<String, Object>> fights = new ArrayList<>();
        if (combat != null) {
            for (CardView a : combat.getAttackers()) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("attackerId", a.getId());
                GameEntityView d = combat.getDefender(a);
                m.put("defender", d == null ? null : d.toString());
                m.put("defenderId", d == null ? null : d.getId());
                List<Integer> bl = new ArrayList<>();
                var blockers = combat.getBlockers(a);
                if (blockers != null) for (CardView b : blockers) bl.add(b.getId());
                m.put("blockerIds", bl);
                fights.add(m);
            }
        }
        s.put("combat", fights);

        Map<String, Object> prompt = new LinkedHashMap<>();
        prompt.put("text", gui.promptText);
        prompt.put("cardId", gui.promptCardId);
        prompt.put("ok", Map.of("label", nz(gui.okLabel), "enabled", gui.okEnabled));
        prompt.put("cancel", Map.of("label", nz(gui.cancelLabel), "enabled", gui.cancelEnabled));
        Selection sel = gui.getSelection();
        List<Integer> selectable = new ArrayList<>(), chosen = new ArrayList<>(), actionable = new ArrayList<>(), targets = new ArrayList<>();
        if (sel != null) {
            for (CardView c : sel.cards()) selectable.add(c.getId());
            for (TrackableObject t : sel.chosen()) chosen.add(t.getId());
            for (CardView c : sel.actionable()) actionable.add(c.getId());
            for (TrackableObject t : sel.targets()) if (t instanceof PlayerView || t instanceof StackItemView) targets.add(t.getId());
        }
        prompt.put("selectable", selectable);
        // cards offered from zones the table doesn't show (library, sideboard...): send them so the browser can list them
        List<Map<String, Object>> offscreen = new ArrayList<>();
        if (sel != null) for (CardView c : sel.cards()) {
            ZoneType z = c.getZone();
            if (z == null || !(z == ZoneType.Hand || z == ZoneType.Battlefield || z == ZoneType.Graveyard || z == ZoneType.Exile || z == ZoneType.Command || z == ZoneType.Stack)
                    || (z == ZoneType.Hand && me != null && c.getController() != null && c.getController().getId() != me.getId())) {
                Map<String, Object> cm = card(gui, c);
                cm.put("zone", z == null ? "" : z.getTranslatedName());
                offscreen.add(cm);
            }
        }
        prompt.put("offscreen", offscreen);
        prompt.put("chosen", chosen);
        prompt.put("actionable", actionable);
        prompt.put("playerTargets", targets);
        s.put("prompt", prompt);

        List<String> log = new ArrayList<>();
        if (g.getGameLog() != null) {
            var entries = g.getGameLog().getLogEntries(null);
            for (var e : entries) {
                if (e.type() == forge.game.GameLogEntryType.PHASE || e.type() == forge.game.GameLogEntryType.MANA) continue;
                log.add(e.message());
                if (log.size() >= 60) break;
            }
        }
        s.put("log", log);
        return s;
    }

    private static Map<String, Object> player(WebGuiGame gui, PlayerView p, boolean isMe) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", p.getId());
        m.put("name", p.getName());
        m.put("life", p.getLife());
        m.put("isMe", isMe);
        m.put("lost", p.getHasLost());
        m.put("hasPriority", p.getHasPriority());
        m.put("poison", p.getCounters(CounterType.getType("POISON")));
        Map<String, Integer> pool = new LinkedHashMap<>();
        for (byte c : MagicColor.WUBRGC) {
            int n = p.getMana(c);
            if (n > 0) pool.put(MagicColor.toShortString(c), n);
        }
        m.put("manaPool", pool);
        m.put("libraryCount", p.getZoneSize(ZoneType.Library));
        m.put("handCount", p.getZoneSize(ZoneType.Hand));
        m.put("hand", cards(gui, p.getHand(), isMe));
        m.put("battlefield", cards(gui, p.getBattlefield(), true));
        m.put("graveyard", cards(gui, p.getGraveyard(), true));
        m.put("exile", cards(gui, p.getExile(), true));
        m.put("command", cards(gui, p.getCommand(), true));
        // Commander: each commander's cast count (tax = 2 per earlier cast) and the commander damage this player has taken
        List<Map<String, Object>> cmdrs = new ArrayList<>();
        if (p.getCommanders() != null) for (CardView c : p.getCommanders()) {
            int casts = p.getCommanderCast(c);
            cmdrs.add(Map.of("id", c.getId(), "name", c.getName(), "casts", casts, "tax", 2 * casts));
        }
        m.put("commanders", cmdrs);
        List<Map<String, Object>> taken = new ArrayList<>();
        List<PlayerView> everyone = new ArrayList<>(); everyone.add(p);
        if (p.getOpponents() != null) everyone.addAll(p.getOpponents());
        for (PlayerView o : everyone) {
            if (o.getCommanders() == null) continue;
            for (CardView c : o.getCommanders()) {
                int dmg = p.getCommanderDamage(c);
                if (dmg > 0) taken.add(Map.of("commander", c.getName(), "damage", dmg));
            }
        }
        m.put("commanderDamage", taken);
        return m;
    }

    private static List<Map<String, Object>> cards(WebGuiGame gui, Iterable<CardView> cs, boolean visibleZone) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (cs == null) return out;
        for (CardView c : cs) {
            if (!visibleZone && !gui.mayView(c)) {
                out.add(Map.of("id", c.getId(), "hidden", true));
            } else {
                out.add(card(gui, c));
            }
        }
        return out;
    }

    static Map<String, Object> card(WebGuiGame gui, CardView c) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", c.getId());
        if (c.isFaceDown() && !gui.mayView(c)) {
            m.put("name", "Face-down card");
            m.put("faceDown", true);
            m.put("tapped", c.isTapped());
            return m;
        }
        CardStateView st = c.getCurrentState();
        m.put("name", c.getName());
        m.put("imageName", st.getName());
        m.put("set", st.getSetCode());
        if (st.getState() == forge.card.CardStateName.Backside) m.put("back", true);
        m.put("manaCost", st.getManaCost() == null ? "" : st.getManaCost().toString());
        m.put("type", st.getType() == null ? "" : st.getType().toString());
        m.put("text", c.getText());
        if (st.isCreature()) { m.put("power", st.getPower()); m.put("toughness", st.getToughness()); }
        if (st.isPlaneswalker()) m.put("loyalty", st.getLoyalty());
        m.put("isLand", st.isLand());
        m.put("isCreature", st.isCreature());
        m.put("tapped", c.isTapped());
        m.put("sick", c.isSick());
        m.put("damage", c.getDamage());
        m.put("attacking", c.isAttacking());
        m.put("blocking", c.isBlocking());
        m.put("faceDown", c.isFaceDown());
        m.put("token", c.isToken());
        if (c.getAttachedTo() != null) m.put("attachedTo", c.getAttachedTo().getId());
        if (c.getController() != null) m.put("controllerId", c.getController().getId());
        var counters = c.getCounters();
        if (counters != null && !counters.isEmpty()) {
            Map<String, Integer> cm = new LinkedHashMap<>();
            for (var e : counters.entrySet()) cm.put(e.getElement().getName(), e.getCount());
            m.put("counters", cm);
        }
        return m;
    }

    private static String nz(String s) { return s == null ? "" : s; }
}
