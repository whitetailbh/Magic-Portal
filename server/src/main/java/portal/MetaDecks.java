package portal;

import forge.deck.Deck;
import forge.deck.io.DeckSerializer;
import forge.item.PaperCard;

import java.io.*;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Recent tournament decklists (MTGO Challenges, Leagues, paper events) from Forge's net-deck archive, which
 * Forge keeps up to date on GitHub. Event lists and deck zips are cached under data/meta.
 */
public final class MetaDecks {
    /** Our format name -> Forge's archive list file. */
    static final Map<String, String> ARCHIVES = Map.of(
            "Standard", "net-decks-archive-standard.txt", "Pioneer", "net-decks-archive-pioneer.txt",
            "Modern", "net-decks-archive-modern.txt", "Pauper", "net-decks-archive-pauper.txt",
            "Legacy", "net-decks-archive-legacy.txt", "Vintage", "net-decks-archive-vintage.txt");
    private static final String LIST_URL = "https://raw.githubusercontent.com/Card-Forge/forge/master/forge-gui/res/lists/";
    private static final Pattern LINE = Pattern.compile("^(\\d{4}-\\d{2}-\\d{2})\\s+(.*?)\\s*\\|\\s*(\\S+)\\s*$");
    private static final Pattern PLACE = Pattern.compile("^(\\d+)\\s");
    private static final int EVENTS = 6;

    public record Event(String date, String title, String url) {}
    public record MetaDeck(String id, String format, String event, String date, int place, String label, String colors, Deck deck, String player, boolean pro) {
        MetaDeck(String id, String format, String event, String date, int place, String label, String colors, Deck deck) {
            this(id, format, event, date, place, label, colors, deck, "", false);
        }
    }

    // ---- World Championship / Pro Tour top-8 decks shipped with the portal (seed/pro-decks.json)
    private List<MetaDeck> pro = List.of();

    /** Loads the championship decks; each entry: event, format, date, rank, archetype, player, list. */
    public void loadPro(File json) {
        if (!json.exists()) return;
        List<MetaDeck> out = new ArrayList<>();
        try {
            var arr = new com.fasterxml.jackson.databind.ObjectMapper().readTree(json);
            for (var n : arr) {
                String rank = n.path("rank").asText("");
                String event = n.path("event").asText().replaceAll(" @ .*$", "");
                String name = n.path("archetype").asText() + " — " + n.path("player").asText() + " (" + event + ", " + placeText(rank) + ")";
                Decks.ImportResult r = decks.parse(name, n.path("list").asText());
                if (r.deck() == null || r.deck().getMain().isEmpty() || !r.unknown().isEmpty()) continue;
                int place = 99;
                try { place = Integer.parseInt(rank.split("-")[0].trim()); } catch (NumberFormatException ignored) { }
                out.add(new MetaDeck("pro-" + n.path("deckId").asText(), n.path("format").asText(), event, n.path("date").asText(),
                        place, n.path("archetype").asText(), colors(r.deck()), r.deck(), n.path("player").asText(), true));
            }
        } catch (Exception e) { System.err.println("Could not read pro decks: " + e); }
        pro = out;
        System.out.println("Loaded " + out.size() + " World Championship / Pro Tour decks");
    }

    private static String placeText(String rank) {
        if (rank.equals("1")) return "winner";
        if (rank.equals("2")) return "finalist";
        if (rank.isEmpty() || rank.equals("?")) return "top 8";
        return "top " + (rank.contains("-") ? rank.substring(rank.indexOf('-') + 1) : rank);
    }

    /** Championship decks for a format (rotated ones included only if still legal there). */
    public List<MetaDeck> pro(String format) {
        List<MetaDeck> out = new ArrayList<>();
        // "Casual" shows every championship deck, including Standard decks that have rotated out
        for (MetaDeck m : pro) if ("Casual".equals(format) || m.format().equals(format) && decks.legality(m.deck(), format) == null) out.add(m);
        return out;
    }
    public List<MetaDeck> allPro() { return pro; }

