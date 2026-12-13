/*
 * OAuthRealm.java
 * Copyright (C) 2025 Chris Burdess
 *
 * This file is part of gumdrop, a multipurpose Java server.
 * For more information please visit https://www.nongnu.org/gumdrop/
 *
 * gumdrop is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Lesser General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * gumdrop is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Lesser General Public License for more details.
 *
 * You should have received a copy of the GNU Lesser General Public License
 * along with gumdrop.  If not, see <http://www.gnu.org/licenses/>.
 */

package org.bluezoo.gumdrop.auth.oauth;

import org.bluezoo.gumdrop.http.client.HttpResponseHandler;
import org.bluezoo.gumdrop.auth.Realm;
import org.bluezoo.gumdrop.auth.RealmCallback;
import org.bluezoo.gumdrop.auth.SaslMechanism;
import org.bluezoo.gumdrop.Endpoint;
import org.bluezoo.gumdrop.Gumdrop;
import org.bluezoo.gumdrop.SecurityInfo;
import org.bluezoo.gumdrop.SelectorLoop;
import org.bluezoo.gumdrop.TimerHandle;
import org.bluezoo.gumdrop.http.client.DefaultHttpResponseHandler;
import org.bluezoo.gumdrop.http.HttpClient;
import org.bluezoo.gumdrop.http.client.HttpClientHandler;
import org.bluezoo.gumdrop.http.client.HttpRequest;
import org.bluezoo.gumdrop.http.HttpStatus;
import org.bluezoo.gumdrop.util.Tokens;
import org.bluezoo.json.JSONParser;
import org.bluezoo.json.JSONDefaultHandler;
import org.bluezoo.json.JSONException;
import org.bluezoo.gumdrop.telemetry.EventLogger;
import org.bluezoo.gumdrop.telemetry.TelemetryConfig;

