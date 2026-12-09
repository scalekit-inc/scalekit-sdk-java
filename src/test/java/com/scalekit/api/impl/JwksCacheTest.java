package com.scalekit.api.impl;

import org.jose4j.jwk.EllipticCurveJsonWebKey;
import org.jose4j.jwk.EcJwkGenerator;
import org.jose4j.jwk.JsonWebKey;
import org.jose4j.jwk.JsonWebKeySet;
import org.jose4j.jwk.OctJwkGenerator;
import org.jose4j.jwk.RsaJsonWebKey;
import org.jose4j.jwk.RsaJwkGenerator;
import org.jose4j.jwk.Use;
import org.jose4j.keys.EllipticCurves;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Offline tests of the signing-key cache: TTL, forced refresh after a key miss, cooldown,
 * serving stale keys during an outage, skipping unusable keys and collapsing concurrent fetches.
 * Time is a fake clock; the "server" is an in-memory fetcher.
 */
class JwksCacheTest {

    private static final String URL = "https://acme.example/keys";
    private static final long TTL = TimeUnit.MINUTES.toNanos(10);
    private static final long COOLDOWN = TimeUnit.SECONDS.toNanos(30);

    private static RsaJsonWebKey k1;
    private static RsaJsonWebKey k2;

    /** In-memory JWKS endpoint: serves {@link #body} or throws {@link #failure}, counting calls. */
    private static final class FakeServer implements JwksCache.Fetcher {
        final AtomicReference<String> body = new AtomicReference<>();
        final AtomicReference<IOException> failure = new AtomicReference<>();
        final AtomicInteger calls = new AtomicInteger();
        volatile CountDownLatch gate;

        @Override
        public String fetch(String url) throws IOException {
            calls.incrementAndGet();
            CountDownLatch g = gate;
            if (g != null) {
                try {
                    g.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException(e);
                }
            }
            IOException f = failure.get();
            if (f != null) {
                throw f;
            }
            return body.get();
        }
    }

    private final AtomicLong now = new AtomicLong(1_000_000_000L);
    private final FakeServer server = new FakeServer();
    private final JwksCache cache = new JwksCache(server, now::get, TTL, COOLDOWN);

    @BeforeAll
    static void keys() throws Exception {
        k1 = RsaJwkGenerator.generateJwk(2048);
        k1.setKeyId("k1");
        k2 = RsaJwkGenerator.generateJwk(2048);
        k2.setKeyId("k2");
    }

    private static String jwks(JsonWebKey... keys) {
        return new JsonWebKeySet(keys).toJson();
    }

    private static List<String> kids(JwksCache.Snapshot s) {
        List<String> out = new ArrayList<>();
        for (JsonWebKey k : s.keys) {
            out.add(k.getKeyId());
        }
        return out;
    }

    private void advance(long nanos) {
        now.addAndGet(nanos);
    }

    @Test
    void fetchesOnceAndServesFromCacheWithinTtl() throws Exception {
        server.body.set(jwks(k1));
        for (int i = 0; i < 10; i++) {
            assertEquals(singletonKids("k1"), kids(cache.keys(URL)));
            advance(TimeUnit.SECONDS.toNanos(59));
        }
        assertEquals(1, server.calls.get());
    }

    @Test
    void refreshesAfterTtlAndDropsKeysNoLongerPublished() throws Exception {
        server.body.set(jwks(k1, k2));
        assertEquals(listOf("k1", "k2"), kids(cache.keys(URL)));

        server.body.set(jwks(k2));
        advance(TTL - 1);
        assertEquals(listOf("k1", "k2"), kids(cache.keys(URL)), "still fresh just before the TTL");
        advance(1);
        assertEquals(singletonKids("k2"), kids(cache.keys(URL)), "revoked key dropped at the TTL");
        assertEquals(2, server.calls.get());
    }

    @Test
    void failedScheduledRefreshKeepsServingStaleKeysAndRetriesAfterCooldown() throws Exception {
        server.body.set(jwks(k1));
        JwksCache.Snapshot first = cache.keys(URL);

        server.failure.set(new IOException("down"));
        advance(TTL);
        assertSame(first, cache.keys(URL), "stale keys served while the refresh fails");
        assertEquals(2, server.calls.get());

        advance(COOLDOWN - 1);
        assertSame(first, cache.keys(URL));
        assertEquals(2, server.calls.get(), "no retry inside the cooldown");

        server.failure.set(null);
        server.body.set(jwks(k2));
        advance(1);
        assertEquals(singletonKids("k2"), kids(cache.keys(URL)), "retried once the cooldown elapsed");
        assertEquals(3, server.calls.get());
    }