    public MetaDeck randomPro(String format) throws IOException {
        List<MetaDeck> p = pro(format);
        if (p.isEmpty()) throw new IOException("No championship decks are legal in " + format + " right now");
        return p.get(new Random().nextInt(p.size()));
    }

    private final File dir;
    private final File forgeLists;
    private final Decks decks;
    private final HttpClient http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL)
            .connectTimeout(Duration.ofSeconds(15)).build();
    private final Map<String, List<MetaDeck>> cache = new ConcurrentHashMap<>();

    public MetaDecks(File dir, File forgeGuiDir, Decks decks) {
        this.dir = dir; this.forgeLists = new File(forgeGuiDir, "res/lists"); this.decks = decks; dir.mkdirs();
    }

    public static boolean supports(String format) { return ARCHIVES.containsKey(format) || "Commander".equals(format); }
    public boolean hasPro(String format) { return !pro(format).isEmpty(); }

    private static final Pattern PRECON = Pattern.compile("^(.*?)\\s*\\[([A-Z0-9]+)\\]\\s*\\[(\\d{4})\\]$");

    /** Commander has no tournament archive: use the official preconstructed Commander decks that ship with Forge (~160). */
    private List<MetaDeck> commanderPrecons() {
        List<MetaDeck> out = new ArrayList<>();
        File[] files = new File(forgeLists.getParentFile(), "quest/commanderprecons").listFiles((x, n) -> n.endsWith(".dck"));
        if (files == null) return out;
        for (File f : files) {
            try {
                Deck d = DeckSerializer.fromFile(f);
                if (d == null || !d.has(forge.deck.DeckSection.Commander) || d.get(forge.deck.DeckSection.Commander).isEmpty()) continue;
                if (decks.legality(d, "Commander") != null) continue; // e.g. holds a card banned since it was printed
                String raw = d.getName() == null ? f.getName().replace(".dck", "") : d.getName();
                Matcher m = PRECON.matcher(raw);
                String deckName = m.matches() ? m.group(1) : raw, set = m.matches() ? m.group(2) : "", year = m.matches() ? m.group(3) : "";
                String commanders = String.join(" & ", d.get(forge.deck.DeckSection.Commander).toFlatList().stream().map(c -> c.getName()).toList());
                String label = commanders + " \u2014 " + deckName;
                d.setName(label + (set.isEmpty() ? "" : " (" + set + " precon)"));
                out.add(new MetaDeck(Integer.toHexString(f.getName().hashCode()), "Commander",
                        year.isEmpty() ? "Commander precons" : year + " Commander precons", year, 0, label, colors(d), d));
            } catch (Exception e) {
                System.err.println("Could not read precon " + f.getName() + ": " + e.getMessage());
            }
        }
        out.sort(Comparator.comparing(MetaDeck::date).reversed().thenComparing(MetaDeck::label));
        return out;
    }

    /** The most recent events for a format; refreshes the event list from GitHub at most once a day. */
    List<Event> recentEvents(String format) throws IOException {
        String file = ARCHIVES.get(format);
        if (file == null) return List.of();
        File cached = new File(dir, "lists/" + file);
        if (!cached.exists() || System.currentTimeMillis() - cached.lastModified() > 24 * 3600_000L) {
            try {
                byte[] body = fetch(LIST_URL + file);
                cached.getParentFile().mkdirs();
                Files.write(cached.toPath(), body);
            } catch (Exception e) {
                System.err.println("Could not refresh " + file + " (" + e.getMessage() + "); using the copy that shipped with Forge");
            }
        }
        File src = cached.exists() ? cached : new File(forgeLists, file);
        List<Event> all = new ArrayList<>();
        for (String line : Files.readAllLines(src.toPath())) {
            Matcher m = LINE.matcher(line.trim());
            if (m.matches()) all.add(new Event(m.group(1), m.group(2).replaceFirst("^\\d+\\s+", ""), m.group(3)));
        }
        all.sort(Comparator.comparing(Event::date).reversed());
        // Challenges and other large events say the most about the metagame; leagues fill in if needed.
        List<Event> picked = new ArrayList<>();
        for (Event e : all) if (!e.title().toLowerCase(Locale.ROOT).contains("league") && picked.size() < EVENTS) picked.add(e);
        for (Event e : all) if (picked.size() < EVENTS && !picked.contains(e)) picked.add(e);
        return picked;
    }

    /** Decks from the most recent events, legal in the format today. Downloads what isn't cached yet. */
    public synchronized List<MetaDeck> list(String format, boolean refresh) throws IOException {
        if (!refresh && cache.containsKey(format)) return cache.get(format);
        if ("Commander".equals(format)) { List<MetaDeck> p = commanderPrecons(); cache.put(format, p); return p; }
        List<MetaDeck> out = new ArrayList<>();
        for (Event ev : recentEvents(format)) {
            File zip = new File(dir, format.toLowerCase(Locale.ROOT) + "/" + Decks.safe(ev.url().substring(ev.url().lastIndexOf('/') + 1)));
            if (!zip.exists()) {
                try {
                    byte[] body = fetch(rawUrl(ev.url()));
                    zip.getParentFile().mkdirs();
                    Files.write(zip.toPath(), body);
                } catch (Exception e) {
                    System.err.println("Could not download " + ev.title() + ": " + e.getMessage());
                    continue;
                }
            }
            out.addAll(readZip(format, ev, zip));
        }
        cache.put(format, out);
        return out;
    }

    private List<MetaDeck> readZip(String format, Event ev, File zip) throws IOException {
        List<MetaDeck> out = new ArrayList<>();
        File tmp = Files.createTempFile("metadeck", ".dck").toFile();
        try (ZipInputStream zin = new ZipInputStream(new FileInputStream(zip))) {
            ZipEntry e;
            while ((e = zin.getNextEntry()) != null) {
                if (!e.getName().endsWith(".dck")) continue;
                Files.write(tmp.toPath(), zin.readAllBytes());
                Deck d = DeckSerializer.fromFile(tmp);
                if (d == null || d.getMain().isEmpty()) continue;
                if (decks.legality(d, format) != null) continue; // rotated or banned since the event
                String base = e.getName().substring(e.getName().lastIndexOf('/') + 1).replace(".dck", "");
                Matcher pm = PLACE.matcher(base);
                int place = pm.find() ? Integer.parseInt(pm.group(1)) : 99;
                String label = label(d);
                String id = Integer.toHexString((ev.url() + "/" + e.getName()).hashCode());
                d.setName(label + " (" + ev.date() + " " + ordinal(place) + ")");
                out.add(new MetaDeck(id, format, ev.title(), ev.date(), place, label, colors(d), d));
            }
        } finally {
            tmp.delete();
        }
        return out;
    }

    public MetaDeck find(String format, String id) throws IOException {
        for (MetaDeck m : pro) if (m.id().equals(id)) return m;
        for (MetaDeck m : list(format, false)) if (m.id().equals(id)) return m;
        return null;
    }

    /** A random strong deck: a top-8 finish from a recent event, so popular archetypes come up as often as they do in the real metagame. */
    public MetaDeck random(String format) throws IOException {
        List<MetaDeck> all = list(format, false);
        List<MetaDeck> top = all.stream().filter(m -> m.place() >= 1 && m.place() <= 8).toList();
        List<MetaDeck> pool = top.isEmpty() ? all : top;
        if (pool.isEmpty()) throw new IOException("No recent " + format + " decks could be downloaded");
        return pool.get(new Random().nextInt(pool.size()));
    }

    private byte[] fetch(String url) throws IOException, InterruptedException {
        HttpRequest req = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(60))
                .header("User-Agent", "MTGPortal/0.1").build();
        HttpResponse<byte[]> resp = http.send(req, HttpResponse.BodyHandlers.ofByteArray());
        if (resp.statusCode() != 200) throw new IOException("HTTP " + resp.statusCode() + " for " + url);
        return resp.body();
    }

    /** github.com/{owner}/{repo}/raw/{ref}/{path} -> raw.githubusercontent.com/{owner}/{repo}/{ref}/{path} */
    static String rawUrl(String url) {
        Matcher m = Pattern.compile("^https://github\\.com/([^/]+)/([^/]+)/raw/(.*)$").matcher(url);
        return m.matches() ? "https://raw.githubusercontent.com/" + m.group(1) + "/" + m.group(2) + "/" + m.group(3) : url;
    }

    private static String ordinal(int n) {
        if (n >= 99) return "finish";
        String suf = (n % 100 >= 11 && n % 100 <= 13) ? "th" : switch (n % 10) { case 1 -> "st"; case 2 -> "nd"; case 3 -> "rd"; default -> "th"; };
        return n + suf;
    }

    private static final Map<String, String> COLOR_NAMES = Map.ofEntries(
            Map.entry("W", "Mono-White"), Map.entry("U", "Mono-Blue"), Map.entry("B", "Mono-Black"), Map.entry("R", "Mono-Red"), Map.entry("G", "Mono-Green"),
            Map.entry("WU", "Azorius"), Map.entry("UB", "Dimir"), Map.entry("BR", "Rakdos"), Map.entry("RG", "Gruul"), Map.entry("WG", "Selesnya"),
            Map.entry("WB", "Orzhov"), Map.entry("UR", "Izzet"), Map.entry("BG", "Golgari"), Map.entry("WR", "Boros"), Map.entry("UG", "Simic"),
            Map.entry("WUB", "Esper"), Map.entry("UBR", "Grixis"), Map.entry("BRG", "Jund"), Map.entry("WRG", "Naya"), Map.entry("WUG", "Bant"),
            Map.entry("WBG", "Abzan"), Map.entry("WUR", "Jeskai"), Map.entry("UBG", "Sultai"), Map.entry("WBR", "Mardu"), Map.entry("URG", "Temur"),
            Map.entry("", "Colorless"));

    static String colors(Deck d) {
        StringBuilder sb = new StringBuilder();
        Set<Character> seen = new HashSet<>();
        if (d.has(forge.deck.DeckSection.Commander) && !d.get(forge.deck.DeckSection.Commander).isEmpty()) {
            // Commander: the deck's colours are its commander's colour identity
            for (var e : d.get(forge.deck.DeckSection.Commander))
                for (char ch : e.getKey().getRules().getColorIdentity().toString().toCharArray()) seen.add(ch);
        } else for (var e : d.getMain()) {
            if (e.getKey().getRules().getType().isLand()) continue;
            String c = e.getKey().getRules().getColor().toString();
            for (char ch : c.toCharArray()) seen.add(ch);
        }
        for (char ch : "WUBRG".toCharArray()) if (seen.contains(ch)) sb.append(ch);
        return sb.toString();
    }

    /** "Grixis — Archon of Cruelty": colour pair/shard name plus the deck's most-played expensive spell. */
    static String label(Deck d) {
        String col = colors(d);
        String colorName = COLOR_NAMES.getOrDefault(col, col.length() >= 4 ? "Four/Five-Color" : col);
        PaperCard sig = null; int best = -1;
        for (var e : d.getMain()) {
            var r = e.getKey().getRules();
            if (r.getType().isLand()) continue;
            int score = e.getValue() * 10 + r.getManaCost().getCMC();
            if (score > best) { best = score; sig = e.getKey(); }
        }
        return sig == null ? colorName : colorName + " — " + sig.getName();
    }
}
