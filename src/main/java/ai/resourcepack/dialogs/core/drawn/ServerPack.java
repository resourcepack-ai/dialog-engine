package ai.resourcepack.dialogs.core.drawn;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.Reader;
import java.io.Writer;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Properties;

/**
 * A copy of the pack {@code server.properties} sends ({@code resource-pack=}),
 * for {@link ItemPictures} to read.
 *
 * <h2>Why</h2>
 *
 * Item pictures are drawn from the packs on this server's disk. A pack that
 * only exists at an address in {@code server.properties} is the one pack every
 * player is certainly sent, and the one Dialog Engine could not see: its items
 * were question marks until the owner found {@code item-packs/} (asked on
 * Discord, 2026-12-07: "I just set the custom model data in my plugin"). So it
 * is downloaded into {@code cache/server-pack.zip} and read like any other.
 *
 * <h2>How often</h2>
 *
 * Once a start, and only when a drawing shows a player's items. A copy from an
 * earlier start is kept, so a start reads the old copy at once and replaces it
 * when the download lands. The request is conditional: when
 * {@code resource-pack-sha1} names the copy already here nothing is asked at
 * all, and otherwise the address's {@code ETag} and {@code Last-Modified} let
 * it answer "not changed" without the bytes.
 */
final class ServerPack {

    static final String FILE = "cache/server-pack.zip";
    private static final String META = "cache/server-pack.properties";
    /** Bigger than any pack a client accepts (250 MB since 1.20.3), so never the reason a real pack is refused. */
    static final long MAX_BYTES = 512L * 1024 * 1024;

    enum Outcome {
        /** server.properties sends no pack, and none was kept. */
        NONE,
        /** The copy here is the pack. */
        UNCHANGED,
        /** A new copy was written. */
        DOWNLOADED,
        /** server.properties stopped sending one, and the old copy was deleted. */
        REMOVED,
        FAILED
    }

    /** What happened, and a sentence about it (null when there is nothing to say). */
    record Result(Outcome outcome, String message) {
    }

    private ServerPack() {
    }

    static Path file(Path ownFolder) {
        return ownFolder.resolve(FILE);
    }

