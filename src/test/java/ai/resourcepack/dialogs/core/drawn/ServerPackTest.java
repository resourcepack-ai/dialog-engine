package ai.resourcepack.dialogs.core.drawn;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ServerPackTest {

    @TempDir
    Path dir;

    private HttpServer http;
    private final AtomicInteger requests = new AtomicInteger();
    private final AtomicReference<String> lastIfNoneMatch = new AtomicReference<>();
    private volatile byte[] body;
    private volatile String type = "application/zip";

    @BeforeEach
    void start() throws IOException {
        http = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        http.createContext("/pack.zip", ex -> {
            requests.incrementAndGet();
            String etag = "\"" + body.length + "\"";
            lastIfNoneMatch.set(ex.getRequestHeaders().getFirst("If-None-Match"));
            if (etag.equals(ex.getRequestHeaders().getFirst("If-None-Match"))) {
                ex.sendResponseHeaders(304, -1);
                ex.close();
                return;
            }
            ex.getResponseHeaders().add("ETag", etag);
            ex.getResponseHeaders().add("Content-Type", type);
            ex.sendResponseHeaders(200, body.length);
            try (OutputStream o = ex.getResponseBody()) {
                o.write(body);
            }
        });
        http.createContext("/moved", ex -> {
            ex.getResponseHeaders().add("Location", "/pack.zip");
            ex.sendResponseHeaders(302, -1);
            ex.close();
        });
        http.start();
    }

    @AfterEach
    void stop() {
        http.stop(0);
    }

    private String url(String path) {
        return "http://127.0.0.1:" + http.getAddress().getPort() + path;
    }

    private static byte[] zip(String description) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ZipOutputStream z = new ZipOutputStream(out)) {
            z.putNextEntry(new ZipEntry("pack.mcmeta"));
            z.write(("{\"pack\":{\"pack_format\":46,\"description\":\"" + description + "\"}}").getBytes(StandardCharsets.UTF_8));
            z.closeEntry();
        }
        return out.toByteArray();
    }

    private static String sha1(byte[] b) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-1").digest(b));
    }

    @Test
    void downloadsOnceThenAsksOnlyWhetherItChanged() throws Exception {
        body = zip("one");
        ServerPack.Result first = ServerPack.fetch(url("/pack.zip"), "", dir, "test");
        assertEquals(ServerPack.Outcome.DOWNLOADED, first.outcome(), String.valueOf(first.message()));
        assertArrayEquals(body, Files.readAllBytes(ServerPack.file(dir)));
        assertTrue(ItemPictures.isPack(ServerPack.file(dir)));

        // Asked again: the ETag it gave, and a 304.
        assertEquals(ServerPack.Outcome.UNCHANGED, ServerPack.fetch(url("/pack.zip"), "", dir, "test").outcome());
        assertNotNull(lastIfNoneMatch.get());

        // Changed at the address: downloaded again.
        body = zip("two, longer");
        assertEquals(ServerPack.Outcome.DOWNLOADED, ServerPack.fetch(url("/pack.zip"), "", dir, "test").outcome());
        assertArrayEquals(body, Files.readAllBytes(ServerPack.file(dir)));
    }

    @Test
    void aMatchingSha1AsksNothingAtAll() throws Exception {
        body = zip("one");
        String sha = sha1(body);
        assertEquals(ServerPack.Outcome.DOWNLOADED, ServerPack.fetch(url("/pack.zip"), sha.toUpperCase(), dir, "test").outcome());
        int before = requests.get();
        assertEquals(ServerPack.Outcome.UNCHANGED, ServerPack.fetch(url("/pack.zip"), sha, dir, "test").outcome());
        assertEquals(before, requests.get());
    }

    @Test
    void saysWhenTheSha1DoesNotMatch() throws Exception {
        body = zip("one");
        ServerPack.Result r = ServerPack.fetch(url("/pack.zip"), "0000000000000000000000000000000000000000", dir, "test");
        assertEquals(ServerPack.Outcome.DOWNLOADED, r.outcome());
        assertTrue(r.message().contains("resource-pack-sha1"), r.message());
    }

    @Test
    void followsARedirect() throws Exception {
        body = zip("one");
        assertEquals(ServerPack.Outcome.DOWNLOADED, ServerPack.fetch(url("/moved"), "", dir, "test").outcome());
    }

    @Test
    void refusesAPageThatIsNotAPackAndKeepsTheOldCopy() throws Exception {
        body = zip("one");
        ServerPack.fetch(url("/pack.zip"), "", dir, "test");
        byte[] kept = body;
        body = "<html>Download</html>".getBytes(StandardCharsets.UTF_8);
        type = "text/html";
        ServerPack.Result r = ServerPack.fetch(url("/pack.zip"), "", dir, "test");
        assertEquals(ServerPack.Outcome.FAILED, r.outcome());
        assertTrue(r.message().contains("text/html"), r.message());
        assertArrayEquals(kept, Files.readAllBytes(ServerPack.file(dir)));
        assertFalse(Files.exists(ServerPack.file(dir).resolveSibling("server-pack.download.zip")));
    }

    @Test
    void noAddressDeletesTheCopyAndABadOneFails() throws Exception {
        body = zip("one");
        ServerPack.fetch(url("/pack.zip"), "", dir, "test");
        assertEquals(ServerPack.Outcome.REMOVED, ServerPack.fetch("", "", dir, "test").outcome());
        assertFalse(Files.exists(ServerPack.file(dir)));
        assertEquals(ServerPack.Outcome.NONE, ServerPack.fetch(null, null, dir, "test").outcome());
        assertEquals(ServerPack.Outcome.FAILED, ServerPack.fetch("ftp://example.invalid/pack.zip", "", dir, "test").outcome());
        assertEquals(ServerPack.Outcome.FAILED, ServerPack.fetch(url("/missing"), "", dir, "test").outcome());
    }
}
