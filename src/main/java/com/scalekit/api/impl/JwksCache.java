package com.scalekit.api.impl;

import org.jose4j.jwk.JsonWebKey;
import org.jose4j.jwk.JsonWebKeySet;
import org.jose4j.jwk.RsaJsonWebKey;
import org.jose4j.jwk.Use;
import org.jose4j.jws.AlgorithmIdentifiers;
import org.jose4j.lang.JoseException;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.LongSupplier;

/**
 * Per-client cache of the environment's signing keys (JWKS).
 * <p>
 * Keys are kept for {@link #DEFAULT_TTL_NANOS}. After that the next call refreshes them; if that
 * refresh fails while keys are cached, the cached keys keep being served and the refresh is retried
 * at most once per cooldown. A caller that cannot find a token's key asks for a forced refresh with
 * {@link #refreshAfterMiss}; forced refreshes are limited to one per cooldown, which counts from the
 * last fetch attempt of any kind. Concurrent fetches collapse into one request. Only the caller
 * that starts a scheduled refresh waits for it: while it runs, other callers get the stale keys
 * immediately. Callers with nothing cached, and forced refreshes, wait for the one fetch.
 * <p>
 * A refresh replaces the whole set, so a key the server no longer publishes stops being trusted.
 * Entries that cannot be used to verify RS256 signatures, or that have no {@code kid}, are skipped.
 * A response with no usable key never replaces cached keys: with keys cached it is treated as a
 * failed refresh; with nothing cached, nothing is stored, the callers waiting for that fetch get an
 * empty set (so their tokens fail as having an unknown key), and the next call fetches again.
 * <p>
 * The clock is monotonic ({@link System#nanoTime()} in production), so wall-clock changes do not
 * affect expiry or the cooldown.
 * <p>
 * Thread safe. Fetches are serialised with a {@link ReentrantLock} (not {@code synchronized}, so
 * virtual threads are not pinned during the HTTP call); reads of a fresh set take no lock.
 */
final class JwksCache {

    static final long DEFAULT_TTL_NANOS = TimeUnit.MINUTES.toNanos(10);
    static final long DEFAULT_COOLDOWN_NANOS = TimeUnit.SECONDS.toNanos(30);

    /** Downloads the JWKS document at a URL. */
    interface Fetcher {
        String fetch(String url) throws IOException;
    }

    /** An immutable set of usable keys fetched from one URL. */
    static final class Snapshot {
        final String url;
        final List<JsonWebKey> keys;
        final long fetchedAtNanos;

        Snapshot(String url, List<JsonWebKey> keys, long fetchedAtNanos) {
            this.url = url;
            this.keys = Collections.unmodifiableList(new ArrayList<>(keys));
            this.fetchedAtNanos = fetchedAtNanos;
        }
    }

    private final Fetcher fetcher;
    private final LongSupplier nanoClock;
    private final long ttlNanos;
    private final long cooldownNanos;
    private final ReentrantLock lock = new ReentrantLock();

    private volatile Snapshot snapshot;
    /** Time of the last fetch attempt (any kind, success or failure). Written under {@link #lock}. */
    private volatile long lastAttemptNanos;
    private volatile boolean attempted;
    /** Number of finished fetch attempts. Written under {@link #lock}. */
    private volatile long completedAttempts;
    /**
     * Outcome of the most recent attempt that callers waiting for it share: its failure, or the
     * uncached empty set it produced, and its URL. Both null after an attempt that stored keys.
     * Guarded by {@link #lock}.
     */
    private IOException lastFailure;
    private Snapshot lastEmpty;
    private String lastOutcomeUrl;

    JwksCache(Fetcher fetcher) {
        this(fetcher, System::nanoTime, DEFAULT_TTL_NANOS, DEFAULT_COOLDOWN_NANOS);
    }

    JwksCache(Fetcher fetcher, LongSupplier nanoClock, long ttlNanos, long cooldownNanos) {
        this.fetcher = fetcher;
        this.nanoClock = nanoClock;
        this.ttlNanos = ttlNanos;
        this.cooldownNanos = cooldownNanos;
    }