    /**
     * Brings {@code ownFolder}'s copy up to date with {@code url}; blocks on
     * the network, so never on a server thread. A blank {@code url} deletes
     * the copy. {@code sha1} is {@code resource-pack-sha1}, blank when unset.
     */
    static Result fetch(String url, String sha1, Path ownFolder, String userAgent) {
        Path zip = ownFolder.resolve(FILE);
        Path meta = ownFolder.resolve(META);
        try {
            if (url == null || url.isBlank()) {
                boolean had = Files.deleteIfExists(zip);
                Files.deleteIfExists(meta);
                return new Result(had ? Outcome.REMOVED : Outcome.NONE, null);
            }
            String address = url.trim();
            String want = sha1 == null ? "" : sha1.trim().toLowerCase(Locale.ROOT);
            Properties kept = load(meta);
            boolean same = address.equals(kept.getProperty("url")) && Files.isRegularFile(zip);
            if (same && !want.isEmpty() && want.equals(kept.getProperty("sha1"))) {
                return new Result(Outcome.UNCHANGED, null);
            }
            URI uri;
            try {
                uri = URI.create(address);
            } catch (IllegalArgumentException e) {
                return new Result(Outcome.FAILED, "its address is not one a download can be made from");
            }
            String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
            if (!scheme.equals("http") && !scheme.equals("https")) {
                return new Result(Outcome.FAILED, "its address is not an http or https one");
            }
            HttpRequest.Builder request = HttpRequest.newBuilder(uri)
                    .timeout(Duration.ofMinutes(2))
                    .header("User-Agent", userAgent)
                    .GET();
            if (same) {
                if (kept.getProperty("etag") != null) request.header("If-None-Match", kept.getProperty("etag"));
                if (kept.getProperty("last-modified") != null) request.header("If-Modified-Since", kept.getProperty("last-modified"));
            }
            HttpClient client = HttpClient.newBuilder()
                    .followRedirects(HttpClient.Redirect.NORMAL)
                    .connectTimeout(Duration.ofSeconds(15))
                    .build();
            HttpResponse<InputStream> response = client.send(request.build(), HttpResponse.BodyHandlers.ofInputStream());
            try (InputStream body = response.body()) {
                if (response.statusCode() == 304 && same) return new Result(Outcome.UNCHANGED, null);
                if (response.statusCode() != 200) {
                    return new Result(Outcome.FAILED, "its address answered HTTP " + response.statusCode());
                }
                long length = response.headers().firstValueAsLong("Content-Length").orElse(-1);
                if (length > MAX_BYTES) return new Result(Outcome.FAILED, "it is " + (length >> 20) + " MB, more than any client takes");
                Files.createDirectories(zip.getParent());
                Path part = zip.resolveSibling("server-pack.download.zip");
                String got;
                try {
                    got = copy(body, part);
                } catch (IOException e) {
                    Files.deleteIfExists(part);
                    throw e;
                }
                if (got == null) {
                    Files.deleteIfExists(part);
                    return new Result(Outcome.FAILED, "it is more than " + (MAX_BYTES >> 20) + " MB, more than any client takes");
                }
                if (!ItemPictures.isPack(part)) {
                    Files.deleteIfExists(part);
                    String type = response.headers().firstValue("Content-Type").orElse("nothing said");
                    return new Result(Outcome.FAILED, "its address did not give a resource pack zip (it sent " + type
                            + "): it has to download the zip itself, not a page about it");
                }
                Files.move(part, zip, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                Properties now = new Properties();
                now.setProperty("url", address);
                now.setProperty("sha1", got);
                response.headers().firstValue("ETag").ifPresent(v -> now.setProperty("etag", v));
                response.headers().firstValue("Last-Modified").ifPresent(v -> now.setProperty("last-modified", v));
                try (Writer w = Files.newBufferedWriter(meta, StandardCharsets.UTF_8)) {
                    now.store(w, "The pack server.properties sends, as Dialog Engine last downloaded it for item pictures.");
                }
                String warning = !want.isEmpty() && !want.equals(got)
                        ? "its SHA-1 is " + got + " but resource-pack-sha1 says " + want + ", so players' games refuse it too"
                        : null;
                return new Result(Outcome.DOWNLOADED, warning);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new Result(Outcome.FAILED, "the download was interrupted");
        } catch (IOException | RuntimeException e) {
            return new Result(Outcome.FAILED, String.valueOf(e.getMessage() != null ? e.getMessage() : e));
        }
    }

    /** Writes {@code in} to {@code to}, at most {@link #MAX_BYTES}: its SHA-1, or null when it was longer. */
    private static String copy(InputStream in, Path to) throws IOException {
        MessageDigest sha1;
        try {
            sha1 = MessageDigest.getInstance("SHA-1");
        } catch (NoSuchAlgorithmException e) {
            throw new IOException(e);
        }
        long total = 0;
        byte[] buffer = new byte[64 * 1024];
        try (OutputStream out = Files.newOutputStream(to)) {
            int n;
            while ((n = in.read(buffer)) > 0) {
                total += n;
                if (total > MAX_BYTES) return null;
                sha1.update(buffer, 0, n);
                out.write(buffer, 0, n);
            }
        }
        return HexFormat.of().formatHex(sha1.digest());
    }

    private static Properties load(Path meta) {
        Properties p = new Properties();
        if (!Files.isRegularFile(meta)) return p;
        try (Reader r = Files.newBufferedReader(meta, StandardCharsets.UTF_8)) {
            p.load(r);
        } catch (IOException | RuntimeException ignored) {
            // Unreadable: as good as not there, so the pack is downloaded again.
        }
        return p;
    }
}