    @Test
    void firstFetchFailureIsThrownAndRetriedOnTheNextCall() throws Exception {
        server.failure.set(new IOException("down"));
        IOException e = assertThrows(IOException.class, () -> cache.keys(URL));
        assertEquals("down", e.getMessage());

        server.failure.set(null);
        server.body.set(jwks(k1));
        assertEquals(singletonKids("k1"), kids(cache.keys(URL)), "no cooldown when nothing is cached");
        assertEquals(2, server.calls.get());
    }

    @Test
    void forcedRefreshAfterMissIsRateLimited() throws Exception {
        server.body.set(jwks(k1));
        JwksCache.Snapshot seen = cache.keys(URL);

        advance(COOLDOWN);
        server.body.set(jwks(k1, k2));
        JwksCache.Snapshot refreshed = cache.refreshAfterMiss(URL, seen);
        assertEquals(listOf("k1", "k2"), kids(refreshed));
        assertEquals(2, server.calls.get());

        advance(COOLDOWN - 1);
        assertSame(refreshed, cache.refreshAfterMiss(URL, refreshed), "second miss inside cooldown");
        assertEquals(2, server.calls.get());

        advance(1);
        cache.refreshAfterMiss(URL, refreshed);
        assertEquals(3, server.calls.get());
    }

    @Test
    void anyFetchAttemptStartsTheCooldown() throws Exception {
        server.body.set(jwks(k1));
        JwksCache.Snapshot seen = cache.keys(URL);
        assertSame(seen, cache.refreshAfterMiss(URL, seen), "the first fetch counts against the cooldown");
        assertEquals(1, server.calls.get());

        advance(TTL);
        JwksCache.Snapshot afterTtl = cache.keys(URL);
        assertSame(afterTtl, cache.refreshAfterMiss(URL, afterTtl), "a TTL refresh counts too");
        assertEquals(2, server.calls.get());
    }

    @Test
    void forcedRefreshFailureIsThrownAndKeepsCachedKeys() throws Exception {
        server.body.set(jwks(k1));
        JwksCache.Snapshot seen = cache.keys(URL);
        advance(COOLDOWN);
        server.failure.set(new IOException("down"));
        assertThrows(IOException.class, () -> cache.refreshAfterMiss(URL, seen));
        assertSame(seen, cache.keys(URL));
    }

    @Test
    void forcedRefreshReturnsANewerSetWithoutFetching() throws Exception {
        server.body.set(jwks(k1));
        JwksCache.Snapshot old = cache.keys(URL);
        advance(TTL);
        server.body.set(jwks(k2));
        JwksCache.Snapshot newer = cache.keys(URL);
        int calls = server.calls.get();
        advance(COOLDOWN);
        assertSame(newer, cache.refreshAfterMiss(URL, old));
        assertEquals(calls, server.calls.get());
    }

    @Test
    void unusableEntriesAreSkipped() throws Exception {
        RsaJsonWebKey enc = RsaJwkGenerator.generateJwk(2048);
        enc.setKeyId("enc");
        enc.setUse(Use.ENCRYPTION);
        RsaJsonWebKey ps256 = RsaJwkGenerator.generateJwk(2048);
        ps256.setKeyId("ps256");
        ps256.setAlgorithm("PS256");
        EllipticCurveJsonWebKey ec = EcJwkGenerator.generateJwk(EllipticCurves.P256);
        ec.setKeyId("ec");
        JsonWebKey oct = OctJwkGenerator.generateJwk(256);
        oct.setKeyId("oct");
        RsaJsonWebKey noKid = RsaJwkGenerator.generateJwk(2048);
        RsaJsonWebKey emptyKid = RsaJwkGenerator.generateJwk(2048);
        emptyKid.setKeyId("");
        RsaJsonWebKey good = RsaJwkGenerator.generateJwk(2048);
        good.setKeyId("good");
        good.setUse(Use.SIGNATURE);
        good.setAlgorithm("RS256");

        String privateRsa = k2.toJson(JsonWebKey.OutputControlLevel.INCLUDE_PRIVATE);
        String body = "{\"keys\":["
                + "{\"kty\":\"OKP\",\"crv\":\"Ed25519\",\"kid\":\"okp\",\"x\":\"11qYAYKxCrfVS_7TyWQHOg7hcvPapiMlrwIaaPcHURo\"},"
                + "{\"kty\":\"unknown\",\"kid\":\"weird\"},"
                + "{\"kty\":\"RSA\",\"kid\":\"no-modulus\",\"e\":\"AQAB\"},"
                + privateRsa + ","
                + noKid.toJson() + "," + emptyKid.toJson() + ","
                + enc.toJson() + "," + ps256.toJson() + "," + ec.toJson() + ","
                + oct.toJson(JsonWebKey.OutputControlLevel.INCLUDE_SYMMETRIC) + ","
                + good.toJson()
                + "]}";
        server.body.set(body);
        assertEquals(singletonKids("good"), kids(cache.keys(URL)));
    }