    /**
     * Returns the cached keys for {@code url}, fetching them when there are none or they are older
     * than the TTL.
     *
     * @throws IOException when there are no cached keys for {@code url} and the fetch fails
     */
    Snapshot keys(String url) throws IOException {
        Snapshot current = snapshot;
        long now = nanoClock.getAsLong();
        if (current != null && current.url.equals(url)) {
            if (now - current.fetchedAtNanos < ttlNanos || !cooldownElapsed(now)) {
                return current;
            }
        }
        if (current != null && current.url.equals(url) && !current.keys.isEmpty()) {
            // Stale: the caller that gets the lock refreshes; the others use the stale set at once
            // instead of waiting for the network.
            if (!lock.tryLock()) {
                return current;
            }
            try {
                Snapshot latest = snapshot;
                now = nanoClock.getAsLong();
                if (latest != current && latest != null && latest.url.equals(url)) {
                    return latest;
                }
                if (!cooldownElapsed(now)) {
                    return current;
                }
                try {
                    return fetchLocked(url);
                } catch (IOException e) {
                    // Keep serving the previous keys during an outage; retried after the cooldown.
                    return current;
                }
            } finally {
                lock.unlock();
            }
        }

        // No usable keys for this URL yet: every caller waits for the one fetch. Callers that were
        // queued behind a failed attempt get its failure instead of each fetching again in turn.
        long attemptsBeforeWaiting = completedAttempts;
        lock.lock();
        try {
            Snapshot latest = snapshot;
            now = nanoClock.getAsLong();
            if (latest != null && latest.url.equals(url)
                    && (now - latest.fetchedAtNanos < ttlNanos || !cooldownElapsed(now))) {
                return latest;
            }
            if (completedAttempts != attemptsBeforeWaiting && url.equals(lastOutcomeUrl)) {
                if (lastFailure != null) {
                    throw new IOException(lastFailure.getMessage(), lastFailure);
                }
                if (lastEmpty != null) {
                    return lastEmpty;
                }
            }
            return fetchLocked(url);
        } finally {
            lock.unlock();
        }
    }

    /**
     * Forces a refresh after a token's key was not found in {@code seen}. Returns the newer set if
     * another caller already refreshed, or {@code seen} unchanged when the cooldown has not elapsed.
     *
     * @throws IOException when the forced fetch fails
     */
    Snapshot refreshAfterMiss(String url, Snapshot seen) throws IOException {
        lock.lock();
        try {
            Snapshot latest = snapshot;
            if (latest != seen && latest != null && latest.url.equals(url)) {
                return latest;
            }
            if (!cooldownElapsed(nanoClock.getAsLong())) {
                return seen;
            }
            return fetchLocked(url);
        } finally {
            lock.unlock();
        }
    }

    private boolean cooldownElapsed(long now) {
        return !attempted || now - lastAttemptNanos >= cooldownNanos;
    }

    private Snapshot fetchLocked(String url) throws IOException {
        lastAttemptNanos = nanoClock.getAsLong();
        attempted = true;
        try {
            Snapshot fresh = fetchAndStore(url);
            lastFailure = null;
            lastEmpty = fresh.keys.isEmpty() ? fresh : null;
            lastOutcomeUrl = fresh.keys.isEmpty() ? url : null;
            return fresh;
        } catch (IOException e) {
            lastFailure = e;
            lastEmpty = null;
            lastOutcomeUrl = url;
            throw e;
        } finally {
            // Counted on completion, so a caller that read the counter while this attempt was in
            // flight sees it advance and reuses its outcome.
            completedAttempts++;
        }
    }

    private Snapshot fetchAndStore(String url) throws IOException {
        String json = fetcher.fetch(url);
        List<JsonWebKey> usable;
        try {
            usable = usableKeys(new JsonWebKeySet(json));
        } catch (JoseException | RuntimeException e) {
            throw new IOException("Failed to parse signing keys: " + e.getMessage(), e);
        }
        if (usable.isEmpty()) {
            Snapshot previous = snapshot;
            if (previous != null && previous.url.equals(url)) {
                // A response with no usable key never wipes out working keys: it counts as a failed refresh.
                throw new IOException("Signing key response contained no usable RS256 key");
            }
            // Nothing cached: store nothing, so the next call fetches again. This call's token fails
            // as having an unknown key.
            return new Snapshot(url, usable, nanoClock.getAsLong());
        }
        Snapshot fresh = new Snapshot(url, usable, nanoClock.getAsLong());
        snapshot = fresh;
        return fresh;
    }

    /**
     * Keeps only public RSA keys with a {@code kid}, meant for signatures with RS256 (or no algorithm
     * stated). jose4j
     * already drops entries it cannot parse at all (unknown {@code kty}, missing members).
     */
    static List<JsonWebKey> usableKeys(JsonWebKeySet set) {
        List<JsonWebKey> usable = new ArrayList<>();
        for (JsonWebKey key : set.getJsonWebKeys()) {
            if (!(key instanceof RsaJsonWebKey)) {
                continue;
            }
            RsaJsonWebKey rsa = (RsaJsonWebKey) key;
            if (rsa.getPrivateKey() != null) {
                continue;
            }
            String use = rsa.getUse();
            if (use != null && !Use.SIGNATURE.equals(use)) {
                continue;
            }
            String alg = rsa.getAlgorithm();
            if (alg != null && !AlgorithmIdentifiers.RSA_USING_SHA256.equals(alg)) {
                continue;
            }
            String kid = rsa.getKeyId();
            if (kid == null || kid.isEmpty()) {
                continue;
            }
            usable.add(rsa);
        }
        return usable;
    }
}
