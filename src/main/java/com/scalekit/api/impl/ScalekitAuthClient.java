package com.scalekit.api.impl;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.scalekit.Environment;
import com.scalekit.api.AuthClient;
import com.scalekit.exceptions.APIException;
import com.scalekit.internal.http.*;
import org.apache.http.HttpEntity;
import org.apache.http.client.config.RequestConfig;
import org.apache.http.client.methods.CloseableHttpResponse;
import org.apache.http.client.methods.HttpGet;
import org.apache.http.client.methods.HttpPost;
import org.apache.http.entity.StringEntity;
import org.apache.http.impl.client.CloseableHttpClient;
import org.apache.http.impl.client.HttpClients;
import org.apache.http.impl.conn.PoolingHttpClientConnectionManager;
import org.apache.http.util.EntityUtils;
import org.jose4j.jwa.AlgorithmConstraints;
import org.jose4j.jwk.JsonWebKey;
import org.jose4j.jwk.VerificationJwkSelector;
import org.jose4j.jws.AlgorithmIdentifiers;
import org.jose4j.jws.JsonWebSignature;
import org.jose4j.jwt.JwtClaims;
import org.jose4j.jwt.consumer.InvalidJwtException;
import org.jose4j.jwt.consumer.JwtConsumer;
import org.jose4j.jwt.consumer.JwtConsumerBuilder;
import org.jose4j.lang.JoseException;

import java.io.IOException;
import java.io.UnsupportedEncodingException;
import java.net.*;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.stream.Collectors;
import java.util.Map;

import static com.scalekit.internal.Constants.*;

public class ScalekitAuthClient implements AuthClient {

    private static final AlgorithmConstraints RS256_ONLY =
            new AlgorithmConstraints(AlgorithmConstraints.ConstraintType.PERMIT, AlgorithmIdentifiers.RSA_USING_SHA256);

    private final CloseableHttpClient httpClient;
    private final ObjectMapper objectMapper;
    /** Signing keys of the environment, cached per client. */
    private final JwksCache jwksCache;

    public ScalekitAuthClient() {
        this(System::nanoTime);
    }

    /** Test seam: the clock used for signing-key cache expiry and cooldown. */
    ScalekitAuthClient(LongSupplier nanoClock) {
        this.jwksCache = new JwksCache(this::fetchJsonWebKeys, nanoClock,
                JwksCache.DEFAULT_TTL_NANOS, JwksCache.DEFAULT_COOLDOWN_NANOS);

        PoolingHttpClientConnectionManager connManager = new PoolingHttpClientConnectionManager();
        connManager.setMaxTotal(20);
        connManager.setDefaultMaxPerRoute(10);

        RequestConfig requestConfig = RequestConfig.custom()
                .setConnectTimeout(5000)
                .setSocketTimeout(10000)
                .setConnectionRequestTimeout(5000)
                .build();

        this.httpClient = HttpClients.custom()
                .setConnectionManager(connManager)
                .setDefaultRequestConfig(requestConfig)
                .evictExpiredConnections()
                .evictIdleConnections(30, TimeUnit.SECONDS)
                .build();

        this.objectMapper = new ObjectMapper();
        this.objectMapper.configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
    }


    public String generateClientToken(String clientId, String clientSecret) {
        if (clientId == null || clientId.trim().isEmpty()) {
            throw new IllegalArgumentException("clientId must not be null or blank");
        }
        if (clientSecret == null || clientSecret.trim().isEmpty()) {
            throw new IllegalArgumentException("clientSecret must not be null or blank");
        }
        Map<String, String> parameters = new HashMap<>();
        parameters.put(GRANT_TYPE, CLIENT_CREDENTIALS);
        parameters.put(CLIENT_ID, clientId);
        parameters.put(CLIENT_SECRET, clientSecret);

        try {
            return authenticate(parameters).getAccessToken();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new APIException("Failed to generate client token: thread was interrupted", e);
        } catch (IOException | URISyntaxException e) {
            throw new APIException("Failed to generate client token: " + e.getMessage(), e);
        }
    }

