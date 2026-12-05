package portal;

import com.fasterxml.jackson.databind.JsonNode;
import forge.LobbyPlayer;
import forge.deck.CardPool;
import forge.game.GameEntityView;
import forge.game.card.CardView;
import forge.game.card.IHasCardView;
import forge.game.event.GameEvent;
import forge.game.phase.PhaseType;
import forge.game.player.DelayedReveal;
import forge.game.player.IHasIcon;
import forge.game.player.PlayerView;
import forge.game.spellability.SpellAbilityView;
import forge.game.zone.ZoneType;
import forge.gamemodes.match.AbstractGuiGame;
import forge.gamemodes.match.Selection;
import forge.item.PaperCard;
import forge.localinstance.skin.FSkinProp;
import forge.trackable.TrackableCollection;
import forge.util.FSerializableFunction;
import forge.util.ITriggerEvent;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Forge's view of "the screen" for one human player, implemented by forwarding everything to a browser.
 * Non-blocking callbacks mark the state dirty (a snapshot is pushed shortly after); blocking dialogs send a
 * prompt to the browser and park the game thread until the browser answers.
 */
public class WebGuiGame extends AbstractGuiGame {

    /** Where messages for the browser go. */
    public interface Outbox { void send(Map<String, Object> msg); }

    private final GameSession session;
    private volatile Outbox outbox;
    private final AtomicInteger promptIds = new AtomicInteger();
    private final Map<Integer, CompletableFuture<JsonNode>> pending = new ConcurrentHashMap<>();
    private final Map<Integer, Map<String, Object>> pendingPrompts = new ConcurrentHashMap<>();

    // prompt bar state (the "input" Forge is currently waiting on)
    volatile String promptText = "";
    volatile Integer promptCardId = null;
    volatile String okLabel = "OK", cancelLabel = "Cancel";
    volatile boolean okEnabled = false, cancelEnabled = false;
    volatile PlayerView me;