    @Test
    void aFirstFetchWithNoUsableKeysCachesNothing() throws Exception {
        JsonWebKey oct = OctJwkGenerator.generateJwk(256);
        server.body.set("{\"keys\":[" + oct.toJson(JsonWebKey.OutputControlLevel.INCLUDE_SYMMETRIC) + "]}");
        JwksCache.Snapshot empty = cache.keys(URL);
        assertTrue(empty.keys.isEmpty());
        assertSame(empty, cache.refreshAfterMiss(URL, empty), "the cooldown still applies to forced refreshes");
        assertEquals(1, server.calls.get());

        assertTrue(cache.keys(URL).keys.isEmpty());
        assertEquals(2, server.calls.get(), "nothing was cached, so the next call fetches again");

        server.body.set(jwks(k1));
        assertEquals(singletonKids("k1"), kids(cache.keys(URL)));
        assertEquals(3, server.calls.get());
        cache.keys(URL);
        assertEquals(3, server.calls.get());
    }

    @Test
    void concurrentColdCallersShareOneEmptyResult() throws Exception {
        server.body.set("{\"keys\":[]}");
        server.gate = new CountDownLatch(1);
        List<Future<JwksCache.Snapshot>> results = runConcurrently(8, () -> cache.keys(URL));
        while (server.calls.get() < 1) {
            Thread.sleep(5);
        }
        Thread.sleep(200);
        server.gate.countDown();
        for (Future<JwksCache.Snapshot> f : results) {
            assertTrue(f.get(10, TimeUnit.SECONDS).keys.isEmpty());
        }
        assertEquals(1, server.calls.get(), "queued callers reuse the empty result instead of fetching again");
    }

    @Test
    void aSetWithNoUsableKeysDoesNotReplaceCachedKeys() throws Exception {
        server.body.set(jwks(k1));
        JwksCache.Snapshot cached = cache.keys(URL);
        JsonWebKey oct = OctJwkGenerator.generateJwk(256);
        server.body.set("{\"keys\":[" + oct.toJson(JsonWebKey.OutputControlLevel.INCLUDE_SYMMETRIC) + "]}");

        advance(TTL);
        assertSame(cached, cache.keys(URL), "scheduled refresh: empty result treated as a failure");
        assertEquals(2, server.calls.get());
        advance(COOLDOWN - 1);
        assertSame(cached, cache.keys(URL));
        assertEquals(2, server.calls.get(), "cooldown applies after the empty result");

        advance(1);
        IOException e = assertThrows(IOException.class, () -> cache.refreshAfterMiss(URL, cached));
        assertTrue(e.getMessage().contains("no usable"), e.getMessage());
        assertSame(cached, cache.keys(URL), "forced refresh: cached keys kept");

        server.body.set("{\"keys\":[]}");
        advance(COOLDOWN);
        assertSame(cached, cache.keys(URL), "an empty keys array is treated the same way");
        assertEquals(4, server.calls.get());
    }

    @Test
    void malformedDocumentIsAFetchFailure() {
        server.body.set("not json");
        assertThrows(IOException.class, () -> cache.keys(URL));
        server.body.set("{\"no_keys\":[]}");
        assertThrows(IOException.class, () -> cache.keys(URL));
    }

    @Test
    void keysForADifferentUrlAreNotReused() throws Exception {
        server.body.set(jwks(k1));
        cache.keys(URL);
        server.body.set(jwks(k2));
        assertEquals(singletonKids("k2"), kids(cache.keys("https://other.example/keys")));
        assertEquals(2, server.calls.get());
    }