    public String getClientAccessToken() {
        Environment environment = Environment.defaultConfig();
        return generateClientToken(environment.clientId, environment.clientSecret);
    }


    /**
     * getAuthorizationUrl generates an authorization URL
     * @param redirectUri: The redirect URI
     * @param options: The AuthorizationUrlOptions
     * @return URL: The authorization URL
     */
    public URL getAuthorizationUrl(String redirectUri, AuthorizationUrlOptions options) {
        List<String> scopes = new ArrayList<>();
        scopes.add("openid");
        scopes.add("profile");
        scopes.add("email");

        if (options.getScopes() != null) {
            scopes = new ArrayList<>(options.getScopes());
        }

        StringJoiner qs = new StringJoiner("&");

        try {
            qs.add("response_type=code");
            qs.add("client_id=" + URLEncoder.encode(Environment.defaultConfig().clientId, StandardCharsets.UTF_8.name()));
            qs.add("redirect_uri=" + URLEncoder.encode(redirectUri, StandardCharsets.UTF_8.name()));
            qs.add("scope=" + URLEncoder.encode(String.join(" ", scopes), StandardCharsets.UTF_8.name()));

            if (options.getState() != null && !options.getState().isEmpty()) {
                qs.add("state=" + URLEncoder.encode(options.getState(), StandardCharsets.UTF_8.name()));
            }
            if (options.getNonce() != null && !options.getNonce().isEmpty()) {
                qs.add("nonce=" + URLEncoder.encode(options.getNonce(), StandardCharsets.UTF_8.name()));
            }
            if (options.getLoginHint() != null && !options.getLoginHint().isEmpty()) {
                qs.add("login_hint=" + URLEncoder.encode(options.getLoginHint(), StandardCharsets.UTF_8.name()));
            }
            if (options.getDomainHint() != null && !options.getDomainHint().isEmpty()) {
                qs.add("domain_hint=" + URLEncoder.encode(options.getDomainHint(), StandardCharsets.UTF_8.name()));
                qs.add("domain=" + URLEncoder.encode(options.getDomainHint(), StandardCharsets.UTF_8.name()));
            }
            if (options.getConnectionId() != null && !options.getConnectionId().isEmpty()) {
                qs.add("connection_id=" + URLEncoder.encode(options.getConnectionId(), StandardCharsets.UTF_8.name()));
            }
            if (options.getOrganizationId() != null && !options.getOrganizationId().isEmpty()) {
                qs.add("organization_id=" + URLEncoder.encode(options.getOrganizationId(), StandardCharsets.UTF_8.name()));
            }
            if (options.getCodeChallenge() != null && !options.getCodeChallenge().isEmpty()) {
                qs.add("code_challenge=" + URLEncoder.encode(options.getCodeChallenge(), StandardCharsets.UTF_8.name()));
            }
            if (options.getCodeChallengeMethod() != null && !options.getCodeChallengeMethod().isEmpty()) {
                qs.add("code_challenge_method=" + URLEncoder.encode(options.getCodeChallengeMethod(), StandardCharsets.UTF_8.name()));
            }
            if (options.getProvider() != null && !options.getProvider().isEmpty()) {
                qs.add("provider=" + URLEncoder.encode(options.getProvider(), StandardCharsets.UTF_8.name()));
            }
            if (options.getPrompt() != null && !options.getPrompt().isEmpty()) {
                qs.add("prompt=" + URLEncoder.encode(options.getPrompt(), StandardCharsets.UTF_8.name()));
            }

            String urlString = String.format("%s/%s?%s", Environment.defaultConfig().siteName , AUTHORIZATION_ENDPOINT, qs);

            return new URL(urlString);
        } catch (MalformedURLException | UnsupportedEncodingException e) {
            throw new APIException("Invalid URL" + redirectUri + e.getMessage());
        }
    }

