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
                boolean counter, boolean removal, boolean burn, boolean ramp, boolean draw, boolean manaSource, boolean defender,
                String cost, String produces,
                boolean flyer, boolean artifactOrEnchantment, String text, java.util.Set<String> roles, String colours) {
        /** Coloured pips of one colour (W/U/B/R/G) in the mana cost; hybrid counts for both colours. */
        int pips(char c) {
            int n = 0;
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("\\{([^}]*)\\}").matcher(cost == null ? "" : cost);
            while (m.find()) { String sym = m.group(1).toUpperCase(Locale.ROOT); if (sym.indexOf(c) >= 0 && !sym.contains("P")) n++; }
            return n;
        }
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
            String prod = switch (name) { case "Plains" -> "W"; case "Island" -> "U"; case "Swamp" -> "B"; case "Mountain" -> "R"; case "Forest" -> "G"; default -> ""; };
            return new Info(name, basic, basic, false, false, 0, 0, false, false, false, false, false, basic, false, "", prod,
                    false, false, "", java.util.Set.of(), "");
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
        // colours of mana it can make: from "add {X}" text, "any color", basic land types, or (lands) colour identity
        StringBuilder prod = new StringBuilder();
        if (manaSource) {
            boolean any = text.contains("mana of any color") || text.contains("mana of any one color") || text.contains("any color");
            String tl = t.toString().toLowerCase(Locale.ROOT);
            for (char c : "WUBRG".toCharArray()) {
                String basicType = switch (c) { case 'W' -> "plains"; case 'U' -> "island"; case 'B' -> "swamp"; case 'R' -> "mountain"; default -> "forest"; };
                boolean makes = any || text.contains("{" + Character.toLowerCase(c) + "}") && text.contains("add")
                        || tl.contains(basicType)
                        || land && r.getColorIdentity().hasAnyColor(forge.card.MagicColor.fromName(String.valueOf(c)));
                if (makes) prod.append(c);
            }
        }
        if (land && text.contains("search your library for")) { // fetch lands count as sources of what they can fetch
            for (char c : "WUBRG".toCharArray()) {
                String basicType = switch (c) { case 'W' -> "plains"; case 'U' -> "island"; case 'B' -> "swamp"; case 'R' -> "mountain"; default -> "forest"; };
                if ((text.contains(basicType) || text.contains("basic land")) && prod.indexOf(String.valueOf(c)) < 0) prod.append(c);
            }
        }
        String cost = land ? "" : String.valueOf(r.getManaCost());
        java.util.Set<String> roles = new java.util.HashSet<>();
        try { for (var role : forge.ai.SideboardAdvisor.rolesOf(r)) roles.add(role.name()); } catch (Throwable ignored) { }
        if (counter) roles.add("COUNTERSPELL");
        if (!land && text.matches("(?s).*deals? (\\d+|x) damage to (target|any target|up to \\w+ target)[a-z ,]*creature.*")) roles.add("CREATURE_REMOVAL");
        if (!land && text.matches("(?s).*(destroy|exile) (up to one )?(other )?target [a-z ]*creature.*")) roles.add("CREATURE_REMOVAL");
        if (!land && (text.matches("(?s).*(destroy|exile) all [a-z ]*creatures.*") || text.matches("(?s).*damage to each creature.*")
                || text.matches("(?s).*all creatures get -\\d+/-\\d+.*") || text.matches("(?s).*each creature gets -\\d+/-\\d+.*"))) roles.add("MASS_REMOVAL");
        if (!land && text.matches("(?s).*(destroy|exile) target [a-z ]*(artifact|enchantment).*")) roles.add("ARTIFACT_ENCHANTMENT_HATE");
        if (!land && text.matches("(?s).*(exile|exiles) (all cards from )?(target player's|each opponent's|all) graveyards?.*")) roles.add("GRAVEYARD_HATE");
        if (!land && text.matches("(?s).*\\byou gain (\\d+|x) life.*") && !creature) roles.add("LIFEGAIN");
        boolean flyer = creature && (r.hasKeyword("Flying") || text.contains("flying"));
        boolean artEnch = t.isArtifact() || t.isEnchantment();
        StringBuilder col = new StringBuilder();
        for (char c : "WUBRG".toCharArray()) if (r.getColor().hasAnyColor(forge.card.MagicColor.fromName(String.valueOf(c)))) col.append(c);
        return new Info(pc.getName(), true, land, creature, flash, cmc, power, counter, removal, burn, ramp, draw, manaSource, defender, cost, prod.toString(),
                flyer, artEnch, text, java.util.Set.copyOf(roles), col.toString());
    }
}
