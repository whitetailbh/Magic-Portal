package portal;

import java.io.File;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Card images from Scryfall, downloaded once and kept in data/images. Requests to Scryfall go out one at a
 * time with a short pause, as Scryfall's API guidelines ask, and failures are remembered so we don't retry
 * them on every page refresh.
 */
public final class ImageCache {
    private final File dir;
    private final HttpClient http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL)
            .connectTimeout(Duration.ofSeconds(10)).build();
    private final Object scryfallLock = new Object();
    private long lastRequest = 0;
    private final Set<String> failed = ConcurrentHashMap.newKeySet();
    private final ExecutorService prefetcher = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "image-prefetch"); t.setDaemon(true); return t;
    });

    public ImageCache(File dir) { this.dir = dir; dir.mkdirs(); }

    /** Returns the cached image file, downloading it first if needed; null if Scryfall has no image. */
    public File get(String name, String set, String version, boolean back) {
        if (name == null || name.isBlank()) return null;
        if (!"normal".equals(version)) version = "small";
        String key = (set == null ? "" : set.toLowerCase(Locale.ROOT)) + "_" + name + (back ? "_back" : "");
        File f = new File(new File(dir, version), Decks.safe(key) + ".jpg");
        if (f.exists() && f.length() > 0) return f;
        if (failed.contains(version + key)) return null;
        // try the exact printing first, then any printing of the card
        if (set != null && !set.isBlank() && download(name, set, version, back, f)) return f;
        if (download(name, null, version, back, f)) return f;
        failed.add(version + key);
        return null;
    }

    private boolean download(String name, String set, String version, boolean back, File target) {
        String url = "https://api.scryfall.com/cards/named?format=image&version=" + version
                + "&exact=" + URLEncoder.encode(name, StandardCharsets.UTF_8)
                + (set != null ? "&set=" + URLEncoder.encode(set.toLowerCase(Locale.ROOT), StandardCharsets.UTF_8) : "")
                + (back ? "&face=back" : "");
        try {
            synchronized (scryfallLock) {
                long wait = 120 - (System.currentTimeMillis() - lastRequest);
                if (wait > 0) Thread.sleep(wait);
                lastRequest = System.currentTimeMillis();
            }
            HttpRequest req = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(20))
                    .header("User-Agent", "MTGPortal/0.1").header("Accept", "image/*").build();
            HttpResponse<byte[]> resp = http.send(req, HttpResponse.BodyHandlers.ofByteArray());
            String type = resp.headers().firstValue("content-type").orElse("");
            if (resp.statusCode() != 200 || !type.startsWith("image/")) return false;
            target.getParentFile().mkdirs();
            File tmp = new File(target.getPath() + ".part");
            Files.write(tmp.toPath(), resp.body());
            Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } catch (Exception e) {
            return false;
        }
    }

    /** Downloads small images for every card in a deck in the background, so the first game shows art. */
    public void prefetch(forge.deck.Deck deck) {
        for (var section : deck) {
            for (var entry : section.getValue()) {
                var pc = entry.getKey();
                prefetcher.execute(() -> get(pc.getName(), pc.getEdition(), "small", false));
            }
        }
    }
}