    /**
     * validateAccessToken validates an access token
     * @param jwt: The JWT token
     * @return boolean: True if the token is valid
     */
    public boolean validateAccessToken(String jwt) throws APIException {
        return validateAccessToken(jwt, null);
    }

    /**
     * validateAccessToken validates an access token, optionally enforcing the
     * expected issuer and audience.
     * <p>
     * Returns {@code false} when the signature does not verify. Any other failure
     * (expired token, or an issuer/audience mismatch when the option is set) is
     * thrown as an {@link APIException} rather than returned as {@code false}.
     * <p>
     * Only RS256-signed tokens are accepted. Signing keys are cached for up to 10 minutes and
     * fetched again (at most once every 30 seconds) when the token's key is not cached.
     * @param jwt: The JWT token
     * @param options: Optional issuer/audience validation options (may be null)
     * @return boolean: True if the token is valid
     * @throws APIException if the token is expired, fails an issuer/audience check, is not
     *         signed with RS256, names an unknown signing key, or the keys cannot be fetched
     */
    public boolean validateAccessToken(String jwt, TokenValidationOptions options) throws APIException {
        try {
            if (!verifySignature(jwt)) {
                return false;
            }

            //  verify the expiry (and optionally issuer/audience)
            JwtConsumer jwtConsumer = buildJwtConsumer(options);

            // This will throw an exception if the token is expired or fails issuer/audience checks
            jwtConsumer.processToClaims(jwt);

            return true;
        } catch (Exception e) {
            throw new APIException("Failed to validate token: " + e.getMessage(), e);
        }
    }

    /**
     * validateAccessTokenAndGetClaims validates an access token and returns the decoded claims
     * @param jwt: The JWT token
     * @return a Map&lt;String, Object&gt; containing the decoded claims from the token
     */
    public Map<String, Object> validateAccessTokenAndGetClaims(String jwt) throws APIException {
        return validateAccessTokenAndGetClaims(jwt, null);
    }

    /**
     * validateAccessTokenAndGetClaims validates an access token, optionally enforcing the
     * expected issuer(s) and audience, and returns the decoded claims. The token is valid if
     * its issuer equals the {@code issuer} value of {@link TokenValidationOptions},
     * or any entry of its {@code issuers} list.
     * <p>
     * Only RS256-signed tokens are accepted. Signing keys are cached for up to 10 minutes and
     * fetched again (at most once every 30 seconds) when the token's key is not cached.
     * @param jwt: The JWT token
     * @param options: Optional issuer/audience validation options (may be null)
     * @return a Map&lt;String, Object&gt; containing the decoded claims from the token
     * @throws APIException if the signature is invalid, the token is expired, it fails an issuer/audience check,
     *         it is not signed with RS256, it names an unknown signing key, or the keys cannot be fetched
     */
    public Map<String, Object> validateAccessTokenAndGetClaims(String jwt, TokenValidationOptions options) throws APIException {
        try {
            if (!verifySignature(jwt)) {
                throw new APIException("Invalid token signature");
            }

            //  verify the expiry (and optionally issuer/audience) and get claims
            JwtConsumer jwtConsumer = buildJwtConsumer(options);

            // This will throw an exception if the token is expired
            JwtClaims jwtClaims = jwtConsumer.processToClaims(jwt);

            // Convert JWT claims to Map
            return objectMapper.readValue(jwtClaims.toJson(), new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() {});
        } catch (Exception e) {
            throw new APIException("Failed to validate token and get claims: " + e.getMessage(), e);
        }
    }

