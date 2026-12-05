package portal;

import forge.StaticData;
import forge.card.CardRules;
import forge.item.PaperCard;

import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * What the built-in coach and learner need to know about a card, read from Forge's card database
 * (type line, mana value, power, and a few roles recognised from the rules text).
 */
final class CardInfo {
    record Info(String name, boolean known, boolean land, boolean creature, boolean instantSpeed, int cmc, int power,
                boolean counter, boolean removal, boolean burn, boolean ramp, boolean draw, boolean manaSource, boolean defender) {
        boolean spell() { return known && !land; }
    }

    private static final Map<String, Info> CACHE = new ConcurrentHashMap<>();

    /** Strips board decorations such as " (tapped)" or " [3/3]" from a snapshot entry. */
    static String clean(String s) {
        if (s == null) return "";
        return s.replaceAll("\\s*[\\(\\[].*$", "").trim();
    }

    static Info of(String rawName) {
        String name = clean(rawName);
        return CACHE.computeIfAbsent(name, CardInfo::load);
    }

    private static Info load(String name) {
        PaperCard pc = null;
        try { pc = StaticData.instance().getCommonCards().getCard(name); } catch (Exception ignored) { }
        if (pc == null && name.contains(" // ")) {
            try { pc = StaticData.instance().getCommonCards().getCard(name.substring(0, name.indexOf(" // "))); } catch (Exception ignored) { }
        }
        if (pc == null) {
            boolean basic = name.matches("Plains|Island|Swamp|Mountain|Forest|Wastes");
            return new Info(name, basic, basic, false, false, 0, 0, false, false, false, false, false, basic, false);
        }
        CardRules r = pc.getRules();
        var t = r.getType();
        String text = String.valueOf(r.getOracleText()).toLowerCase(Locale.ROOT).replace("\\n", "\n");
        boolean land = t.isLand();
        boolean creature = t.isCreature();
        boolean flash = t.isInstant() || r.hasKeyword("Flash") || text.contains("flash");
        int cmc = land ? 0 : Math.max(0, r.getManaCost().getCMC());
        int power = creature ? Math.max(0, r.getIntPower()) : 0;
        boolean counter = text.contains("counter target") && (text.contains("spell") || text.contains("ability"));
        boolean burn = text.matches("(?s).*deals? (\\d+|x) damage to (any target|target creature|target player|each opponent|target opponent).*");
        boolean removal = burn || text.matches("(?s).*(destroy|exile) target (creature|nonland permanent|permanent|artifact|enchantment|planeswalker).*")
                || text.contains("destroy all creatures") || text.contains("exile all creatures")
                || text.matches("(?s).*target creature gets -\\d+/-\\d+.*") || text.contains("fights target");
        boolean manaSource = land || text.matches("(?s).*\\{t\\}[^.]*: add .*") || text.matches("(?s).*: add \\{.*");
        boolean ramp = !land && (manaSource || text.contains("search your library for a basic land") || text.contains("search your library for a land")
                || text.contains("put a land card from your hand onto the battlefield") || text.matches("(?s).*search your library for (up to )?(one|two) basic land.*"));
        boolean draw = text.contains("draw a card") || text.contains("draw two") || text.contains("draw three") || text.matches("(?s).*draws? (x|\\d+) cards.*");
        boolean defender = r.hasKeyword("Defender");
        return new Info(pc.getName(), true, land, creature, flash, cmc, power, counter, removal, burn, ramp, draw, manaSource, defender);
    }
}
