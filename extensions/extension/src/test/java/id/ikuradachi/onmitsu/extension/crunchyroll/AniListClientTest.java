package id.ikuradachi.onmitsu.extension.crunchyroll;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

public class AniListClientTest {
    private ServerSocket server;
    private Thread serverThread;
    private String apiUrl;
    private String episodesUrl;
    private AtomicLong clock;
    private AtomicReference<Handler> apiHandler;
    private AtomicReference<Handler> aniZipHandler;

    private interface Handler {
        Response handle(String path, String body) throws IOException;
    }

    private static final class Response {
        final int code;
        final String body;
        final String retryAfter;

        Response(int code, String body) {
            this(code, body, null);
        }

        Response(int code, String body, String retryAfter) {
            this.code = code;
            this.body = body;
            this.retryAfter = retryAfter;
        }
    }

    @Before
    public void setUp() throws Exception {
        clock = new AtomicLong(1_000_000L);
        apiHandler = new AtomicReference<>((path, body) -> new Response(200, "{\"data\":{}}"));
        aniZipHandler = new AtomicReference<>((path, body) -> new Response(200, "{\"episodes\":{}}"));
        server = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
        serverThread = new Thread(this::serveLoop, "AniListClientTestServer");
        serverThread.setDaemon(true);
        serverThread.start();
        int port = server.getLocalPort();
        apiUrl = "http://127.0.0.1:" + port + "/graphql";
        episodesUrl = "http://127.0.0.1:" + port + "/mappings?anilist_id=";
    }

    @After
    public void tearDown() throws Exception {
        server.close();
        serverThread.join(1_000);
    }