    @Test
    void concurrentColdCallersShareOneFailedFetch() throws Exception {
        server.failure.set(new IOException("down"));
        server.gate = new CountDownLatch(1);
        List<Future<JwksCache.Snapshot>> results = runConcurrently(8, () -> cache.keys(URL));
        while (server.calls.get() < 1) {
            Thread.sleep(5);
        }
        Thread.sleep(200); // let the other callers queue behind the in-flight fetch
        server.gate.countDown();
        for (Future<JwksCache.Snapshot> f : results) {
            ExecutionException e = assertThrows(ExecutionException.class, () -> f.get(10, TimeUnit.SECONDS));
            assertTrue(e.getCause() instanceof IOException, String.valueOf(e.getCause()));
            assertTrue(e.getCause().getMessage().contains("down"), e.getCause().getMessage());
        }
        assertEquals(1, server.calls.get(), "queued callers reuse the failure instead of fetching again");

        server.gate = null;
        assertThrows(IOException.class, () -> cache.keys(URL));
        assertEquals(2, server.calls.get(), "a caller arriving after the failure retries");
        server.failure.set(null);
        server.body.set(jwks(k1));
        assertEquals(singletonKids("k1"), kids(cache.keys(URL)));
        assertEquals(3, server.calls.get());
    }

    @Test
    void concurrentColdFetchesCollapseIntoOne() throws Exception {
        server.body.set(jwks(k1));
        server.gate = new CountDownLatch(1);
        List<Future<JwksCache.Snapshot>> results = runConcurrently(16, () -> cache.keys(URL));
        Thread.sleep(200);
        server.gate.countDown();
        JwksCache.Snapshot first = results.get(0).get(10, TimeUnit.SECONDS);
        for (Future<JwksCache.Snapshot> f : results) {
            assertSame(first, f.get(10, TimeUnit.SECONDS));
        }
        assertEquals(1, server.calls.get());
    }

    @Test
    void concurrentForcedRefreshesCollapseIntoOne() throws Exception {
        server.body.set(jwks(k1));
        JwksCache.Snapshot seen = cache.keys(URL);
        advance(COOLDOWN);
        server.body.set(jwks(k1, k2));
        server.gate = new CountDownLatch(1);
        List<Future<JwksCache.Snapshot>> results = runConcurrently(16, () -> cache.refreshAfterMiss(URL, seen));
        Thread.sleep(200);
        server.gate.countDown();
        for (Future<JwksCache.Snapshot> f : results) {
            assertEquals(listOf("k1", "k2"), kids(f.get(10, TimeUnit.SECONDS)));
        }
        assertEquals(2, server.calls.get());
    }

    @Test
    void staleKeysAreServedWithoutWaitingForAnInFlightRefresh() throws Exception {
        server.body.set(jwks(k1));
        JwksCache.Snapshot first = cache.keys(URL);
        advance(TTL);
        server.gate = new CountDownLatch(1);
        ExecutorService refresher = Executors.newSingleThreadExecutor();
        try {
            Future<JwksCache.Snapshot> inFlight = refresher.submit(() -> cache.keys(URL));
            while (server.calls.get() < 2) {
                Thread.sleep(5);
            }
            assertSame(first, cache.keys(URL), "served stale keys while the refresh is blocked");
            server.gate.countDown();
            inFlight.get(10, TimeUnit.SECONDS);
            assertEquals(2, server.calls.get());
        } finally {
            server.gate.countDown();
            refresher.shutdownNow();
        }
    }

    private interface Call {
        JwksCache.Snapshot run() throws Exception;
    }

    private static List<Future<JwksCache.Snapshot>> runConcurrently(int n, Call call) throws InterruptedException {
        ExecutorService pool = Executors.newFixedThreadPool(n);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<JwksCache.Snapshot>> results = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            results.add(pool.submit(() -> {
                start.await();
                return call.run();
            }));
        }
        start.countDown();
        pool.shutdown();
        return results;
    }

    private static List<String> singletonKids(String kid) {
        return listOf(kid);
    }

    private static List<String> listOf(String... kids) {
        List<String> out = new ArrayList<>();
        for (String k : kids) {
            out.add(k);
        }
        return out;
    }
}
