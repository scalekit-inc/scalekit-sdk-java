package com.scalekit.api.impl;

import com.scalekit.Environment;
import com.scalekit.exceptions.APIException;
import com.sun.net.httpserver.HttpServer;
import org.jose4j.jwk.JsonWebKeySet;
import org.jose4j.jwk.OctJwkGenerator;
import org.jose4j.jwk.JsonWebKey;
import org.jose4j.jwk.RsaJsonWebKey;
import org.jose4j.jwk.RsaJwkGenerator;
import org.jose4j.jws.AlgorithmIdentifiers;
import org.jose4j.jws.JsonWebSignature;
import org.jose4j.jwt.JwtClaims;
import org.jose4j.jwt.NumericDate;
import org.jose4j.keys.HmacKey;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.Key;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Signing-key caching and rotation through the public validation methods. Runs offline: keys
 * are served from a local HTTP server standing in for the environment's /keys endpoint, which
 * counts requests, and tokens are signed locally. The cache's clock is a fake one.
 */
class ScalekitAuthClientJwksTest {

    private static final long TTL = TimeUnit.MINUTES.toNanos(10);
    private static final long COOLDOWN = TimeUnit.SECONDS.toNanos(30);

    private static RsaJsonWebKey k1;
    private static RsaJsonWebKey k2;
    private static RsaJsonWebKey stranger;

    private final AtomicReference<String> body = new AtomicReference<>();
    private final AtomicInteger status = new AtomicInteger(200);
    private final AtomicInteger hits = new AtomicInteger();
    private final AtomicLong now = new AtomicLong(1_000_000_000L);
    private volatile CountDownLatch gate;
    private Environment previousEnvironment;
    private HttpServer server;
    private ScalekitAuthClient auth;