    private final ScheduledExecutorService pusher = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "portal-push"); t.setDaemon(true); return t;
    });
    private volatile boolean pushScheduled = false;

    /** Phases where the client stops to get priority when the stack is empty. Everything else auto-passes. */
    private final Set<PhaseType> myStops = EnumSet.of(PhaseType.MAIN1, PhaseType.COMBAT_DECLARE_BLOCKERS, PhaseType.MAIN2);
    private final Set<PhaseType> oppStops = EnumSet.of(PhaseType.COMBAT_DECLARE_ATTACKERS, PhaseType.COMBAT_DECLARE_BLOCKERS, PhaseType.END_OF_TURN);

    public WebGuiGame(GameSession session) { this.session = session; }

    public void setOutbox(Outbox outbox) {
        this.outbox = outbox;
        // re-send anything still waiting on an answer (e.g. after a page reload)
        pendingPrompts.values().forEach(this::send);
        markDirty();
    }

    void send(Map<String, Object> msg) {
        Outbox o = outbox;
        if (o != null) {
            try { o.send(msg); } catch (Exception e) { System.err.println("send failed: " + e); }
        }
    }

    // ---------------------------------------------------------------- state push

    public void markDirty() {
        if (pushScheduled) return;
        pushScheduled = true;
        pusher.schedule(() -> {
            pushScheduled = false;
            for (int attempt = 0; attempt < 3; attempt++) {
                try {
                    send(Map.of("type", "state", "state", StateSerializer.serialize(this)));
                    session.checkEliminated();
                    return;
                } catch (ConcurrentModificationException | NullPointerException e) {
                    // the game thread changed something mid-read; try again
                }
            }
        }, 60, TimeUnit.MILLISECONDS);
    }

    public Set<PhaseType> getStops(boolean myTurn) { return myTurn ? myStops : oppStops; }

    public void setStops(boolean myTurn, Collection<PhaseType> phases) {
        Set<PhaseType> s = getStops(myTurn);
        synchronized (s) { s.clear(); s.addAll(phases); }
    }

    // ---------------------------------------------------------------- blocking prompts

    /** Sends a prompt and blocks the calling (game) thread until the browser answers. */
    JsonNode ask(Map<String, Object> prompt) {
        int id = promptIds.incrementAndGet();
        Map<String, Object> msg = new LinkedHashMap<>(prompt);
        msg.put("type", "prompt");
        msg.put("id", id);
        CompletableFuture<JsonNode> f = new CompletableFuture<>();
        pending.put(id, f);
        pendingPrompts.put(id, msg);
        send(msg);
        try {
            return f.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } catch (ExecutionException e) {
            return null;
        } finally {
            pending.remove(id);
            pendingPrompts.remove(id);
        }
    }

    public void answer(int id, JsonNode answer) {
        CompletableFuture<JsonNode> f = pending.get(id);
        if (f != null) f.complete(answer);
    }

    public void cancelAllPrompts() {
        pending.values().forEach(f -> f.complete(null));
        pusher.shutdownNow();
    }

    static Map<String, Object> option(Object o, FSerializableFunction<Object, String> display) {
        Map<String, Object> m = new LinkedHashMap<>();
        String label;
        if (display != null) label = display.apply(o);
        else if (o instanceof CardView c) label = c.getName() + (c.getZone() != null ? " (" + c.getZone().getTranslatedName() + ")" : "");
        else if (o instanceof PlayerView p) label = p.getName();
        else label = String.valueOf(o);
        m.put("label", label);
        if (o instanceof CardView c) m.put("cardId", c.getId());
        else if (o instanceof IHasCardView h && h.getCardView() != null) m.put("cardId", h.getCardView().getId());
        if (o instanceof PlayerView p) m.put("playerId", p.getId());
        return m;
    }

    @SuppressWarnings("unchecked")
    private static <T> List<Map<String, Object>> options(Collection<T> items, FSerializableFunction<T, String> display) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (T t : items) out.add(option(t, (FSerializableFunction<Object, String>) display));
        return out;
    }

    private static List<Integer> indices(JsonNode answer) {
        List<Integer> out = new ArrayList<>();
        if (answer != null && answer.has("indices")) answer.get("indices").forEach(n -> out.add(n.asInt()));
        return out;
    }

    private void record(String what, Object detail) { session.recordDecision(what, detail); }

    @Override
    public <T> List<T> getChoices(String message, int min, int max, List<T> choices, List<T> selected, FSerializableFunction<T, String> display) {
        if (choices == null || choices.isEmpty()) return new ArrayList<>();
        if (min == -1 && max == -1) { // "reveal": just show the items
            ask(Map.of("kind", "reveal", "message", message, "options", options(choices, display)));
            return new ArrayList<>();
        }
        if (min == choices.size() && max == choices.size()) return new ArrayList<>(choices); // nothing to choose
        while (true) {
            JsonNode a = ask(Map.of("kind", "choose", "message", message, "min", min, "max", max,
                    "options", options(choices, display)));
            if (a == null) return new ArrayList<>(selected == null ? List.of() : selected);
            List<T> out = new ArrayList<>();
            for (int i : indices(a)) if (i >= 0 && i < choices.size()) out.add(choices.get(i));
            if (out.size() >= Math.max(min, 0) && out.size() <= max) {
                record("choose", Map.of("prompt", message, "chosen", out.stream().map(o -> option(o, null).get("label")).toList()));
                return out;
            }
        }
    }

    @Override
    public <T> List<T> many(String title, String topCaption, int min, int max, List<T> sourceChoices, List<T> destChoices, CardView c) {
        return getChoices(title + (topCaption == null ? "" : " — " + topCaption), min, max, sourceChoices, destChoices, null);
    }

    @Override
    public <T> OrderResult<T> order(String title, String top, int remainingMin, int remainingMax, List<T> sourceChoices,
                                    List<T> destChoices, CardView referenceCard, boolean sideboardingMode, boolean showRememberCheckbox) {
        if (sourceChoices.size() <= 1 && (destChoices == null || destChoices.isEmpty())) return new OrderResult<>(new ArrayList<>(sourceChoices), false);
        JsonNode a = ask(Map.of("kind", "order", "message", title + (top == null ? "" : " — " + top),
                "options", options(sourceChoices, null)));
        List<T> out = new ArrayList<>();
        for (int i : indices(a)) if (i >= 0 && i < sourceChoices.size() && !out.contains(sourceChoices.get(i))) out.add(sourceChoices.get(i));
        for (T t : sourceChoices) if (!out.contains(t)) out.add(t);
        if (destChoices != null) out.addAll(destChoices);
        return new OrderResult<>(out, false);
    }

    @Override
    public boolean confirm(CardView c, String question, boolean defaultIsYes, List<String> options) {
        List<String> opts = options == null || options.size() < 2 ? List.of("Yes", "No") : options;
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("kind", "option"); p.put("message", question); p.put("buttons", opts);
        if (c != null) p.put("cardId", c.getId());
        JsonNode a = ask(p);
        boolean yes = a == null ? defaultIsYes : a.path("index").asInt(defaultIsYes ? 0 : 1) == 0;
        record("confirm", Map.of("prompt", question, "answer", yes ? opts.get(0) : opts.get(1)));
        return yes;
    }

    @Override
    public boolean showConfirmDialog(String message, String title, String yes, String no, boolean defaultYes) {
        JsonNode a = ask(Map.of("kind", "option", "title", title == null ? "" : title, "message", message, "buttons", List.of(yes, no)));
        return a == null ? defaultYes : a.path("index").asInt(defaultYes ? 0 : 1) == 0;
    }

    @Override
    public int showOptionDialog(String message, String title, FSkinProp icon, List<String> options, int defaultOption) {
        JsonNode a = ask(Map.of("kind", "option", "title", title == null ? "" : title, "message", message, "buttons", options));
        return a == null ? defaultOption : a.path("index").asInt(defaultOption);
    }

    @Override
    public String showInputDialog(String message, String title, FSkinProp icon, String initialInput, List<String> inputOptions, boolean isNumeric) {
        if (inputOptions != null && !inputOptions.isEmpty()) {
            int i = showOptionDialog(message, title, icon, inputOptions, 0);
            return i < 0 ? null : inputOptions.get(i);
        }
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("kind", "input"); p.put("message", message); p.put("title", title == null ? "" : title);
        p.put("initial", initialInput == null ? "" : initialInput); p.put("numeric", isNumeric);
        JsonNode a = ask(p);
        return a == null || a.path("value").isNull() ? null : a.path("value").asText();
    }

    @Override
    public Integer getInteger(String message, int min, int max, int cutoff) {
        if (max <= min) return min;
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("kind", "number"); p.put("message", message); p.put("min", min); p.put("max", max);
        JsonNode a = ask(p);
        if (a == null || !a.has("value")) return null;
        int v = Math.max(min, Math.min(max, a.get("value").asInt(min)));
        record("number", Map.of("prompt", message, "value", v));
        return v;
    }

    @Override
    public SpellAbilityView getAbilityToPlay(CardView hostCard, List<SpellAbilityView> abilities, ITriggerEvent triggerEvent) {
        if (abilities.isEmpty()) return null;
        if (abilities.size() == 1) return abilities.get(0);
        JsonNode a = ask(Map.of("kind", "choose", "message", "Choose an ability of " + hostCard.getName(), "min", 0, "max", 1,
                "options", options(abilities, null)));
        List<Integer> idx = indices(a);
        return idx.isEmpty() ? null : abilities.get(idx.get(0));
    }

    @Override
    public GameEntityView chooseSingleEntityForEffect(String title, List<? extends GameEntityView> optionList, DelayedReveal delayedReveal, boolean isOptional) {
        if (delayedReveal != null) reveal(delayedReveal.getMessagePrefix(), new ArrayList<>(delayedReveal.getCards()));
        if (optionList.isEmpty()) return null;
        if (optionList.size() == 1 && !isOptional) return optionList.get(0);
        List<GameEntityView> r = getChoices(title, isOptional ? 0 : 1, 1, new ArrayList<GameEntityView>(optionList), null, null);
        return r.isEmpty() ? null : r.get(0);
    }

    @Override
    public List<GameEntityView> chooseEntitiesForEffect(String title, List<? extends GameEntityView> optionList, int min, int max, DelayedReveal delayedReveal) {
        if (delayedReveal != null) reveal(delayedReveal.getMessagePrefix(), new ArrayList<>(delayedReveal.getCards()));
        return getChoices(title, min, max, new ArrayList<GameEntityView>(optionList), null, null);
    }

    @Override
    public List<CardView> manipulateCardList(String title, Iterable<CardView> cards, Iterable<CardView> manipulable, ZoneType secondPile) {
        List<CardView> all = new ArrayList<>(); cards.forEach(all::add);
        List<CardView> manip = new ArrayList<>(); manipulable.forEach(manip::add);
        String pileName = secondPile == ZoneType.Library ? "Bottom" : secondPile.getTranslatedName();
        JsonNode a = ask(Map.of("kind", "piles", "message", title, "pileName", pileName, "options", options(manip, null)));
        List<CardView> top = new ArrayList<>(), second = new ArrayList<>();
        if (a != null) {
            a.path("top").forEach(n -> { int i = n.asInt(); if (i >= 0 && i < manip.size()) top.add(manip.get(i)); });
            a.path("second").forEach(n -> { int i = n.asInt(); if (i >= 0 && i < manip.size()) second.add(manip.get(i)); });
        }
        for (CardView c : manip) if (!top.contains(c) && !second.contains(c)) top.add(c);
        List<CardView> result = new ArrayList<>(top);
        for (CardView c : all) if (!manip.contains(c)) result.add(c);
        result.addAll(second);
        record("piles", Map.of("prompt", title, "top", top.stream().map(CardView::getName).toList(), pileName, second.stream().map(CardView::getName).toList()));
        return result;
    }

    @Override
    public Map<CardView, Integer> assignCombatDamage(CardView attacker, List<CardView> blockers, int damage, GameEntityView defender, boolean overrideOrder, boolean maySkip) {
        List<Object> targets = new ArrayList<>(blockers);
        if (defender != null) targets.add(defender);
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("kind", "distribute"); p.put("message", "Assign " + damage + " combat damage from " + attacker.getName());
        p.put("amount", damage); p.put("options", options(targets, null)); p.put("atLeastOne", false);
        List<Integer> lethal = new ArrayList<>();
        for (CardView b : blockers) lethal.add(Math.max(0, b.getCurrentState().getToughness() - b.getDamage()));
        if (defender != null) lethal.add(null);
        p.put("lethal", lethal);
        JsonNode a = ask(p);
        Map<CardView, Integer> out = new LinkedHashMap<>();
        if (a == null || !a.has("amounts")) return maySkip ? null : defaultDamage(blockers, damage, lethal);
        for (int i = 0; i < targets.size(); i++) {
            int v = a.get("amounts").path(i).asInt(0);
            if (v > 0) out.put(targets.get(i) instanceof CardView c ? c : null, v);
        }
        return out;
    }

    private static Map<CardView, Integer> defaultDamage(List<CardView> blockers, int damage, List<Integer> lethal) {
        Map<CardView, Integer> out = new LinkedHashMap<>();
        for (int i = 0; i < blockers.size() && damage > 0; i++) {
            int d = Math.min(damage, Math.max(1, lethal.get(i)));
            out.put(blockers.get(i), d); damage -= d;
        }
        if (damage > 0 && !blockers.isEmpty()) out.merge(blockers.get(blockers.size() - 1), damage, Integer::sum);
        return out;
    }

    @Override
    public Map<Object, Integer> assignGenericAmount(CardView effectSource, Map<Object, Integer> target, int amount, boolean atLeastOne, String amountLabel) {
        List<Object> keys = new ArrayList<>(target.keySet());
        JsonNode a = ask(Map.of("kind", "distribute", "message", "Distribute " + amount + " " + amountLabel + (effectSource != null ? " from " + effectSource.getName() : ""),
                "amount", amount, "atLeastOne", atLeastOne, "options", options(keys, null)));
        Map<Object, Integer> out = new LinkedHashMap<>();
        if (a == null || !a.has("amounts")) { // fall back to an even split
            for (int i = 0; i < keys.size(); i++) out.put(keys.get(i), amount / keys.size() + (i < amount % keys.size() ? 1 : 0));
            return out;
        }
        for (int i = 0; i < keys.size(); i++) out.put(keys.get(i), a.get("amounts").path(i).asInt(0));
        return out;
    }

    @Override
    public List<PaperCard> sideboard(CardPool sideboard, CardPool main, String message) {
        if (session.bestOf() == 1 || sideboard == null || sideboard.isEmpty()) return main.toFlatList();
        // the deck as it was registered (after the last game's changes) and the original list the advice is based on
        Map<String, Integer> mainNow = SideboardPlanner.counts(main), sideNow = SideboardPlanner.counts(sideboard);
        Map<String, Integer> all = new LinkedHashMap<>(mainNow);
        sideNow.forEach((k, v) -> all.merge(k, v, Integer::sum));
        Map<String, Object> q = new LinkedHashMap<>();
        q.put("kind", "sideboard");
        q.put("game", session.gamesDone() + 1);
        q.put("score", session.matchScore());
        q.put("main", cardRows(mainNow));
        q.put("side", cardRows(sideNow));
        q.put("original", session.originalMain());
        q.put("mainSize", mainNow.values().stream().mapToInt(Integer::intValue).sum());
        try { q.put("advice", session.humanSideboardAdvice(session.originalMain(), session.originalSide())); } catch (RuntimeException e) { e.printStackTrace(); }
        JsonNode ans = ask(q);
        if (ans == null || !ans.has("main")) return main.toFlatList();
        // the answer is the new main deck as name -> count; keep only what the 75 actually holds
        Map<String, Integer> want = new LinkedHashMap<>();
        ans.path("main").fields().forEachRemaining(e -> want.put(e.getKey(), Math.max(0, e.getValue().asInt())));
        CardPool pool = new CardPool(); pool.addAll(main); pool.addAll(sideboard);
        List<PaperCard> out = new ArrayList<>();
        Map<String, Integer> got = new LinkedHashMap<>();
        for (var e : want.entrySet()) {
            int n = Math.min(e.getValue(), all.getOrDefault(e.getKey(), 0));
            PaperCard pc = SideboardPlanner.find(main, e.getKey());
            if (pc == null) pc = SideboardPlanner.find(sideboard, e.getKey());
            if (pc == null || n == 0) continue;
            // prefer the exact printings already in the pools
            for (var pe : pool) if (n > 0 && pe.getKey().getName().equals(e.getKey())) {
                int take = Math.min(n, pe.getValue());
                for (int i = 0; i < take; i++) out.add(pe.getKey());
                n -= take;
            }
            got.merge(e.getKey(), Math.min(e.getValue(), all.getOrDefault(e.getKey(), 0)), Integer::sum);
        }
        session.humanSideboarded(got);
        return out;
    }

    private static List<Map<String, Object>> cardRows(Map<String, Integer> m) {
        List<Map<String, Object>> rows = new ArrayList<>();
        m.forEach((k, v) -> {
            CardInfo.Info ci = CardInfo.of(k);
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("name", k); r.put("count", v); r.put("land", ci.land()); r.put("cmc", ci.cmc());
            r.put("type", ci.land() ? "Land" : ci.creature() ? "Creature" : "Spell");
            rows.add(r);
        });
        rows.sort(Comparator.comparing((Map<String, Object> r) -> (Boolean) r.get("land")).thenComparing(r -> (Integer) r.get("cmc")).thenComparing(r -> (String) r.get("name")));
        return rows;
    }

    // ---------------------------------------------------------------- messages

    @Override public void message(String message, String title) {
        ask(Map.of("kind", "message", "title", title == null ? "" : title, "message", message));
    }
    @Override public void showErrorDialog(String message, String title) {
        send(Map.of("type", "toast", "level", "error", "message", (title == null ? "" : title + ": ") + message));
    }
    @Override public void flashIncorrectAction() { send(Map.of("type", "toast", "level", "warn", "message", "That action isn't allowed right now.")); }
    @Override public void alertUser() { }

    // ---------------------------------------------------------------- prompt bar / selection

    @Override
    public void showPromptMessage(PlayerView playerView, String message, CardView card) {
        promptText = message == null ? "" : message;
        promptCardId = card == null ? null : card.getId();
        session.onPrompt(promptText);
        markDirty();
    }

    @Override
    public void updateButtons(PlayerView owner, String label1, String label2, boolean enable1, boolean enable2, boolean focus1) {
        okLabel = label1; cancelLabel = label2; okEnabled = enable1; cancelEnabled = enable2;
        markDirty();
    }

    @Override public void setSelection(Selection next) { super.setSelection(next); markDirty(); }

    // ---------------------------------------------------------------- lifecycle & updates

    @Override protected void updateCurrentPlayer(PlayerView player) { me = player; markDirty(); }
    @Override public void openView(TrackableCollection<PlayerView> myPlayers) {
        if (myPlayers != null && !myPlayers.isEmpty()) me = myPlayers.get(0);
        send(Map.of("type", "started"));
        markDirty();
    }
    @Override public void afterGameEnd() { super.afterGameEnd(); markDirty(); }
    @Override public void finishGame() { session.onGameFinished(); markDirty(); }
    @Override public void showCombat() { markDirty(); }
    @Override public void setPanelSelection(CardView hostCard) { }
    @Override public void setCard(CardView card) { }
    @Override public void setPlayerAvatar(LobbyPlayer player, IHasIcon ihi) { }
    @Override public void handleGameEvent(GameEvent event) { super.handleGameEvent(event); markDirty(); }
    @Override public void updatePhase(boolean saveState) { markDirty(); }
    @Override public void updateTurn(PlayerView player) { markDirty(); }
    @Override public void updateStack() { markDirty(); }
    @Override public void updateZones(Iterable<forge.player.PlayerZoneUpdate> z) { markDirty(); }
    @Override public void updateCards(Iterable<CardView> cards) { markDirty(); }
    @Override public void updateManaPool(Iterable<PlayerView> p) { markDirty(); }
    @Override public void updateLives(Iterable<PlayerView> p) { markDirty(); }

    @Override
    public boolean isUiSetToSkipPhase(PlayerView playerTurn, PhaseType phase) {
        boolean myTurn = me != null && playerTurn != null && playerTurn.getId() == me.getId();
        Set<PhaseType> s = getStops(myTurn);
        synchronized (s) { return !s.contains(phase); }
    }
}