    /**
     * Builds the claims consumer shared by validateAccessToken and
     * validateAccessTokenAndGetClaims so both apply identical issuer/audience rules.
     * The signature is verified by the caller before this consumer runs.
     */
    private static JwtConsumer buildJwtConsumer(TokenValidationOptions options) {
        JwtConsumerBuilder builder = new JwtConsumerBuilder()
            .setRequireExpirationTime()
            .setAllowedClockSkewInSeconds(30)
            .setSkipSignatureVerification(); // Already verified by the caller

        // The accepted set is issuer (when non-empty) plus every entry of issuers. The check is
        // skipped only when that set is empty because nothing was configured; a non-empty
        // issuers list is always enforced, even when its entries are blank, so it fails closed.
        // The token is valid if its iss exactly equals ANY accepted entry, and a token without
        // an iss claim is rejected (requireIssuer = true).
        if (options != null) {
            List<String> accepted = new ArrayList<>();
            if (options.getIssuer() != null && !options.getIssuer().isEmpty()) {
                accepted.add(options.getIssuer());
            }
            if (options.getIssuers() != null) {
                accepted.addAll(options.getIssuers());
            }
            if (!accepted.isEmpty()) {
                builder.setExpectedIssuers(true, accepted.toArray(new String[0]));
            }
        }

        if (options != null && options.getAudience() != null && !options.getAudience().isEmpty()) {
            builder.setExpectedAudience(options.getAudience().toArray(new String[0]));
        } else {
            builder.setSkipDefaultAudienceValidation();
        }

        return builder.build();
    }

    /**
     * Verifies the token's RS256 signature with the environment's signing keys. The algorithm is
     * fixed to RS256 and never taken from the token header. Keys come from {@link #jwksCache}; when
     * no cached key matches the token, the keys are fetched again once (rate-limited) before giving up.
     *
     * @return whether the signature verifies with the selected key
     * @throws JoseException if the token is malformed, does not use RS256, or no signing key matches it
     * @throws IOException   if the keys cannot be fetched and none are cached
     */
    private boolean verifySignature(String jwt) throws JoseException, IOException {
        JsonWebSignature jws = new JsonWebSignature();
        jws.setAlgorithmConstraints(RS256_ONLY);
        jws.setCompactSerialization(jwt);

        String alg = jws.getAlgorithmHeaderValue();
        if (!AlgorithmIdentifiers.RSA_USING_SHA256.equals(alg)) {
            throw new JoseException("Token algorithm " + describe(alg) + " is not allowed; only RS256 is accepted");
        }

        jws.setKey(selectKey(jws).getKey());
        return jws.verifySignature();
    }

    /**
     * Finds the cached key for the token, refetching the key set once when none matches (for example
     * right after the environment's signing key was rotated).
     */
    private JsonWebKey selectKey(JsonWebSignature jws) throws JoseException, IOException {
        String url = Environment.defaultConfig().siteName + KEYS_ENDPOINT;
        VerificationJwkSelector selector = new VerificationJwkSelector();

        JwksCache.Snapshot cached = jwksCache.keys(url);
        JsonWebKey jwk = pick(selector, jws, cached.keys);
        if (jwk != null) {
            return jwk;
        }

        IOException refreshFailure = null;
        try {
            JwksCache.Snapshot refreshed = jwksCache.refreshAfterMiss(url, cached);
            if (refreshed != cached) {
                jwk = pick(selector, jws, refreshed.keys);
            }
        } catch (IOException e) {
            refreshFailure = e;
        }
        if (jwk == null) {
            throw new JoseException("No signing key matches the token's key ID " + describe(jws.getKeyIdHeaderValue()),
                    refreshFailure);
        }
        return jwk;
    }

    /**
     * Returns the key the token names (by {@code kid}, or by type when it has none), or {@code null}
     * when none matches. Several candidates are disambiguated by trying the signature; if none verifies,
     * the first candidate is returned so the caller reports an invalid signature, not a missing key.
     */
    private static JsonWebKey pick(VerificationJwkSelector selector, JsonWebSignature jws, List<JsonWebKey> keys)
            throws JoseException {
        List<JsonWebKey> candidates = selector.selectList(jws, keys);
        if (candidates == null || candidates.isEmpty()) {
            return null;
        }
        if (candidates.size() == 1) {
            return candidates.get(0);
        }
        JsonWebKey verified = selector.selectWithVerifySignatureDisambiguate(jws, candidates);
        return verified != null ? verified : candidates.get(0);
    }