    private void serveLoop() {
        while (!server.isClosed()) {
            try (Socket socket = server.accept()) {
                BufferedReader reader = new BufferedReader(
                        new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
                String requestLine = reader.readLine();
                if (requestLine == null) continue;
                String[] parts = requestLine.split(" ");
                String path = parts.length > 1 ? parts[1] : "/";
                int contentLength = 0;
                for (String line; (line = reader.readLine()) != null && !line.isEmpty(); ) {
                    String lower = line.toLowerCase(Locale.ROOT);
                    if (lower.startsWith("content-length:")) {
                        contentLength = Integer.parseInt(line.substring("content-length:".length()).trim());
                    }
                }
                char[] buf = new char[contentLength];
                int read = 0;
                while (read < contentLength) {
                    int n = reader.read(buf, read, contentLength - read);
                    if (n < 0) break;
                    read += n;
                }
                String body = new String(buf, 0, read);
                Handler handler = path.startsWith("/graphql") ? apiHandler.get() : aniZipHandler.get();
                Response response = handler.handle(path, body);
                byte[] payload = response.body.getBytes(StandardCharsets.UTF_8);
                StringBuilder head = new StringBuilder();
                head.append("HTTP/1.1 ").append(response.code).append(" OK\r\n");
                head.append("Content-Type: application/json\r\n");
                head.append("Content-Length: ").append(payload.length).append("\r\n");
                if (response.retryAfter != null) {
                    head.append("Retry-After: ").append(response.retryAfter).append("\r\n");
                }
                head.append("Connection: close\r\n\r\n");
                OutputStream out = socket.getOutputStream();
                out.write(head.toString().getBytes(StandardCharsets.UTF_8));
                out.write(payload);
                out.flush();
            } catch (IOException e) {
                if (!server.isClosed()) {
                    throw new RuntimeException(e);
                }
            }
        }
    }

    private AniListClient newClient(String token) {
        return new AniListClient(apiUrl, episodesUrl, () -> token, 2_000, 1_000, clock::get, (m, t) -> {});
    }

    @Test(expected = AniListClient.PermanentSyncException.class)
    public void http404GraphQlThrowsPermanentSyncException() throws Exception {
        apiHandler.set((path, body) -> new Response(404,
                "{\"errors\":[{\"message\":\"Not Found.\",\"status\":404}],\"data\":{\"Media\":null}}"));
        newClient("tok").syncMedia(999999, 1);
    }

    @Test
    public void http200GraphQlErrorWithNullMediaThrowsTransientIoException() throws Exception {
        apiHandler.set((path, body) -> new Response(200,
                "{\"data\":{\"Media\":null},\"errors\":[{\"message\":\"Internal Server Error\"}]}"));
        try {
            newClient("tok").syncMedia(100, 1);
            fail("expected transient IOException");
        } catch (AniListClient.PermanentSyncException e) {
            fail("must not drop valid episode on HTTP 200 GraphQL error");
        } catch (IOException e) {
            assertTrue(e.getMessage().contains("Internal Server Error"));
        }
    }

    @Test
    public void invalidTokenThrowsDisconnectedException() throws Exception {
        apiHandler.set((path, body) -> new Response(401, "{\"errors\":[{\"message\":\"Invalid token\"}]}"));
        try {
            newClient("tok").syncMedia(100, 1);
            fail("expected DisconnectedException for 401");
        } catch (AniListClient.DisconnectedException expected) {
            // ok
        }

        apiHandler.set((path, body) -> new Response(400, "{\"errors\":[{\"message\":\"Invalid token.\"}]}"));
        try {
            newClient("tok").syncMedia(100, 1);
            fail("expected DisconnectedException for 400");
        } catch (AniListClient.DisconnectedException expected) {
            // ok
        }
    }

    @Test
    public void rateLimitSetsCooldownAndThrowsRateLimitException() throws Exception {
        AtomicInteger hits = new AtomicInteger();
        apiHandler.set((path, body) -> {
            hits.incrementAndGet();
            return new Response(429, "{}", "5");
        });
        AniListClient client = newClient("tok");
        try {
            client.syncMedia(100, 1);
            fail("expected RateLimitException");
        } catch (AniListClient.RateLimitException e) {
            assertEquals(5_000L, e.waitMs);
        }
        try {
            client.syncMedia(100, 1);
            fail("expected cooldown RateLimitException");
        } catch (AniListClient.RateLimitException e) {
            assertEquals(1, hits.get());
        }
    }

    @Test
    public void syncMediaUpdatesProgressAndMarksCompletedAtTotal() throws Exception {
        AtomicReference<String> mutationBody = new AtomicReference<>();
        apiHandler.set((path, body) -> {
            if (body.contains("SaveMediaListEntry")) {
                mutationBody.set(body);
                return new Response(200, "{\"data\":{\"SaveMediaListEntry\":{\"progress\":12}}}");
            }
            return new Response(200, "{\"data\":{\"Media\":{\"episodes\":12,"
                    + "\"title\":{\"userPreferred\":\"Frieren\"},"
                    + "\"mediaListEntry\":{\"status\":\"CURRENT\",\"progress\":11}}}}");
        });
        AniListClient.SyncResult result = newClient("tok").syncMedia(154587, 12);
        assertEquals("Frieren", result.title);
        assertEquals(12, result.progress);
        assertTrue(mutationBody.get().contains("\"status\":\"COMPLETED\""));
    }

    @Test
    public void aniZipCircuitBreakerPausesAfterTwoFailuresAndRecoversAfterCooldown() throws Exception {
        AtomicInteger aniZipHits = new AtomicInteger();
        AtomicInteger mediaId = new AtomicInteger(1);
        apiHandler.set((path, body) -> {
            int id = mediaId.getAndIncrement();
            return new Response(200, "{\"data\":{\"Page\":{\"media\":[{\"id\":" + id
                    + ",\"episodes\":1,\"format\":\"TV\",\"title\":{\"userPreferred\":\"Show " + id + "\"},"
                    + "\"startDate\":{\"year\":2025,\"month\":1,\"day\":1},"
                    + "\"airingSchedule\":{\"nodes\":[]}}]}}}");
        });
        aniZipHandler.set((path, body) -> {
            aniZipHits.incrementAndGet();
            return new Response(500, "boom");
        });

        AniListClient client = newClient("tok");
        List<AniListMatcher.Episode> eps = Collections.singletonList(
                new AniListMatcher.Episode("Ep 1", LocalDate.of(2025, 1, 1)));
        client.matchEpisodes(eps, "Show", "");
        client.matchEpisodes(eps, "Show", "");
        assertEquals(2, aniZipHits.get());

        // Third call is skipped during 5-minute cooldown.
        client.matchEpisodes(eps, "Show", "");
        assertEquals(2, aniZipHits.get());

        // After cooldown expires, ani.zip is attempted again.
        clock.addAndGet(TimeUnit.MINUTES.toMillis(5));
        client.matchEpisodes(eps, "Show", "");
        assertEquals(3, aniZipHits.get());
    }

    @Test
    public void aniZip404DoesNotTripCircuitBreaker() throws Exception {
        AtomicInteger aniZipHits = new AtomicInteger();
        AtomicInteger mediaId = new AtomicInteger(1);
        apiHandler.set((path, body) -> {
            int id = mediaId.getAndIncrement();
            return new Response(200, "{\"data\":{\"Page\":{\"media\":[{\"id\":" + id
                    + ",\"episodes\":1,\"format\":\"TV\",\"title\":{\"userPreferred\":\"Show " + id + "\"},"
                    + "\"startDate\":{\"year\":2025,\"month\":1,\"day\":1}}]}}}");
        });
        aniZipHandler.set((path, body) -> {
            aniZipHits.incrementAndGet();
            return new Response(404, "not found");
        });

        AniListClient client = newClient("tok");
        List<AniListMatcher.Episode> eps = Collections.singletonList(
                new AniListMatcher.Episode("Ep 1", LocalDate.of(2025, 1, 1)));
        client.matchEpisodes(eps, "Show", "");
        client.matchEpisodes(eps, "Show", "");
        client.matchEpisodes(eps, "Show", "");
        assertEquals(3, aniZipHits.get());
    }

    @Test
    public void matchChosenUsesPerPage50AndThrowsPermanentOnMissingId() throws Exception {
        AtomicReference<String> requestBody = new AtomicReference<>();
        apiHandler.set((path, body) -> {
            requestBody.set(body);
            return new Response(200, "{\"data\":{\"Page\":{\"media\":[{\"id\":10,"
                    + "\"episodes\":12,\"format\":\"TV\",\"title\":{\"userPreferred\":\"Ten\"},"
                    + "\"startDate\":{\"year\":2025,\"month\":1,\"day\":1}}]}}}");
        });
        aniZipHandler.set((path, body) -> new Response(404, "not found"));

        AniListClient client = newClient("tok");
        List<AniListMatcher.Episode> eps = Collections.singletonList(
                new AniListMatcher.Episode("Ep 1", LocalDate.of(2025, 1, 1)));
        Map<Integer, AniListMatcher.Ref> matched = client.matchChosen(eps, "10");
        assertTrue(requestBody.get().contains("perPage:50"));
        assertEquals(10, matched.get(0).id);

        try {
            client.matchChosen(eps, "10,99");
            fail("expected PermanentSyncException for missing chosen id");
        } catch (AniListClient.PermanentSyncException expected) {
            // ok
        }
    }
}