    @BeforeAll
    static void keys() throws Exception {
        k1 = RsaJwkGenerator.generateJwk(2048);
        k1.setKeyId("k1");
        k2 = RsaJwkGenerator.generateJwk(2048);
        k2.setKeyId("k2");
        stranger = RsaJwkGenerator.generateJwk(2048);
        stranger.setKeyId("not-published");
    }

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        server.createContext("/keys", exchange -> {
            hits.incrementAndGet();
            CountDownLatch g = gate;
            if (g != null) {
                try {
                    g.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            byte[] bytes = body.get().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(status.get(), bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        try {
            previousEnvironment = Environment.defaultConfig();
        } catch (RuntimeException notConfigured) {
            previousEnvironment = null;
        }
        Environment.configure("http://localhost:" + server.getAddress().getPort(), "cid", "secret");
        auth = new ScalekitAuthClient(now::get);
        publish(k1);
    }

    @AfterEach
    void stop() {
        server.stop(0);
        // Environment is process-wide; put back whatever other test classes configured.
        if (previousEnvironment != null) {
            Environment.configure(previousEnvironment.siteName, previousEnvironment.clientId,
                    previousEnvironment.clientSecret);
        }
    }

    private void advance(long nanos) {
        now.addAndGet(nanos);
    }

    private void publish(JsonWebKey... keys) {
        body.set(new JsonWebKeySet(keys).toJson());
    }

    private static String sign(Key key, String kid, String alg) throws Exception {
        JwtClaims claims = new JwtClaims();
        claims.setSubject("user_1");
        claims.setExpirationTime(NumericDate.fromSeconds(NumericDate.now().getValue() + 600));
        JsonWebSignature jws = new JsonWebSignature();
        jws.setPayload(claims.toJson());
        jws.setKey(key);
        if (kid != null) {
            jws.setKeyIdHeaderValue(kid);
        }
        jws.setAlgorithmHeaderValue(alg);
        jws.setDoKeyValidation(false);
        return jws.getCompactSerialization();
    }

    private static String sign(RsaJsonWebKey key) throws Exception {
        return sign(key.getPrivateKey(), key.getKeyId(), AlgorithmIdentifiers.RSA_USING_SHA256);
    }

    private void assertValid(String token) {
        assertTrue(auth.validateAccessToken(token));
        assertEquals("user_1", auth.validateAccessTokenAndGetClaims(token).get("sub"));
    }

    private static APIException assertRejected(Executable call) {
        APIException e = assertThrows(APIException.class, call);
        for (Throwable t = e; t != null; t = t.getCause()) {
            assertFalse(t instanceof NullPointerException, "no NullPointerException in the cause chain");
        }
        return e;
    }

    @Test
    void keysAreFetchedOnceForManyValidations() throws Exception {
        String token = sign(k1);
        for (int i = 0; i < 10; i++) {
            assertValid(token);
        }
        assertEquals(1, hits.get());
    }

    @Test
    void rotatedKeyIsPickedUpWithOneRefetch() throws Exception {
        assertValid(sign(k1));
        assertEquals(1, hits.get());

        publish(k1, k2);
        advance(COOLDOWN);
        assertValid(sign(k2));
        assertEquals(2, hits.get(), "one refetch for the new key");
        assertValid(sign(k1));
        assertValid(sign(k2));
        assertEquals(2, hits.get());
    }

    @Test
    void unknownKeyIdThrowsApiExceptionAndRefetchesAtMostOncePerCooldown() throws Exception {
        assertValid(sign(k1));
        advance(COOLDOWN);
        String token = sign(stranger);

        APIException e = assertRejected(() -> auth.validateAccessToken(token));
        assertTrue(e.getMessage().startsWith("Failed to validate token: No signing key matches the token's key ID 'not-published'"),
                e.getMessage());
        assertEquals(2, hits.get(), "one forced refetch");

        APIException claims = assertRejected(() -> auth.validateAccessTokenAndGetClaims(token));
        assertTrue(claims.getMessage().startsWith("Failed to validate token and get claims: No signing key matches"),
                claims.getMessage());
        assertRejected(() -> auth.validateAccessToken(sign(stranger.getPrivateKey(), "random-2",
                AlgorithmIdentifiers.RSA_USING_SHA256)));
        assertEquals(2, hits.get(), "further unknown key IDs inside the cooldown do not refetch");
        assertValid(sign(k1));

        advance(COOLDOWN);
        assertRejected(() -> auth.validateAccessToken(token));
        assertEquals(3, hits.get(), "refetches again once the cooldown has elapsed");
    }

    @Test
    void firstFetchStartsTheCooldown() throws Exception {
        assertValid(sign(k1));
        publish(k1, k2);
        assertRejected(() -> auth.validateAccessToken(sign(k2)));
        assertEquals(1, hits.get());
        advance(COOLDOWN);
        assertValid(sign(k2));
        assertEquals(2, hits.get());
    }

    @Test
    void failedScheduledRefreshKeepsServingCachedKeys() throws Exception {
        assertValid(sign(k1));
        status.set(500);
        advance(TTL);
        assertValid(sign(k1));
        assertEquals(2, hits.get(), "refresh attempted once");
        advance(COOLDOWN - 1);
        assertValid(sign(k1));
        assertEquals(2, hits.get(), "no retry inside the cooldown");
        advance(1);
        assertValid(sign(k1));
        assertEquals(3, hits.get(), "retried after the cooldown");

        status.set(200);
        publish(k2);
        advance(COOLDOWN);
        assertValid(sign(k2));
        assertEquals(4, hits.get(), "the first refresh after recovery replaces the stale keys");
        assertRejected(() -> auth.validateAccessToken(sign(k1)));
    }

    @Test
    void onlyTheCallerThatStartsAScheduledRefreshWaitsForIt() throws Exception {
        String token = sign(k1);
        assertValid(token);
        advance(TTL);
        gate = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(9);
        try {
            Future<Boolean> refresher = pool.submit(() -> auth.validateAccessToken(token));
            while (hits.get() < 2) {
                Thread.sleep(5);
            }
            List<Future<Boolean>> others = new ArrayList<>();
            for (int i = 0; i < 8; i++) {
                others.add(pool.submit(() -> auth.validateAccessToken(token)));
            }
            for (Future<Boolean> f : others) {
                assertTrue(f.get(5, TimeUnit.SECONDS), "validated with the stale keys while the refresh is held");
            }
            assertFalse(refresher.isDone(), "the refreshing caller is still waiting for the server");
            gate.countDown();
            assertTrue(refresher.get(10, TimeUnit.SECONDS));
            assertEquals(2, hits.get(), "exactly one refresh");
        } finally {
            gate.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    void removedKeyStopsBeingTrustedAtTheTtl() throws Exception {
        publish(k1, k2);
        assertValid(sign(k1));
        publish(k2);
        advance(TTL - 1);
        assertValid(sign(k1));
        advance(1);
        assertRejected(() -> auth.validateAccessToken(sign(k1)));
        assertValid(sign(k2));
        assertEquals(2, hits.get());
    }

    @Test
    void forcedRefetchDropsRemovedKeysImmediately() throws Exception {
        publish(k1, k2);
        assertValid(sign(k1));
        publish(k2);
        advance(COOLDOWN);
        assertRejected(() -> auth.validateAccessToken(sign(stranger)));
        assertEquals(2, hits.get());
        assertRejected(() -> auth.validateAccessToken(sign(k1)));
        assertValid(sign(k2));
    }

    @Test
    void forcedRefetchFailureIsTheCause() throws Exception {
        assertValid(sign(k1));
        status.set(500);
        advance(COOLDOWN);
        String token = sign(stranger);
        APIException e = assertRejected(() -> auth.validateAccessToken(token));
        assertTrue(e.getMessage().contains("No signing key matches"), e.getMessage());
        Throwable fetchFailure = e.getCause().getCause();
        assertTrue(fetchFailure instanceof IOException, String.valueOf(fetchFailure));
        assertTrue(fetchFailure.getMessage().startsWith("Failed to fetch keys"), fetchFailure.getMessage());
        assertValid(sign(k1));
    }

    @Test
    void firstFetchFailureThrowsApiException() throws Exception {
        status.set(503);
        APIException e = assertRejected(() -> auth.validateAccessToken(sign(k1)));
        assertTrue(e.getMessage().contains("Failed to fetch keys"), e.getMessage());

        status.set(200);
        assertValid(sign(k1));
    }

    @Test
    void unusableKeysInTheSetAreSkipped() throws Exception {
        JsonWebKey oct = OctJwkGenerator.generateJwk(256);
        oct.setKeyId("oct");
        body.set("{\"keys\":[{\"kty\":\"unknown\",\"kid\":\"weird\"},"
                + oct.toJson(JsonWebKey.OutputControlLevel.INCLUDE_SYMMETRIC) + ","
                + k1.toJson() + "]}");
        assertValid(sign(k1));
    }

    @Test
    void noUsableKeyWithNothingCachedIsAnUnknownKeyError() throws Exception {
        body.set("{\"keys\":[]}");
        APIException e = assertRejected(() -> auth.validateAccessToken(sign(k1)));
        assertTrue(e.getMessage().contains("No signing key matches the token's key ID 'k1'"), e.getMessage());
        assertEquals(1, hits.get(), "one fetch per validation; the forced refetch is inside the cooldown");
        assertRejected(() -> auth.validateAccessTokenAndGetClaims(sign(k1)));
        assertEquals(2, hits.get(), "nothing cached, so the next call fetches again");

        publish(k1);
        assertValid(sign(k1));
        assertEquals(3, hits.get());
    }

    @Test
    void publishedKeyWithoutKeyIdIsNotUsed() throws Exception {
        RsaJsonWebKey noKid = RsaJwkGenerator.generateJwk(2048);
        publish(noKid, k1);
        assertValid(sign(k1));
        // Signed by the key-ID-less key: only k1 is a candidate, so the signature does not verify.
        assertFalse(auth.validateAccessToken(
                sign(noKid.getPrivateKey(), null, AlgorithmIdentifiers.RSA_USING_SHA256)));
        assertEquals(1, hits.get());
    }

    @Test
    void responseWithNoUsableKeyDoesNotDropCachedKeys() throws Exception {
        assertValid(sign(k1));
        JsonWebKey oct = OctJwkGenerator.generateJwk(256);
        body.set("{\"keys\":[" + oct.toJson(JsonWebKey.OutputControlLevel.INCLUDE_SYMMETRIC) + "]}");
        advance(TTL);
        assertValid(sign(k1));
        assertEquals(2, hits.get());
        advance(COOLDOWN);
        assertRejected(() -> auth.validateAccessToken(sign(stranger)));
        assertEquals(3, hits.get());
        assertValid(sign(k1));
    }

    @Test
    void onlyRs256IsAccepted() throws Exception {
        assertValid(sign(k1));
        assertRejected(() -> auth.validateAccessToken(
                sign(k1.getPrivateKey(), "k1", AlgorithmIdentifiers.RSA_PSS_USING_SHA256)));
        assertRejected(() -> auth.validateAccessTokenAndGetClaims(
                sign(k1.getPrivateKey(), "k1", AlgorithmIdentifiers.RSA_USING_SHA512)));
        byte[] secret = k1.getRsaPublicKey().getEncoded();
        assertRejected(() -> auth.validateAccessToken(
                sign(new HmacKey(secret), "k1", AlgorithmIdentifiers.HMAC_SHA256)));
        assertEquals(1, hits.get(), "a disallowed algorithm never triggers a refetch");
    }

    @Test
    void wrongSignatureForAKnownKeyReturnsFalseWithoutRefetch() throws Exception {
        String forged = sign(stranger.getPrivateKey(), "k1", AlgorithmIdentifiers.RSA_USING_SHA256);
        assertFalse(auth.validateAccessToken(forged));
        assertRejected(() -> auth.validateAccessTokenAndGetClaims(forged));
        assertEquals(1, hits.get());
    }

    @Test
    void tokenWithoutKeyIdIsVerifiedAgainstThePublishedKeys() throws Exception {
        publish(k1, k2);
        assertValid(sign(k2.getPrivateKey(), null, AlgorithmIdentifiers.RSA_USING_SHA256));
        assertFalse(auth.validateAccessToken(
                sign(stranger.getPrivateKey(), null, AlgorithmIdentifiers.RSA_USING_SHA256)));
    }

    @Test
    void eachClientHasItsOwnCache() throws Exception {
        assertValid(sign(k1));
        ScalekitAuthClient other = new ScalekitAuthClient(now::get);
        assertTrue(other.validateAccessToken(sign(k1)));
        assertEquals(2, hits.get());
    }
}
