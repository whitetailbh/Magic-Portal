package portal;

import forge.StaticData;
import forge.deck.CardPool;
import forge.deck.Deck;
import forge.deck.DeckFormat;
import forge.deck.DeckSection;
import forge.deck.io.DeckSerializer;
import forge.game.GameFormat;
import forge.item.PaperCard;
import forge.model.FModel;

import java.io.File;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Deck storage (Forge .dck files in data/decks), text/URL import and format legality checks. */
public final class Decks {
    public static final List<String> FORMATS = List.of("Standard", "Pioneer", "Modern", "Legacy", "Vintage", "Pauper", "Premodern", "Commander", "Casual");

    private final File dir;
    private Map<String, String> lowerNames;

    public Decks(File dir) { this.dir = dir; dir.mkdirs(); }

    public record ImportResult(Deck deck, List<String> unknown) {}

    private static final Pattern LINE = Pattern.compile("^\\s*(\\d+)\\s*[xX]?\\s+(.+?)\\s*$");
    private static final Pattern SET_SUFFIX = Pattern.compile("\\s+[\\(\\[][A-Za-z0-9]{2,6}[\\)\\]](\\s+[A-Za-z0-9\\-\\*★]+)?(\\s+\\*F\\*)?\\s*$");

    /** Parses Arena / MTGO / plain "4 Card Name" lists. "Sideboard"/"Commander" headers or a blank line after the main deck switch sections. */
    public ImportResult parse(String name, String text) {
        Deck deck = new Deck(name);
        List<String> unknown = new ArrayList<>();
        DeckSection section = DeckSection.Main;
        boolean seenCards = false;
        for (String raw : text.split("\\r?\\n")) {
            String line = raw.trim();
            if (line.startsWith("//") || line.startsWith("#")) continue;
            String lower = line.toLowerCase(Locale.ROOT).replace(":", "");
            if (line.isEmpty()) { if (seenCards && section == DeckSection.Main) section = DeckSection.Sideboard; continue; }
            if (lower.equals("deck") || lower.equals("main") || lower.equals("maindeck") || lower.equals("main deck")) { section = DeckSection.Main; continue; }
            if (lower.startsWith("sideboard")) { section = DeckSection.Sideboard; continue; }
            if (lower.startsWith("commander")) { section = DeckSection.Commander; continue; }
            if (lower.equals("companion")) { section = DeckSection.Sideboard; continue; }
            if (lower.equals("about") || lower.startsWith("name ")) continue;
            Matcher m = LINE.matcher(line);
            int count = 1;
            String cardName = line;
            if (m.matches()) { count = Integer.parseInt(m.group(1)); cardName = m.group(2); }
            cardName = SET_SUFFIX.matcher(cardName).replaceFirst("").trim();
            if (line.startsWith("SB:")) { section = DeckSection.Sideboard; }
            PaperCard pc = find(cardName);
            if (pc == null) { unknown.add(cardName); continue; }
            deck.getOrCreate(section).add(pc, count);
            seenCards = true;
        }
        return new ImportResult(deck, unknown);
    }

    public PaperCard find(String name) {
        var db = StaticData.instance().getCommonCards();
        PaperCard pc = db.getCard(name);
        if (pc != null) return pc;
        if (lowerNames == null) {
            Map<String, String> map = new HashMap<>();
            for (PaperCard c : db.getUniqueCards()) {
                map.put(c.getName().toLowerCase(Locale.ROOT), c.getName());
                // Arena/Moxfield often give only the front face of a split / double-faced card
                String n = c.getName();
                int i = n.indexOf(" // ");
                if (i > 0) map.putIfAbsent(n.substring(0, i).toLowerCase(Locale.ROOT), n);
            }
            lowerNames = map;
        }
        String key = name.toLowerCase(Locale.ROOT).replace(" / ", " // ");
        String real = lowerNames.get(key);
        if (real == null && key.contains(" // ")) real = lowerNames.get(key.substring(0, key.indexOf(" // ")));
        return real == null ? null : db.getCard(real);
    }