    /** Quotes and shortens a value read from an untrusted token header for use in an error message. */
    private static String describe(String headerValue) {
        if (headerValue == null) {
            return "(none)";
        }
        String value = headerValue.length() > 64 ? headerValue.substring(0, 64) + "..." : headerValue;
        return "'" + value + "'";
    }

    private String fetchJsonWebKeys(String url) throws IOException {
        HttpGet httpGet = new HttpGet(URI.create(url));

        try (CloseableHttpResponse response = httpClient.execute(httpGet)) {
            if (response.getStatusLine().getStatusCode() != 200) {
                throw new IOException("Failed to fetch keys: " + EntityUtils.toString(response.getEntity()));
            }

            HttpEntity entity = response.getEntity();
            return EntityUtils.toString(entity, StandardCharsets.UTF_8);
        }
    }

    /**
     * authenticateWithCode authenticates with a code
     * @param code: The code
     * @param redirectUri: The redirect URI
     * @param options: The AuthenticationOptions
     * @return AuthenticationResponse: The authentication response
     */
    public AuthenticationResponse authenticateWithCode(String code, String redirectUri, AuthenticationOptions options) {
        if (code == null || code.isEmpty() || redirectUri == null || redirectUri.isEmpty()) {
            throw new APIException("code and redirect uri are required");
        }

        Map<String, String> params = new HashMap<>();
        params.put("code", code);
        params.put("redirect_uri", redirectUri);
        params.put("grant_type", AUTHORIZATION_CODE);
        params.put("client_id", Environment.defaultConfig().clientId);
        params.put("client_secret",Environment.defaultConfig().clientSecret);
        if (options.getCodeVerifier() != null && !options.getCodeVerifier().isEmpty()) {
            params.put("code_verifier", options.getCodeVerifier());
        }
        AuthenticationResponse response;
        IdTokenClaims idTokenClaims;

        try {
            response = authenticate(params);
            JwtConsumer jwtConsumer = new JwtConsumerBuilder()
                    .setSkipSignatureVerification()
                    .setSkipDefaultAudienceValidation()
                    .build();

            JwtClaims jwtClaims = jwtConsumer.processToClaims(response.getIdToken());

            idTokenClaims = objectMapper.readValue(jwtClaims.toJson(), IdTokenClaims.class);
        } catch (IOException | InterruptedException | URISyntaxException | InvalidJwtException e) {
            throw new APIException("Failed to authenticate with code: " + e.getMessage());
        }

        AuthenticationResponse authenticationResponse = new AuthenticationResponse();
        authenticationResponse.setAccessToken(response.getAccessToken());
        authenticationResponse.setIdToken(response.getIdToken());
        authenticationResponse.setIdTokenClaims(idTokenClaims);
        return authenticationResponse;
    }



    private AuthenticationResponse authenticate(Map<String, String> requestData) throws IOException, InterruptedException, URISyntaxException {

        Environment environment = Environment.defaultConfig();
        String url = environment.siteName+TOKEN_ENDPOINT;

        String form = requestData.entrySet()
                .stream()
                .map(entry -> {
                    try {
                        return URLEncoder.encode(entry.getKey(), StandardCharsets.UTF_8.name())
                                + "="
                                + URLEncoder.encode(entry.getValue(), StandardCharsets.UTF_8.name());
                    } catch (UnsupportedEncodingException e) {
                        throw new RuntimeException(e); // UTF-8 is always supported
                    }
                })
                .collect(Collectors.joining("&"));

        HttpPost httpPost = new HttpPost(URI.create(url));
        httpPost.setHeader("Content-Type", "application/x-www-form-urlencoded");


        StringEntity entity = new StringEntity(form, StandardCharsets.UTF_8);
        httpPost.setEntity(entity);

        try (CloseableHttpResponse response = httpClient.execute(httpPost)) {
            // Check the response status
            if (response.getStatusLine().getStatusCode() != 200) {
                throw new IOException("Failed to authenticate: " + EntityUtils.toString(response.getEntity()));
            }

            // Parse the response body into AuthenticationResponse
            HttpEntity responseEntity = response.getEntity();
            String responseBody = EntityUtils.toString(responseEntity, StandardCharsets.UTF_8);
            return objectMapper.readValue(responseBody, AuthenticationResponse.class);
        }
    }