import java.net.URI;
import java.net.URLEncoder;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.text.MessageFormat;
import java.util.Base64;
import java.util.Collections;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.ResourceBundle;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Level;
import java.util.logging.Logger;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * OAuth 2.0 Realm implementation for token-based authentication.
 * 
 * <p>This realm validates OAuth 2.0 access tokens using either local JWT
 * validation (RFC 7519) or the token introspection endpoint (RFC 7662),
 * and maps OAuth scopes to servlet security roles.
 * 
 * <h3>Features</h3>
 * <ul>
 *   <li>Optional local JWT validation with HS256, RS256, and ES256 signatures</li>
 *   <li>Token introspection with OAuth authorization server</li>
 *   <li>Configurable scope-to-role mapping</li>
 *   <li>Optional token caching for performance</li>
 *   <li>Event-driven streaming JSON parsing of introspection responses</li>
 *   <li>Support for multiple OAuth providers</li>
 * </ul>
 *
 * <h3>Configuration Properties</h3>
 * <table border="1" cellpadding="5">
 *   <caption>Required Properties</caption>
 *   <tr><th>Property</th><th>Description</th></tr>
 *   <tr><td>oauth.authorization.server.url</td><td>Base URL of the OAuth server (e.g., https://auth.example.com)</td></tr>
 *   <tr><td>oauth.client.id</td><td>Client ID for token introspection</td></tr>
 *   <tr><td>oauth.client.secret</td><td>Client secret for token introspection</td></tr>
 * </table>
 *
 * <table border="1" cellpadding="5">
 *   <caption>Optional Properties</caption>
 *   <tr><th>Property</th><th>Default</th><th>Description</th></tr>
 *   <tr><td>oauth.token.introspection.endpoint</td><td>/oauth/introspect</td><td>Path to introspection endpoint</td></tr>
 *   <tr><td>oauth.cache.enabled</td><td>false</td><td>Enable token result caching</td></tr>
 *   <tr><td>oauth.cache.ttl</td><td>60</td><td>Cache TTL in seconds</td></tr>
 *   <tr><td>oauth.cache.max.size</td><td>1000</td><td>Maximum cache entries</td></tr>
 *   <tr><td>oauth.http.timeout</td><td>5000</td><td>HTTP timeout in milliseconds</td></tr>
 *   <tr><td>oauth.scope.mapping.{role}</td><td></td><td>Comma-separated scopes for role</td></tr>
 *   <tr><td>oauth.jwt.enabled</td><td>false</td><td>Enable local JWT validation (RFC 7519)</td></tr>
 *   <tr><td>oauth.jwt.secret</td><td></td><td>Shared secret for HS256 validation</td></tr>
 *   <tr><td>oauth.jwt.public.key</td><td></td><td>Base64-encoded PKIX (X.509) public key for RS256/ES256</td></tr>
 *   <tr><td>oauth.jwt.key.algorithm</td><td>RSA</td><td>Key algorithm: RSA or EC</td></tr>
 *   <tr><td>oauth.jwt.issuer</td><td></td><td>Expected issuer (iss) claim</td></tr>
 *   <tr><td>oauth.jwt.audience</td><td></td><td>Expected audience (aud) claim</td></tr>
 *   <tr><td>oauth.jwt.clock.skew</td><td>30</td><td>Clock skew tolerance in seconds</td></tr>
 * </table>
 *
 * <h3>Configuration Example</h3>
 * <pre>{@code
 * oauth.authorization.server.url=https://auth.example.com
 * oauth.client.id=my-client
 * oauth.client.secret=secret123
 * oauth.token.introspection.endpoint=/oauth2/introspect
 * oauth.cache.enabled=true
 * oauth.cache.ttl=300
 * oauth.scope.mapping.admin=admin,superuser
 * oauth.scope.mapping.user=read,write
 * }</pre>
 *
 * <h3>Usage</h3>
 * <pre>{@code
 * Properties config = new Properties();
 * config.load(Files.newBufferedReader(Path.of("oauth.properties")));
 * ImapServer imap = ImapServer.compose()
 *     .listener(new ImapListener().port(993).secure(true).tls(tls))
 *     .realm(new OAuthRealm(config))
 *     ...
 *     .server();
 * }</pre>
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 * @see <a href="https://www.rfc-editor.org/rfc/rfc7519">RFC 7519 - JSON Web Token (JWT)</a>
 * @see <a href="https://www.rfc-editor.org/rfc/rfc7515">RFC 7515 - JSON Web Signature (JWS)</a>
 * @see <a href="https://www.rfc-editor.org/rfc/rfc7518">RFC 7518 - JSON Web Algorithms (JWA)</a>
 * @see <a href="https://www.rfc-editor.org/rfc/rfc7662">RFC 7662 - OAuth 2.0 Token Introspection</a>
 * @see <a href="https://www.rfc-editor.org/rfc/rfc6749">RFC 6749 - OAuth 2.0 Framework</a>
 * @see <a href="https://www.rfc-editor.org/rfc/rfc6750">RFC 6750 - OAuth 2.0 Bearer Token Usage</a>
 */
public class OAuthRealm implements Realm {

    static final ResourceBundle L10N = ResourceBundle.getBundle("org.bluezoo.gumdrop.auth.L10N",
                org.bluezoo.gumdrop.auth.Realm.class.getModule());   
    private static final Logger LOGGER = Logger.getLogger(OAuthRealm.class.getName());

    /** Smallest buffer given to the JSON parser; it must exceed the longest key (4096 bytes). */
    private static final int PARSE_BUFFER_SIZE = 8192;

    private EventLogger events() {
        return (selectorLoop != null ? selectorLoop.getTelemetryConfig() : new TelemetryConfig()).getLogger(OAuthRealm.class, L10N);
    }
    
    /**
     * Supported SASL mechanisms for OAuth realm.
     */
    private static final Set<SaslMechanism> SUPPORTED_MECHANISMS =
        Collections.unmodifiableSet(EnumSet.of(SaslMechanism.OAUTHBEARER));
    
    // Configuration properties
    private final String authorizationServerUrl;
    private final String clientId;
    private final String clientSecret;
    private final String introspectionEndpoint;
    private final Map<String, String[]> roleScopeMapping;
    private final boolean cacheEnabled;
    private final long cacheTtl;
    private final int maxCacheSize;
    private final long httpTimeoutMs;
    
    // Server connection info
    private final String serverHost;
    private final int serverPort;
    private final boolean useHttps;
    private final String basicAuthHeader;
    
    // Optional token cache
    private final Map<String, CachedTokenResult> tokenCache;
    private final ConcurrentHashMap<String, TokenValidationResult> userResultCache;
    
    // RFC 7519 - Local JWT validation
    private final boolean jwtEnabled;
    private final byte[] jwtSecret;        // HS256 shared secret
    private final byte[] jwtPublicKeyBytes; // RS256/ES256 DER-encoded public key
    private final String jwtIssuer;        // expected iss claim (null = don't check)
    private final String jwtAudience;      // expected aud claim (null = don't check)
    private final long jwtClockSkewSeconds;
    
    // SelectorLoop binding
    private final SelectorLoop selectorLoop;
    
    // Stored config for forSelectorLoop
    private final Properties config;

    /**
     * The two steps of the introspection call that touch the network: opening
     * the connection and creating the request on it. Package-private so unit
     * tests can replace them with an in-memory exchange that feeds scripted
     * responses synchronously; production always uses {@link #NETWORK}.
     */
    interface Exchange {
        /**
         * Connects the client and reports progress to the handler.
         *
         * @param client the client for the authorization server
         * @param gumdrop the runtime the connection is made under
         * @param handler the connection lifecycle handler
         */
        void connect(HttpClient client, Gumdrop gumdrop, HttpClientHandler handler);

        /**
         * Creates a POST request on the connected client.
         *
         * @param client the connected client
         * @param path the request path
         * @return the request
         */
        HttpRequest post(HttpClient client, String path, HttpResponseHandler handler);

        /**
         * Starts the timer that fails an introspection the authorization
         * server is too slow to answer. The task runs on the loop.
         *
         * @param loop the realm's loop
         * @param delayMs the delay in milliseconds
         * @param task what to run on timeout
         * @return a handle that cancels the timer
         */
        TimerHandle schedule(final SelectorLoop loop, long delayMs, final Runnable task);
    }

    /** The real exchange: an actual HTTP client connection. */
    private static final Exchange NETWORK = new Exchange() {
        @Override
        public void connect(HttpClient client, Gumdrop gumdrop, HttpClientHandler handler) {
            client.connect(gumdrop, handler);
        }

        @Override
        public HttpRequest post(HttpClient client, String path, HttpResponseHandler handler) {
            return client.post(path, handler);
        }

        @Override
        public TimerHandle schedule(final SelectorLoop loop, long delayMs, final Runnable task) {
            return loop.getGumdrop().scheduleTimer(null, delayMs, new Runnable() {
                @Override
                public void run() {
                    loop.invokeLater(task);
                }
            });
        }
    };

    /** Introspection transport; replaced by unit tests only. */
    Exchange exchange = NETWORK;
    
    /**
     * Creates a new OAuthRealm with the specified configuration.
     *
     * @param config Properties containing OAuth configuration
     */
    public OAuthRealm(Properties config) {
        this(config, null);
    }
    
    /**
     * Creates a new OAuthRealm bound to a specific SelectorLoop.
     *
     * @param config Properties containing OAuth configuration
     * @param loop the SelectorLoop for HTTP client connections
     */
    private OAuthRealm(Properties config, SelectorLoop loop) {
        this.config = config;
        this.selectorLoop = loop;
        // Load basic OAuth configuration
        this.authorizationServerUrl = getRequiredProperty(config, "oauth.authorization.server.url");
        this.clientId = getRequiredProperty(config, "oauth.client.id");
        this.clientSecret = getRequiredProperty(config, "oauth.client.secret");
        this.introspectionEndpoint = config.getProperty("oauth.token.introspection.endpoint", "/oauth/introspect");
        // Parse role-to-scope mappings
        this.roleScopeMapping = parseRoleScopeMapping(config);
        // Load advanced configuration
        this.cacheEnabled = Boolean.parseBoolean(config.getProperty("oauth.cache.enabled", "false"));
        this.cacheTtl = Long.parseLong(config.getProperty("oauth.cache.ttl", "60")) * 1000; // Convert to milliseconds
        this.maxCacheSize = Integer.parseInt(config.getProperty("oauth.cache.max.size", "1000"));
        this.httpTimeoutMs = Long.parseLong(config.getProperty("oauth.http.timeout", "5000"));
        // Parse server URL to extract host, port, and protocol
        URI serverUri = URI.create(authorizationServerUrl);
        this.useHttps = "https".equalsIgnoreCase(serverUri.getScheme());
        this.serverHost = serverUri.getHost();
        int port = serverUri.getPort();
        this.serverPort = port != -1 ? port : (useHttps ? 443 : 80);
        // Pre-compute Basic auth header
        String credentials = clientId + ":" + clientSecret;
        this.basicAuthHeader = "Basic " + Base64.getEncoder().encodeToString(credentials.getBytes(StandardCharsets.UTF_8));
        // Initialize cache if enabled
        this.tokenCache = cacheEnabled ? new ConcurrentHashMap<String, CachedTokenResult>() : null;
        this.userResultCache = new ConcurrentHashMap<String, TokenValidationResult>();
        // RFC 7519 - local JWT validation configuration
        this.jwtEnabled = Boolean.parseBoolean(config.getProperty("oauth.jwt.enabled", "false"));
        String secret = config.getProperty("oauth.jwt.secret");
        this.jwtSecret = (secret != null && !secret.isEmpty())
                ? secret.getBytes(StandardCharsets.UTF_8) : null;
        String pubKeyB64 = config.getProperty("oauth.jwt.public.key");
        this.jwtPublicKeyBytes = (pubKeyB64 != null && !pubKeyB64.isEmpty())
                ? Base64.getDecoder().decode(pubKeyB64) : null;
        this.jwtIssuer = config.getProperty("oauth.jwt.issuer");
        this.jwtAudience = config.getProperty("oauth.jwt.audience");
        this.jwtClockSkewSeconds = Long.parseLong(
                config.getProperty("oauth.jwt.clock.skew", "30"));
        // Optional per-realm log level; do not default to INFO here - that
        // overrides container/logging.properties and floods unit tests that
        // construct many short-lived realms.
        String logLevel = config.getProperty("oauth.log.level");
        if (logLevel != null && !logLevel.isEmpty()) {
            try {
                LOGGER.setLevel(Level.parse(logLevel));
            } catch (IllegalArgumentException e) {
                events().warn("warn.invalid_log_level").attr("log_level", logLevel).emit();
            }
        }
        if (LOGGER.isLoggable(Level.FINE)) {
            String msg = MessageFormat.format(L10N.getString("info.oauth.init"),
                    authorizationServerUrl, serverHost, serverPort, useHttps,
                    cacheEnabled, roleScopeMapping.size());
            LOGGER.fine(msg);
        }
    }
    
    // -----------------------------------------------------------------------------
    // Realm Interface Implementation
    // -----------------------------------------------------------------------------

    @Override
    public Realm forSelectorLoop(SelectorLoop loop) {
        if (loop == null || loop == this.selectorLoop) {
            return this;
        }
        // Create a new realm instance bound to the specified loop
        return new OAuthRealm(config, loop);
    }
    
    @Override
    public Set<SaslMechanism> getSupportedSASLMechanisms() {
        return SUPPORTED_MECHANISMS;
    }

    /**
     * RFC 7662 section 2.1 / RFC 7519 section 7.2 - token validation. A cached result or a
     * locally validated JWT completes at once; otherwise the token is
     * introspected at the authorization server without waiting: the callback
     * is delivered on this realm's loop when the response arrives.
     */
    @Override
    public void validateOAuthToken(final String accessToken,
            final RealmCallback<TokenValidationResult> callback) {
        if (accessToken == null || accessToken.trim().isEmpty()) {
            callback.completed(TokenValidationResult.failure());
            return;
        }
        // Check cache first if enabled
        if (cacheEnabled && tokenCache != null) {
            CachedTokenResult cached = tokenCache.get(accessToken);
            if (cached != null && !cached.isExpired()) {
                LOGGER.fine(L10N.getString("debug.token_result_from_cache"));
                callback.completed(cached.result);
                return;
            }
        }
        // RFC 7519 - try local JWT validation first if enabled
        TokenValidationResult local = null;
        boolean attemptedJWT = jwtEnabled && looksLikeJWT(accessToken);
        if (attemptedJWT) {
            try {
                local = validateJWT(accessToken);
            } catch (Exception e) {
                events().warn("warn.oauth_token_failed").thrown(e).emit();
                callback.completed(TokenValidationResult.failure());
                return;
            }
            // Fail closed: a JWT-shaped token that fails cryptographic
            // validation must not be retried via introspection.  Doing so
            // would allow a token with a bad signature or unsupported
            // algorithm to authenticate through a less-strict trust path.
            if (local == null) {
                callback.completed(TokenValidationResult.failure());
                return;
            }
            cacheValidResult(accessToken, local);
            callback.completed(local);
            return;
        }
        // Only non-JWT tokens are introspected.
        performTokenIntrospection(accessToken,
                new RealmCallback<TokenValidationResult>() {
            @Override
            public void completed(TokenValidationResult result) {
                cacheValidResult(accessToken, result);
                callback.completed(result);
            }

            @Override
            public void failed(Throwable cause) {
                events().warn("warn.oauth_token_failed").thrown(cause).emit();
                callback.failed(cause);
            }
        });
    }

    /** Remembers a valid result for the user and, if enabled, for the token. */
    private void cacheValidResult(String accessToken, TokenValidationResult result) {
        if (!result.valid) {
            return;
        }
        if (result.username != null) {
            userResultCache.put(result.username, result);
        }
        if (cacheEnabled && tokenCache != null) {
            if (tokenCache.size() >= maxCacheSize) {
                cleanupCache();
            }
            tokenCache.put(accessToken, new CachedTokenResult(result, System.currentTimeMillis() + cacheTtl));
        }
    }

    /** RFC 6750 section 2.1 - bearer token validation. */
    @Override
    public void validateBearerToken(String token,
            RealmCallback<TokenValidationResult> callback) {
        // For OAuth realm, Bearer tokens are treated as OAuth access tokens
        validateOAuthToken(token, callback);
    }

    /**
     * Whether a user holds a role is decided by the scopes of the last token
     * validated for them, so the answer is always in memory.
     */
    @Override
    public void isUserInRole(String username, String role,
            RealmCallback<Boolean> callback) {
        callback.completed(Boolean.valueOf(userHasRole(username, role)));
    }

    private boolean userHasRole(String username, String role) {
        String[] requiredScopes = roleScopeMapping.get(role);
        if (requiredScopes == null || requiredScopes.length == 0) {
            String msg = MessageFormat.format(L10N.getString("debug.no_scope_mapping"), role);
            LOGGER.fine(msg);
            return false;
        }
        TokenValidationResult cached = userResultCache.get(username);
        if (cached == null) {
            return false;
        }
        if (cached.expirationTime > 0
                && System.currentTimeMillis() > cached.expirationTime * 1000) {
            userResultCache.remove(username);
            return false;
        }
        return hasRequiredScopes(cached.scopes, requiredScopes);
    }

    /**
     * RFC 6749 section 3.3 - checks if a user has any of the required scopes.
     * 
     * @param userScopes the scopes granted to the user
     * @param requiredScopes the scopes required for access
     * @return true if the user has at least one required scope
     */
    public boolean hasRequiredScopes(String[] userScopes, String[] requiredScopes) {
        if (userScopes == null || requiredScopes == null) {
            return false;
        }
        for (String requiredScope : requiredScopes) {
            for (String userScope : userScopes) {
                if (requiredScope.equals(userScope)) {
                    return true;
                }
            }
        }
        return false;
    }
    
    /**
     * RFC 6749 section 3.3 - checks if a user has a role based on their granted scopes.
     * 
     * @param userScopes the scopes granted to the user
     * @param role the role to check
     * @return true if the user's scopes satisfy the role requirement
     */
    public boolean hasRoleByScopes(String[] userScopes, String role) {
        String[] requiredScopes = roleScopeMapping.get(role);
        return hasRequiredScopes(userScopes, requiredScopes);
    }

    /** The OAuth realm does not support password authentication. */
    @Override
    public void passwordMatch(String username, String password,
            RealmCallback<Boolean> callback) {
        callback.completed(Boolean.FALSE);
    }

    /** The OAuth realm does not support digest authentication. */
    @Override
    public void getDigestHA1(String username, String realmName,
            RealmCallback<String> callback) {
        callback.completed(null);
    }

    // -----------------------------------------------------------------------------
    // RFC 7519 - Local JWT Validation
    // -----------------------------------------------------------------------------
    
    /**
     * RFC 7519 section 7.2 - checks whether a token has the three-part
     * {@code header.payload.signature} structure of a JWT.
     */
    private static boolean looksLikeJWT(String token) {
        int firstDot = token.indexOf('.');
        if (firstDot <= 0) {
            return false;
        }
        int secondDot = token.indexOf('.', firstDot + 1);
        return secondDot > firstDot + 1 && token.indexOf('.', secondDot + 1) < 0;
    }
    
    /**
     * RFC 7519 section 7.2 - validates a JWT locally by verifying its
     * signature and standard claims ({@code exp}, {@code iss},
     * {@code aud}, {@code sub}, {@code scope}).
     *
     * <p>Supported algorithms (RFC 7518):
     * <ul>
     *   <li>HS256 - HMAC-SHA256 with shared secret</li>
     *   <li>RS256 - RSA PKCS#1 v1.5 SHA-256</li>
     *   <li>ES256 - ECDSA P-256 SHA-256</li>
     * </ul>
     *
     * @return a valid {@code TokenValidationResult}, or {@code null}
     *         if the token cannot be validated locally
     */
    TokenValidationResult validateJWT(String token) {
        try {
            String[] parts = token.split("\\.");
            if (parts.length != 3) {
                return null;
            }
            
            Base64.Decoder urlDecoder = Base64.getUrlDecoder();
            String headerJson = new String(urlDecoder.decode(parts[0]), StandardCharsets.UTF_8);
            String payloadJson = new String(urlDecoder.decode(parts[1]), StandardCharsets.UTF_8);
            byte[] signatureBytes = urlDecoder.decode(parts[2]);
            
            // Parse header to determine algorithm
            JwtClaimsHandler headerHandler = new JwtClaimsHandler(null);
            parseJsonString(headerJson, headerHandler);
            String alg = headerHandler.getString("alg");
            if (alg == null) {
                LOGGER.fine(L10N.getString("debug.jwt_no_alg"));
                return null;
            }
            
            // RFC 7515 section 5.2 - verify signature
            byte[] signingInput = (parts[0] + "." + parts[1]).getBytes(StandardCharsets.US_ASCII);
            if (!verifySignature(alg, signingInput, signatureBytes)) {
                LOGGER.fine(L10N.getString("debug.jwt_sig_failed"));
                return null;
            }
            
            // Parse payload claims
            JwtClaimsHandler claimsHandler = new JwtClaimsHandler(jwtAudience);
            parseJsonString(payloadJson, claimsHandler);
            
            // RFC 7519 section 4.1.4 - exp is required; a token with no expiry is rejected.
            long now = System.currentTimeMillis() / 1000;
            Long exp = claimsHandler.getNumber("exp");
            if (exp == null) {
                LOGGER.fine(L10N.getString("debug.jwt_missing_exp"));
                return null;
            }
            if (now > exp + jwtClockSkewSeconds) {
                LOGGER.fine(L10N.getString("debug.jwt_expired"));
                return null;
            }
            
            // RFC 7519 section 4.1.6 - check not-before
            Long nbf = claimsHandler.getNumber("nbf");
            if (nbf != null && now < nbf - jwtClockSkewSeconds) {
                LOGGER.fine(L10N.getString("debug.jwt_not_yet_valid"));
                return null;
            }
            
            // RFC 7519 section 4.1.1 - check issuer
            if (jwtIssuer != null) {
                String iss = claimsHandler.getString("iss");
                if (!jwtIssuer.equals(iss)) {
                    String msg = MessageFormat.format(
                            L10N.getString("debug.jwt_issuer_mismatch"), iss, jwtIssuer);
                    LOGGER.fine(msg);
                    return null;
                }
            }
            
            // RFC 7519 section 4.1.3 - check audience; aud may be a string or a JSON array.
            // The handler matched values on the fly against jwtAudience as they arrived.
            if (jwtAudience != null && !claimsHandler.isAudMatched()) {
                String msg = MessageFormat.format(
                        L10N.getString("debug.jwt_audience_mismatch"),
                        claimsHandler.getString("aud"), jwtAudience);
                LOGGER.fine(msg);
                return null;
            }
            
            // Extract subject and scopes
            String sub = claimsHandler.getString("sub");
            String username = claimsHandler.getString("username");
            if (username == null || username.isEmpty()) {
                username = sub;
            }
            if (username == null || username.isEmpty()) {
                LOGGER.fine(L10N.getString("debug.jwt_no_subject"));
                return null;
            }
            
            String scopeStr = claimsHandler.getString("scope");
            String[] scopes = Tokens.split(scopeStr);
            
            long expiration = (exp != null) ? exp : 0;
            LOGGER.fine(MessageFormat.format(
                    L10N.getString("debug.jwt_valid"), username, alg));
            return TokenValidationResult.success(username, scopes, "JWT", expiration);
            
        } catch (Exception e) {
            LOGGER.log(Level.FINE, L10N.getString("debug.jwt_validation_error"), e);
            return null;
        }
    }
    
    /**
     * RFC 7515 section 5.2 / RFC 7518 section 3 - verifies a JWS signature.
     */
    private boolean verifySignature(String alg, byte[] signingInput,
                                    byte[] signatureBytes) throws Exception {
        switch (alg) {
            case "HS256":
                if (jwtSecret == null) {
                    LOGGER.fine(L10N.getString("debug.jwt_no_secret"));
                    return false;
                }
                Mac mac = Mac.getInstance("HmacSHA256");
                mac.init(new SecretKeySpec(jwtSecret, "HmacSHA256"));
                byte[] expected = mac.doFinal(signingInput);
                return constantTimeEquals(expected, signatureBytes);
                
            case "RS256":
                if (jwtPublicKeyBytes == null) {
                    LOGGER.fine(L10N.getString("debug.jwt_no_pubkey"));
                    return false;
                }
                KeyFactory rsaKf = KeyFactory.getInstance("RSA");
                PublicKey rsaKey =
                        rsaKf.generatePublic(new X509EncodedKeySpec(jwtPublicKeyBytes));
                Signature rsaSig = Signature.getInstance("SHA256withRSA");
                rsaSig.initVerify(rsaKey);
                rsaSig.update(signingInput);
                return rsaSig.verify(signatureBytes);
                
            case "ES256":
                if (jwtPublicKeyBytes == null) {
                    LOGGER.fine(L10N.getString("debug.jwt_no_pubkey"));
                    return false;
                }
                KeyFactory ecKf = KeyFactory.getInstance("EC");
                PublicKey ecKey =
                        ecKf.generatePublic(new X509EncodedKeySpec(jwtPublicKeyBytes));
                Signature ecSig = Signature.getInstance("SHA256withECDSA");
                ecSig.initVerify(ecKey);
                ecSig.update(signingInput);
                return ecSig.verify(signatureBytes);
                
            default:
                LOGGER.fine(MessageFormat.format(
                        L10N.getString("debug.jwt_unsupported_alg"), alg));
                return false;
        }
    }
    
    /**
     * Constant-time byte array comparison to prevent timing attacks
     * during HMAC verification.
     */
    private static boolean constantTimeEquals(byte[] a, byte[] b) {
        if (a.length != b.length) {
            return false;
        }
        int result = 0;
        for (int i = 0; i < a.length; i++) {
            result |= a[i] ^ b[i];
        }
        return result == 0;
    }
    
    /**
     * Parses a JSON string using the streaming parser.
     */
    private static void parseJsonString(String json, JwtClaimsHandler handler)
            throws JSONException {
        JSONParser parser = new JSONParser();
        parser.setContentHandler(handler);
        parser.receive(ByteBuffer.wrap(json.getBytes(StandardCharsets.UTF_8)));
        parser.close();
    }
    
    // -----------------------------------------------------------------------------
    // Token Introspection
    // -----------------------------------------------------------------------------
    
    /**
     * Performs OAuth 2.0 token introspection (RFC 7662) using the Gumdrop HTTP
     * client, without waiting: the callback is called on this realm's loop when
     * the response has been parsed, or with a failure if the authorization
     * server cannot be reached, answers with an error, or is too slow.
     *
     * <p>Uses event-driven streaming JSON parsing - the response body is parsed
     * incrementally as it arrives, without intermediate buffering.
     */
    private void performTokenIntrospection(String accessToken,
            RealmCallback<TokenValidationResult> callback) {
        if (selectorLoop == null) {
            callback.failed(new IllegalStateException(
                    "OAuthRealm.performTokenIntrospection requires a SelectorLoop "
                            + "(bind via forSelectorLoop) to obtain a runtime"));
            return;
        }
        byte[] bodyBytes;
        try {
            // Prepare request body for token introspection
            String requestBody = "token=" + URLEncoder.encode(accessToken, StandardCharsets.UTF_8.name()) +
                               "&token_type_hint=access_token";
            bodyBytes = requestBody.getBytes(StandardCharsets.UTF_8);
        } catch (java.io.UnsupportedEncodingException e) {
            callback.failed(e);
            return;
        }
        new Introspection(bodyBytes, callback).start();
    }

    /** One introspection request; completes its callback exactly once. */
    private final class Introspection {

        private final byte[] bodyBytes;
        private final RealmCallback<TokenValidationResult> callback;
        private final HttpClient client;
        private boolean done;
        private TimerHandle timeoutHandle;

        Introspection(byte[] bodyBytes, RealmCallback<TokenValidationResult> callback) {
            this.bodyBytes = bodyBytes;
            this.callback = callback;
            this.client = new HttpClient(selectorLoop, serverHost, serverPort);
            client.secure(useHttps);
            // Use credentials for automatic authentication
            client.credentials(clientId, clientSecret);
        }

        void start() {
            final SelectorLoop loop = selectorLoop;
            Gumdrop gumdrop = loop.getGumdrop();
            timeoutHandle = exchange.schedule(loop, httpTimeoutMs, new Runnable() {
                @Override
                public void run() {
                    events().warn("err.oauth_timeout").emit();
                    fail(new java.io.IOException(
                            "token introspection timed out"));
                }
            });
            // Create response handler with streaming JSON parsing
            final DefaultHttpResponseHandler responseHandler = new DefaultHttpResponseHandler() {
                private final IntrospectionResponseHandler jsonHandler = new IntrospectionResponseHandler();
                private final JSONParser jsonParser = new JSONParser();
                // bytes the parser could not use yet, in write mode
                private ByteBuffer pending;
                private boolean parserInitialized = false;
                private Exception parseError = null;
                private int statusCode = 0;

                @Override
                public void status(int code) {
                    statusCode = code;
                    if (HttpStatus.fromCode(code).isSuccess()) {
                        initParser();
                    } else {
                        events().warn("err.oauth_token_introspection_error")
                                .attr("status_code", statusCode).emit();
                    }
                }

                private void initParser() {
                    if (!parserInitialized) {
                        jsonParser.setContentHandler(jsonHandler);
                        parserInitialized = true;
                    }
                }

                /**
                 * Passes a body chunk to the parser. The parser leaves a
                 * token that straddles the end of the chunk unconsumed and
                 * expects it back at the head of the next buffer, so the
                 * chunk is appended to those bytes here. The buffer must
                 * be larger than the longest key the parser allows, or it
                 * refuses a small chunk that holds an unfinished token.
                 */
                private void feed(ByteBuffer data) throws JSONException {
                    int needed = pending == null ? data.remaining()
                            : pending.position() + data.remaining();
                    if (pending == null || pending.capacity() < needed) {
                        ByteBuffer larger = ByteBuffer.allocate(
                                Math.max(needed, PARSE_BUFFER_SIZE));
                        if (pending != null) {
                            pending.flip();
                            larger.put(pending);
                        }
                        pending = larger;
                    }
                    pending.put(data);
                    pending.flip();
                    jsonParser.receive(pending);
                    pending.compact();
                }

                @Override
                public void bodyContent(ByteBuffer data) {
                    if (parseError != null) {
                        return;
                    }

                    initParser();

                    try {
                        feed(data);
                    } catch (JSONException e) {
                        events().warn("err.json_parse_streaming").thrown(e).emit();
                        parseError = e;
                    }
                }

                @Override
                public void endMessage() {
                    // Close the JSON parser to finalize parsing
                    try {
                        if (parserInitialized) {
                            jsonParser.close();
                        }
                    } catch (JSONException e) {
                        events().warn("err.json_parse_close").thrown(e).emit();
                        if (parseError == null) {
                            parseError = e;
                        }
                    }

                    if (parseError != null) {
                        fail(parseError);
                    } else if (statusCode != 200) {
                        fail(new java.io.IOException(
                                "token introspection answered " + statusCode));
                    } else {
                        succeed(extractValidationResult(jsonHandler));
                    }
                }

                @Override
                public void failed(Exception ex) {
                    events().warn("err.http_request_failed").thrown(ex).emit();
                    fail(ex);
                }
            };

            // Connect and make request
            exchange.connect(client, gumdrop, new HttpClientHandler() {
                @Override
                public void onConnected(Endpoint endpoint) {
                    LOGGER.fine(L10N.getString("debug.oauth_connected"));

                    // Create and send the POST request
                    final HttpRequest request = exchange.post(client, introspectionEndpoint, responseHandler);
                    request.header("Content-Type", "application/x-www-form-urlencoded");
                    request.header("Accept", "application/json");
                    request.header("Authorization", basicAuthHeader);

                    // Send request with body
                    final ByteBuffer body = ByteBuffer.wrap(bodyBytes);
                    new Runnable() {
                        @Override
                        public void run() {
                            request.bodyContent(body);
                            if (body.hasRemaining()) {
                                request.onWritable(this);
                            } else {
                                request.endMessage();
                            }
                        }
                    }.run();
                }

                @Override
                public void onError(Exception cause) {
                    events().warn("err.connection").thrown(cause).emit();
                    fail(cause);
                }

                @Override
                public void onDisconnected() {
                    LOGGER.fine(L10N.getString("debug.oauth_disconnected"));
                    fail(new java.io.IOException("connection closed before the response"));
                }

                @Override
                public void onSecurityEstablished(SecurityInfo info) {
                    String msg = MessageFormat.format(L10N.getString("debug.oauth_tls_started"), info.getProtocol());
                    LOGGER.fine(msg);
                }
            });
        }

        private void succeed(TokenValidationResult result) {
            if (done) {
                return;
            }
            finish();
            callback.completed(result);
        }

        private void fail(Throwable cause) {
            if (done) {
                return;
            }
            finish();
            callback.failed(cause);
        }

        private void finish() {
            done = true;
            if (timeoutHandle != null) {
                timeoutHandle.cancel();
            }
            client.close();
        }
    }

    /**
     * Extracts the token validation result from the parsed JSON handler.
     * 
     * @param handler the handler containing parsed JSON fields
     * @return the validation result
     */
    private TokenValidationResult extractValidationResult(IntrospectionResponseHandler handler) {
        // Check if token is active
        if (!handler.isActive()) {
            LOGGER.fine(L10N.getString("debug.oauth_token_not_active"));
            return TokenValidationResult.failure();
        }
        // Get username (prefer 'username' field, fallback to 'sub')
        String username = handler.getUsername();
        if (username == null || username.isEmpty()) {
            username = handler.getSubject();
        }
        if (username == null || username.isEmpty()) {
            events().warn("warn.oauth_no_subject").emit();
            return TokenValidationResult.failure();
        }
        // Get scopes and expiration
        String[] scopes = handler.getScopes();
        long exp = handler.getExpiration();
        String msg = MessageFormat.format(L10N.getString("debug.oauth_token_success"), username, String.join(",", scopes), exp);
        LOGGER.fine(msg);
        return TokenValidationResult.success(username, scopes, "OAuth", exp);
    }
    
    // -----------------------------------------------------------------------------
    // Configuration and Caching
    // -----------------------------------------------------------------------------
    
    /**
     * Parses role-to-scope mapping from configuration.
     */
    private Map<String, String[]> parseRoleScopeMapping(Properties config) {
        Map<String, String[]> mapping = new HashMap<String, String[]>();
        String prefix = "oauth.scope.mapping.";
        
        for (String key : config.stringPropertyNames()) {
            if (key.startsWith(prefix)) {
                String role = key.substring(prefix.length());
                String scopesString = config.getProperty(key);
                
                // Count scopes to allocate array
                int scopeCount = 1;
                for (int i = 0; i < scopesString.length(); i++) {
                    if (scopesString.charAt(i) == ',') {
                        scopeCount++;
                    }
                }
                
                // Parse comma-separated scopes
                String[] scopes = new String[scopeCount];
                int scopeIndex = 0;
                int start = 0;
                int length = scopesString.length();
                while (start <= length) {
                    int end = scopesString.indexOf(',', start);
                    if (end < 0) {
                        end = length;
                    }
                    scopes[scopeIndex++] = scopesString.substring(start, end).trim();
                    start = end + 1;
                }
                
                mapping.put(role, scopes);
                if (LOGGER.isLoggable(Level.FINE)) {
                    String msg = MessageFormat.format(
                            L10N.getString("info.oauth_mapped_role"), role,
                            joinStrings(scopes, ", "));
                    LOGGER.fine(msg);
                }
            }
        }
        
        return mapping;
    }
    
    /**
     * Joins an array of strings with a delimiter.
     */
    private static String joinStrings(String[] strings, String delimiter) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < strings.length; i++) {
            if (i > 0) {
                sb.append(delimiter);
            }
            sb.append(strings[i]);
        }
        return sb.toString();
    }
    
    /**
     * Gets a required property from configuration, throwing exception if missing.
     */
    private String getRequiredProperty(Properties config, String key) {
        String value = config.getProperty(key);
        if (value == null || value.trim().isEmpty()) {
            String msg = MessageFormat.format(L10N.getString("err.oauth_required_config"), key);
            throw new IllegalArgumentException(msg);
        }
        return value.trim();
    }
    
    /**
     * Cleans up expired entries from the token cache.
     */
    private void cleanupCache() {
        if (tokenCache == null) {
            return;
        }
        long now = System.currentTimeMillis();
        int removedCount = 0;
        for (Map.Entry<String, CachedTokenResult> entry : tokenCache.entrySet()) {
            if (entry.getValue().isExpired(now)) {
                tokenCache.remove(entry.getKey());
                removedCount++;
            }
        }
        String msg = MessageFormat.format(L10N.getString("debug.oauth_cache_expired"), removedCount);
        LOGGER.fine(msg);
        // If cache is still too large, remove oldest entries
        if (tokenCache.size() >= maxCacheSize) {
            int toRemove = tokenCache.size() - (maxCacheSize / 2);
            int removed = 0;
            for (String key : tokenCache.keySet()) {
                if (removed >= toRemove) {
                    break;
                }
                tokenCache.remove(key);
                removed++;
            }
            msg = MessageFormat.format(L10N.getString("debug.oauth_cache_overflow"), removed);
            LOGGER.fine(msg);
        }
    }
    
    /**
     * Returns configuration information for debugging.
     * 
     * @return a summary of the realm configuration
     */
    public String getConfigurationSummary() {
        return "OAuthRealm{" +
               "server=" + authorizationServerUrl +
               ", client=" + clientId +
               ", endpoint=" + introspectionEndpoint +
               ", cacheEnabled=" + cacheEnabled +
               ", roles=" + roleScopeMapping.keySet() +
               "}";
    }
    
    // -----------------------------------------------------------------------------
    // Inner Classes
    // -----------------------------------------------------------------------------
    
    /**
     * Cached token validation result with expiration.
     */
    private static class CachedTokenResult {
        final TokenValidationResult result;
        final long expirationTime;
        
        CachedTokenResult(TokenValidationResult result, long expirationTime) {
            this.result = result;
            this.expirationTime = expirationTime;
        }
        
        boolean isExpired() {
            return isExpired(System.currentTimeMillis());
        }
        
        boolean isExpired(long currentTime) {
            return currentTime > expirationTime;
        }
    }
    
    /**
     * RFC 7519 section 4 - generic JWT claims handler that stores string and
     * number values by key, used for both the JOSE header and the
     * JWT claims set.
     */
    static class JwtClaimsHandler extends JSONDefaultHandler {

        private final String expectedAudience;
        private String currentKey;
        private boolean inArray;
        private boolean audMatched;
        private final Map<String, String> strings = new HashMap<String, String>();
        private final Map<String, Long> numbers = new HashMap<String, Long>();
        // The audience is matched piece by piece as the string streams in,
        // so an aud claim is never held in memory to be compared.
        private boolean matchingAud;
        private boolean audEqual;
        private int audPos;
        // Content of the string being read, only when its claim is wanted.
        private StringBuilder captured;

        JwtClaimsHandler(String expectedAudience) {
            this.expectedAudience = expectedAudience;
        }

        @Override
        public void key(String key) throws JSONException {
            this.currentKey = key;
        }

        @Override
        public void startArray() throws JSONException {
            inArray = true;
        }

        @Override
        public void endArray() throws JSONException {
            inArray = false;
            currentKey = null;
        }

        @Override
        public void startStringValue() throws JSONException {
            audPos = 0;
            audEqual = true;
            captured = null;
            if (currentKey == null) {
                return;
            }
            if (expectedAudience != null && "aud".equals(currentKey)) {
                matchingAud = true;
            }
            if (!inArray && isReadClaim(currentKey)) {
                captured = new StringBuilder();
            }
        }

        @Override
        public void stringValueContent(CharSequence content) throws JSONException {
            if (matchingAud && audEqual) {
                int n = content.length();
                if (audPos + n > expectedAudience.length()
                        || !expectedAudience.regionMatches(audPos, content.toString(), 0, n)) {
                    audEqual = false;
                } else {
                    audPos += n;
                }
            }
            if (captured != null) {
                captured.append(content);
            }
        }

        @Override
        public void endStringValue() throws JSONException {
            if (matchingAud) {
                if (audEqual && audPos == expectedAudience.length()) {
                    audMatched = true;
                }
                matchingAud = false;
            }
            if (captured != null) {
                strings.put(currentKey, captured.toString());
                captured = null;
            }
        }

        /** The claims validateJwt reads as strings; others are not buffered. */
        private static boolean isReadClaim(String key) {
            return "alg".equals(key) || "iss".equals(key) || "aud".equals(key)
                    || "sub".equals(key) || "username".equals(key)
                    || "scope".equals(key);
        }

        @Override
        public void numberValue(Number number) throws JSONException {
            if (currentKey != null && !inArray) {
                numbers.put(currentKey, number.longValue());
                strings.put(currentKey, number.toString());
            }
        }

        @Override
        public void booleanValue(boolean value) throws JSONException {
            if (currentKey != null && !inArray) {
                strings.put(currentKey, Boolean.toString(value));
            }
        }

        @Override
        public void endObject() throws JSONException {
            this.currentKey = null;
        }

        String getString(String key) {
            return strings.get(key);
        }

        Long getNumber(String key) {
            return numbers.get(key);
        }

        boolean isAudMatched() {
            return audMatched;
        }
    }
    
    /**
     * RFC 7662 section 2.2 - event-driven JSON content handler for OAuth token
     * introspection responses, extracting the relevant fields:
     * <ul>
     *   <li>active: boolean indicating if the token is valid</li>
     *   <li>username: the authenticated user's name</li>
     *   <li>sub: the subject identifier (fallback for username)</li>
     *   <li>scope: space-separated list of granted scopes</li>
     *   <li>exp: token expiration timestamp (Unix epoch)</li>
     * </ul>
     */
    private static class IntrospectionResponseHandler extends JSONDefaultHandler {
        
        // Current parsing context
        private String currentKey;
        // Nesting depth: only members of the top-level object (depth 1)
        // are the RFC 7662 section 2.2 response fields; same-named members
        // of nested objects or arrays must not override them.
        private int depth;
        // Content of the string being read, only for the fields we keep;
        // every other string is skipped without being held.
        private StringBuilder captured;
        
        // Extracted token information
        private boolean active = false;
        private String username;
        private String subject;
        private String scopeString;
        private long expiration = 0;
        
        @Override
        public void key(String key) throws JSONException {
            this.currentKey = key;
        }
        
        @Override
        public void startObject() throws JSONException {
            depth++;
        }

        @Override
        public void startArray() throws JSONException {
            depth++;
        }

        @Override
        public void endArray() throws JSONException {
            depth--;
            this.currentKey = null;
        }

        @Override
        public void booleanValue(boolean value) throws JSONException {
            if (depth == 1 && "active".equals(currentKey)) {
                this.active = value;
            }
        }
        
        @Override
        public void startStringValue() throws JSONException {
            captured = null;
            if (currentKey == null || depth != 1) {
                return;
            }
            if ("username".equals(currentKey) || "sub".equals(currentKey)
                    || "scope".equals(currentKey)) {
                captured = new StringBuilder();
            }
        }

        @Override
        public void stringValueContent(CharSequence content) throws JSONException {
            if (captured != null) {
                captured.append(content);
            }
        }

        @Override
        public void endStringValue() throws JSONException {
            if (captured == null) {
                return;
            }
            String value = captured.toString();
            captured = null;
            if ("username".equals(currentKey)) {
                this.username = value;
            } else if ("sub".equals(currentKey)) {
                this.subject = value;
            } else if ("scope".equals(currentKey)) {
                this.scopeString = value;
            }
        }
        
        @Override
        public void numberValue(Number number) throws JSONException {
            if (depth == 1 && "exp".equals(currentKey)) {
                this.expiration = number.longValue();
            }
        }
        
        @Override
        public void endObject() throws JSONException {
            // Reset key context when exiting an object
            depth--;
            this.currentKey = null;
        }
        
        // Accessor methods for extracted data
        
        boolean isActive() {
            return active;
        }
        
        String getUsername() {
            return username;
        }
        
        String getSubject() {
            return subject;
        }
        
        String[] getScopes() {
            if (scopeString == null || scopeString.trim().isEmpty()) {
                return new String[0];
            }
            String trimmed = scopeString.trim();
            
            // Count whitespace-separated tokens
            int tokenCount = 0;
            boolean inToken = false;
            for (int i = 0; i < trimmed.length(); i++) {
                char c = trimmed.charAt(i);
                if (Character.isWhitespace(c)) {
                    inToken = false;
                } else if (!inToken) {
                    tokenCount++;
                    inToken = true;
                }
            }
            
            if (tokenCount == 0) {
                return new String[0];
            }
            
            // Parse tokens
            String[] scopes = new String[tokenCount];
            int tokenIndex = 0;
            int start = 0;
            int length = trimmed.length();
            
            // Skip leading whitespace
            while (start < length && Character.isWhitespace(trimmed.charAt(start))) {
                start++;
            }
            
            while (start < length && tokenIndex < tokenCount) {
                // Find end of token
                int end = start;
                while (end < length && !Character.isWhitespace(trimmed.charAt(end))) {
                    end++;
                }
                scopes[tokenIndex++] = trimmed.substring(start, end);
                
                // Skip whitespace to next token
                start = end;
                while (start < length && Character.isWhitespace(trimmed.charAt(start))) {
                    start++;
                }
            }
            
            return scopes;
        }
        
        long getExpiration() {
            return expiration;
        }
        
        @Override
        public String toString() {
            return "IntrospectionResponse{" +
                   "active=" + active +
                   ", username='" + username + '\'' +
                   ", subject='" + subject + '\'' +
                   ", scopes='" + scopeString + '\'' +
                   ", expiration=" + expiration +
                   '}';
        }
    }

}