    /** Loads a deck from a Moxfield / Archidekt / MTGGoldfish URL using Forge's own importers. */
    public Deck fromUrl(String url) throws Exception {
        var proxy = forge.deck.DeckUrlLoader.load(url);
        if (proxy == null || proxy.getDeck() == null) throw new IllegalArgumentException("Could not load a deck from " + url);
        return proxy.getDeck();
    }

    public File fileFor(String name) { return new File(dir, safe(name) + ".dck"); }
    static String safe(String name) { return name.replaceAll("[^A-Za-z0-9 _\\-\\.'()]", "_").trim(); }

    public void save(Deck deck) { DeckSerializer.writeDeck(deck, fileFor(deck.getName())); }
    public Deck load(String name) { File f = fileFor(name); return f.exists() ? DeckSerializer.fromFile(f) : null; }
    public boolean delete(String name) { return fileFor(name).delete(); }

    public List<Map<String, Object>> list() {
        List<Map<String, Object>> out = new ArrayList<>();
        File[] files = dir.listFiles((d, n) -> n.endsWith(".dck"));
        if (files == null) return out;
        Arrays.sort(files, Comparator.comparing(File::getName, String.CASE_INSENSITIVE_ORDER));
        for (File f : files) {
            Deck d = DeckSerializer.fromFile(f);
            if (d == null) continue;
            out.add(summary(d));
        }
        return out;
    }

    public Map<String, Object> summary(Deck d) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("name", d.getName());
        m.put("mainCount", d.getMain().countAll());
        if (d.has(DeckSection.Commander) && !d.get(DeckSection.Commander).isEmpty())
            m.put("commander", String.join(" & ", d.get(DeckSection.Commander).toFlatList().stream().map(c -> c.getName()).toList()));
        m.put("sideCount", d.has(DeckSection.Sideboard) ? d.get(DeckSection.Sideboard).countAll() : 0);
        m.put("colors", colors(d));
        Map<String, Object> legal = new LinkedHashMap<>();
        for (String f : FORMATS) legal.put(f, legality(d, f) == null);
        m.put("legal", legal);
        return m;
    }

    private static String colors(Deck d) {
        byte mask = 0;
        for (var e : d.getMain()) mask |= e.getKey().getRules().getColor().getColor();
        return forge.card.ColorSet.fromMask(mask).toString();
    }

    public Map<String, Object> detail(Deck d) {
        Map<String, Object> m = summary(d);
        Map<String, Object> sections = new LinkedHashMap<>();
        for (var e : d) {
            List<Map<String, Object>> cards = new ArrayList<>();
            for (var c : e.getValue()) cards.add(Map.of("name", c.getKey().getName(), "count", c.getValue(), "set", c.getKey().getEdition()));
            sections.put(e.getKey().name(), cards);
        }
        m.put("sections", sections);
        Map<String, Object> problems = new LinkedHashMap<>();
        for (String f : FORMATS) { String p = legality(d, f); if (p != null) problems.put(f, p); }
        m.put("problems", problems);
        return m;
    }

    /** null when legal, otherwise a human-readable reason. */
    public String legality(Deck d, String format) {
        if ("Casual".equals(format)) return DeckFormat.Constructed.getDeckConformanceProblem(d);
        if ("Commander".equals(format)) return DeckFormat.Commander.getDeckConformanceProblem(d);
        String p = DeckFormat.Constructed.getDeckConformanceProblem(d);
        if (p != null) return p;
        GameFormat gf = gameFormat(format);
        return gf == null ? null : gf.getDeckConformanceProblem(d);
    }

    public static GameFormat gameFormat(String format) {
        if (format == null || "Casual".equals(format)) return null;
        return FModel.getFormats().get(format);
    }

    public static CardPool flatten(Deck d) { return d.getAllCardsInASinglePool(); }
}