    /**
     * getIdpInitiatedLoginClaims gets the claims from an idpInitiatedLoginToken
     * @param idpInitiatedLoginToken: The idpInitiatedLoginToken
     * @return IdpInitiatedLoginClaims: The claims
     */
    public IdpInitiatedLoginClaims getIdpInitiatedLoginClaims(String idpInitiatedLoginToken) throws APIException {
        try {
            boolean isTokenValid = validateAccessToken(idpInitiatedLoginToken);
            if (!isTokenValid) {
                throw new APIException("Invalid idpInitiatedLoginToken");
            }
            JwtConsumer jwtConsumer = new JwtConsumerBuilder()
                    .setSkipSignatureVerification()
                    .setSkipDefaultAudienceValidation()
                    .build();
            JwtClaims jwtClaims = jwtConsumer.processToClaims(idpInitiatedLoginToken);

            return objectMapper.readValue(
                    jwtClaims.toJson(),
                    IdpInitiatedLoginClaims.class);
        } catch (IOException | InvalidJwtException e) {
            throw new APIException("Failed to verify and consume idpInitiatedLoginToken, error: " + e.getMessage());
        }
    }

    /**
     * Refreshes an access token using a refresh token
     * @param refreshToken The refresh token to use
     * @return AuthenticationResponse containing the new access token and refresh token
     * @throws APIException if the refresh token is invalid or expired
     */
    @Override
    public AuthenticationResponse refreshAccessToken(String refreshToken) throws APIException {
        if (refreshToken == null || refreshToken.isEmpty()) {
            throw new APIException("refresh token is required");
        }

        Map<String, String> params = new HashMap<>();
        params.put("refresh_token", refreshToken);
        params.put("grant_type", "refresh_token");
        params.put("client_id", Environment.defaultConfig().clientId);
        params.put("client_secret", Environment.defaultConfig().clientSecret);

        try {
            return authenticate(params);
        } catch (IOException | InterruptedException | URISyntaxException e) {
            throw new APIException("Failed to refresh token: " + e.getMessage());
        }
    }

    /**
     * getLogoutUrl generates a logout URL
     * @param options: The LogoutUrlOptions
     * @return URL: The logout URL
     */
    public URL getLogoutUrl(LogoutUrlOptions options) {
        StringJoiner qs = new StringJoiner("&");

        try {
            if (options.getIdTokenHint() != null && !options.getIdTokenHint().isEmpty()) {
                qs.add("id_token_hint=" + URLEncoder.encode(options.getIdTokenHint(), StandardCharsets.UTF_8.name()));
            }

            if (options.getPostLogoutRedirectUri() != null && !options.getPostLogoutRedirectUri().isEmpty()) {
                qs.add("post_logout_redirect_uri=" + URLEncoder.encode(options.getPostLogoutRedirectUri(), StandardCharsets.UTF_8.name()));
            }

            if (options.getState() != null && !options.getState().isEmpty()) {
                qs.add("state=" + URLEncoder.encode(options.getState(), StandardCharsets.UTF_8.name()));
            }

            String urlString = String.format("%s/%s?%s", Environment.defaultConfig().siteName, LOGOUT_ENDPOINT, qs);
            return new URL(urlString);
        } catch (MalformedURLException | UnsupportedEncodingException e) {
            throw new APIException("Invalid URL: " + e.getMessage());
        }
    }
}
