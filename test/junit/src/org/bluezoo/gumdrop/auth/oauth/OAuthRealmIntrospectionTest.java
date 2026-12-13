/*
 * OAuthRealmIntrospectionTest.java
 * Copyright (C) 2025, 2026 Chris Burdess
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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.cert.Certificate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;

import org.bluezoo.gumdrop.Gumdrop;
import org.bluezoo.gumdrop.SelectorLoop;
import org.bluezoo.gumdrop.TimerHandle;
import org.bluezoo.gumdrop.SecurityInfo;
import org.bluezoo.gumdrop.auth.CapturedCallback;
import org.bluezoo.gumdrop.auth.Realm;
import org.bluezoo.gumdrop.auth.RealmCalls;
import org.bluezoo.gumdrop.http.HttpClient;
import org.bluezoo.gumdrop.http.HttpStatus;
import org.bluezoo.gumdrop.http.client.HttpClientHandler;
import org.bluezoo.gumdrop.http.client.HttpRequest;
import org.bluezoo.gumdrop.http.client.HttpResponseHandler;
import org.bluezoo.gumdrop.testsupport.BinaryRecordingEndpoint;
import org.bluezoo.gumdrop.testsupport.InlineSelectorLoop;
import org.junit.Test;

/**
 * Token introspection (RFC 7662) in {@link OAuthRealm} against a mock
 * authorization server. The realm's exchange seam is replaced by an
 * in-memory one that plays the HTTP response synchronously (status, body
 * chunks, failure or silence), so every outcome of the streaming
 * introspection handler is reached with no socket, loop or timing. The
 * real loopback exchange stays in the integration test.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
@SuppressWarnings("removal") // uses value classes that are deprecated for removal
public class OAuthRealmIntrospectionTest {

    /** Mock request that records what the realm sent and then replies. */
    private static final class MockRequest implements HttpRequest {
        final ScriptedExchange owner;
        final Map<String, String> headers = new HashMap<String, String>();
        final StringBuilder body = new StringBuilder();
        HttpResponseHandler handler;

        MockRequest(ScriptedExchange owner) {
            this.owner = owner;
        }

        @Override
        public void header(String name, ByteBuffer rawValue) {
            String value = java.nio.charset.StandardCharsets.ISO_8859_1.decode(rawValue.duplicate()).toString();
            headers.put(name, value);
        }

        @Override
        public void priority(int weight) {
        }

        @Override
        public void dependency(HttpRequest parent) {
        }

        @Override
        public void exclusive(boolean exclusive) {
        }

        @Override public void longHeader(String name, long value) { header(name, Long.toString(value)); }
        @Override public void dateHeader(String name, java.time.Instant value) { header(name, value.toString()); }
        @Override public void contentType(org.bluezoo.gumdrop.mime.ContentType contentType) { header("Content-Type", contentType.toHeaderValue()); }
        @Override public void contentDisposition(org.bluezoo.gumdrop.mime.ContentDisposition contentDisposition) { header("Content-Disposition", contentDisposition.toHeaderValue()); }
        @Override public void endHeaders() { }

        @Override
        public void bodyContent(ByteBuffer data) {
            int n = data.remaining();
            byte[] b = new byte[n];
            data.get(b);
            body.append(new String(b, StandardCharsets.UTF_8));
        }

        @Override
        public void pauseResponseBody() {
        }
        
        @Override
        public void resumeResponseBody() {
        }

        @Override public void onWritable(Runnable callback) { }

        @Override
        public void endMessage() {
            owner.reply(handler);
        }

        @Override
        public void cancel() {
        }
    }

    /** Exchange that answers each call from a script. */
    private static final class ScriptedExchange implements OAuthRealm.Exchange {
        final List<MockRequest> requests = new ArrayList<MockRequest>();
        final List<String> paths = new ArrayList<String>();
        final List<String> events = new ArrayList<String>();
        final BinaryRecordingEndpoint endpoint = new BinaryRecordingEndpoint();
        int status = 200;
        List<String> chunks = new ArrayList<String>();
        List<byte[]> rawChunks;
        Exception connectError;
        Exception requestFailure;
        boolean silent;
        Runnable timeoutTask;
        boolean timeoutCancelled;
        boolean tls;

        /** Replies with the body cut at the given byte offsets, wherever they fall. */
        void respondCutAt(int code, String body, int... cuts) {
            status = code;
            rawChunks = new ArrayList<byte[]>();
            byte[] all = body.getBytes(StandardCharsets.UTF_8);
            int from = 0;
            for (int i = 0; i <= cuts.length; i++) {
                int to = i < cuts.length ? cuts[i] : all.length;
                rawChunks.add(java.util.Arrays.copyOfRange(all, from, to));
                from = to;
            }
        }

        void respond(int code, String... parts) {
            status = code;
            chunks = new ArrayList<String>();
            for (int i = 0; i < parts.length; i++) {
                chunks.add(parts[i]);
            }
        }

        @Override
        public void connect(HttpClient client, Gumdrop gumdrop,
                HttpClientHandler handler) {
            events.add("connect");
            if (connectError != null) {
                handler.onError(connectError);
                return;
            }
            if (tls) {
                handler.onSecurityEstablished(new SecurityInfo() {
                    @Override
                    public String getProtocol() {
                        return "TLSv1.3";
                    }

                    @Override
                    public String getCipherSuite() {
                        return "TLS_AES_128_GCM_SHA256";
                    }

                    @Override
                    public int getKeySize() {
                        return 128;
                    }

                    @Override
                    public Certificate[] getPeerCertificates() {
                        return null;
                    }

                    @Override
                    public Certificate[] getLocalCertificates() {
                        return null;
                    }

                    @Override
                    public String getApplicationProtocol() {
                        return null;
                    }

                    @Override
                    public long getHandshakeDurationMs() {
                        return 0L;
                    }

                    @Override
                    public boolean isSessionResumed() {
                        return false;
                    }
                });
            }
            handler.onConnected(endpoint);
            if (!silent) {
                handler.onDisconnected();
            }
        }

        @Override
        public TimerHandle schedule(SelectorLoop loop, long delayMs, Runnable task) {
            timeoutTask = task;
            return new TimerHandle() {
                @Override
                public void cancel() {
                    timeoutCancelled = true;
                }

                @Override
                public boolean isCancelled() {
                    return timeoutCancelled;
                }
            };
        }

        @Override
        public HttpRequest post(HttpClient client, String path, HttpResponseHandler responseHandler) {
            paths.add(path);
            MockRequest r = new MockRequest(this);
            r.handler = responseHandler;
            requests.add(r);
            return r;
        }

        void reply(HttpResponseHandler h) {
            if (silent) {
                return;
            }
            if (requestFailure != null) {
                h.failed(requestFailure);
                return;
            }
            HttpStatus st = HttpStatus.OK;
            if (status == 401) {
                st = HttpStatus.UNAUTHORIZED;
            } else if (status == 500) {
                st = HttpStatus.INTERNAL_SERVER_ERROR;
            }
            h.status(st.code);
            h.endHeaders();
            if (rawChunks != null) {
                for (int i = 0; i < rawChunks.size(); i++) {
                    h.bodyContent(ByteBuffer.wrap(rawChunks.get(i)));
                }
            }
            for (int i = 0; rawChunks == null && i < chunks.size(); i++) {
                byte[] b = chunks.get(i).getBytes(StandardCharsets.UTF_8);
                h.bodyContent(ByteBuffer.wrap(b));
            }
            h.endMessage();
        }
    }

    private static Properties config(String url, boolean cache) {
        Properties config = new Properties();
        config.setProperty("oauth.authorization.server.url", url);
        config.setProperty("oauth.client.id", "cid");
        config.setProperty("oauth.client.secret", "sec");
        // the timer is the scripted exchange's: tests fire it by hand
        config.setProperty("oauth.http.timeout", "30");
        config.setProperty("oauth.cache.enabled", Boolean.toString(cache));
        config.setProperty("oauth.scope.mapping.reader", "read");
        return config;
    }

    private static OAuthRealm realm(Properties config, ScriptedExchange exchange) {
        OAuthRealm unbound = new OAuthRealm(config);
        Realm bound = unbound.forSelectorLoop(new InlineSelectorLoop());
        OAuthRealm realm = (OAuthRealm) bound;
        realm.exchange = exchange;
        return realm;
    }

    private static OAuthRealm realm(boolean cache, ScriptedExchange exchange) {
        return realm(config("http://auth.test:8080", cache), exchange);
    }

    @Test
    public void activeTokenYieldsUserScopesAndExpiry() {
        ScriptedExchange ex = new ScriptedExchange();
        ex.respond(200, "{\"active\":true,\"username\":\"alice\",\"scope\":\"  read   write \","
                + "\"exp\":4102444800,\"client_id\":\"x\",\"nested\":{\"exp\":1}}");
        OAuthRealm realm = realm(false, ex);
        Realm.TokenValidationResult r = RealmCalls.validateOAuthToken(realm, "tok+en");
        assertNotNull(r);
        assertTrue(r.valid);
        assertEquals("alice", r.username);
        assertEquals(2, r.scopes.length);
        assertEquals("read", r.scopes[0]);
        assertEquals("write", r.scopes[1]);
        assertEquals(4102444800L, r.expirationTime);
        assertTrue(RealmCalls.isUserInRole(realm, "alice", "reader"));
        assertFalse(RealmCalls.isUserInRole(realm, "alice", "unmapped"));
        assertEquals(1, ex.requests.size());
        assertEquals("/oauth/introspect", ex.paths.get(0));
        MockRequest req = ex.requests.get(0);
        assertEquals("token=tok%2Ben&token_type_hint=access_token", req.body.toString());
        assertEquals("application/x-www-form-urlencoded", req.headers.get("Content-Type"));
        assertEquals("application/json", req.headers.get("Accept"));
        assertTrue(req.headers.get("Authorization").startsWith("Basic "));
    }

    @Test
    public void bodyArrivingInSmallChunksIsParsedIncrementally() {
        ScriptedExchange ex = new ScriptedExchange();
        ex.respond(200, "{\"act", "ive\":tr", "ue,\"user", "name\":\"car", "ol\"}");
        OAuthRealm realm = realm(false, ex);
        Realm.TokenValidationResult r = RealmCalls.validateOAuthToken(realm, "t");
        assertTrue(r.valid);
        assertEquals("carol", r.username);
    }

    @Test
    public void multiByteCharacterSplitBetweenChunksIsKept() {
        String body = "{\"active\":true,\"username\":\"j\u00e9r\u00f4me\",\"scope\":\"a b\"}";
        int accent = body.getBytes(StandardCharsets.UTF_8).length;
        // cut every byte so each multi-byte character is split too
        int[] cuts = new int[accent - 1];
        for (int i = 0; i < cuts.length; i++) {
            cuts[i] = i + 1;
        }
        ScriptedExchange ex = new ScriptedExchange();
        ex.respondCutAt(200, body, cuts);
        OAuthRealm realm = realm(false, ex);
        Realm.TokenValidationResult r = RealmCalls.validateOAuthToken(realm, "t");
        assertTrue(r.valid);
        assertEquals("j\u00e9r\u00f4me", r.username);
    }

    @Test
    public void customIntrospectionEndpointIsUsed() {
        Properties config = config("http://auth.test", false);
        config.setProperty("oauth.token.introspection.endpoint", "/custom/check");
        ScriptedExchange ex = new ScriptedExchange();
        ex.respond(200, "{\"active\":true,\"username\":\"u\"}");
        OAuthRealm realm = realm(config, ex);
        assertTrue(RealmCalls.validateBearerToken(realm, "t").valid);
        assertEquals("/custom/check", ex.paths.get(0));
    }

    @Test
    public void subjectIsUsedWhenUsernameMissing() {
        ScriptedExchange ex = new ScriptedExchange();
        ex.respond(200, "{\"active\":true,\"sub\":\"subject-1\",\"scope\":\"\"}");
        Realm.TokenValidationResult r = RealmCalls.validateOAuthToken(realm(false, ex), "t");
        assertTrue(r.valid);
        assertEquals("subject-1", r.username);
        assertEquals(0, r.scopes.length);
    }

    @Test
    public void activeTokenWithoutAnyIdentityIsRejected() {
        ScriptedExchange ex = new ScriptedExchange();
        ex.respond(200, "{\"active\":true,\"username\":\"\"}");
        assertFalse(RealmCalls.validateOAuthToken(realm(false, ex), "t").valid);
    }

    @Test
    public void nestedMembersCannotOverrideTopLevelFields() {
        ScriptedExchange ex = new ScriptedExchange();
        OAuthRealm realm = realm(false, ex);
        ex.respond(200, "{\"active\":false,\"ext\":{\"active\":true,\"username\":\"mallory\"},"
                + "\"list\":[{\"active\":true}]}");
        assertFalse(RealmCalls.validateOAuthToken(realm, "t").valid);
        ex.respond(200, "{\"active\":true,\"username\":\"alice\",\"ext\":{\"username\":\"mallory\","
                + "\"scope\":\"admin\"},\"scope\":\"read\"}");
        Realm.TokenValidationResult r = RealmCalls.validateOAuthToken(realm, "t2");
        assertTrue(r.valid);
        assertEquals("alice", r.username);
        assertEquals(1, r.scopes.length);
        assertEquals("read", r.scopes[0]);
    }

    @Test
    public void inactiveTokenIsRejected() {
        ScriptedExchange ex = new ScriptedExchange();
        ex.respond(200, "{\"active\":false}");
        assertFalse(RealmCalls.validateOAuthToken(realm(false, ex), "t").valid);
    }

    @Test
    public void errorStatusIsRejectedEvenWithActiveBody() {
        ScriptedExchange ex = new ScriptedExchange();
        ex.respond(401, "{\"active\":true,\"username\":\"mallory\"}");
        assertFalse(RealmCalls.validateOAuthToken(realm(false, ex), "t").valid);
        ex.respond(500, "");
        assertFalse(RealmCalls.validateOAuthToken(realm(false, ex), "t").valid);
    }

    @Test
    public void malformedJsonIsRejected() {
        ScriptedExchange ex = new ScriptedExchange();
        ex.respond(200, "{\"active\": tru");
        assertFalse(RealmCalls.validateOAuthToken(realm(false, ex), "t").valid);
    }

    @Test
    public void garbageAfterParseErrorIsIgnored() {
        ScriptedExchange ex = new ScriptedExchange();
        ex.respond(200, "{]", "more", "{\"active\":true,\"username\":\"x\"}");
        assertFalse(RealmCalls.validateOAuthToken(realm(false, ex), "t").valid);
    }

    @Test
    public void emptyBodyOnSuccessIsRejected() {
        ScriptedExchange ex = new ScriptedExchange();
        ex.respond(200);
        assertFalse(RealmCalls.validateOAuthToken(realm(false, ex), "t").valid);
    }

    @Test
    public void connectionErrorIsRejected() {
        ScriptedExchange ex = new ScriptedExchange();
        ex.connectError = new IOException("refused");
        OAuthRealm realm = realm(false, ex);
        assertFalse(RealmCalls.validateOAuthToken(realm, "t").valid);
        assertTrue(ex.requests.isEmpty());
    }

    @Test
    public void requestFailureIsRejected() {
        ScriptedExchange ex = new ScriptedExchange();
        ex.requestFailure = new IOException("reset");
        assertFalse(RealmCalls.validateOAuthToken(realm(false, ex), "t").valid);
    }

    @Test
    public void silentServerTimesOutAndIsRejected() {
        ScriptedExchange ex = new ScriptedExchange();
        ex.silent = true;
        OAuthRealm realm = realm(false, ex);
        CapturedCallback<Realm.TokenValidationResult> cb =
                new CapturedCallback<Realm.TokenValidationResult>();
        realm.validateOAuthToken("t", cb);
        assertFalse("must wait for the server", cb.isDone());
        ex.timeoutTask.run();
        assertTrue(cb.isDone());
        assertNotNull(cb.failure());
        assertEquals(1, ex.requests.size());
    }

    @Test
    public void secureServerReportsTlsHandshakeToTheHandler() {
        ScriptedExchange ex = new ScriptedExchange();
        ex.tls = true;
        ex.respond(200, "{\"active\":true,\"username\":\"tls-user\"}");
        OAuthRealm realm = realm(config("https://auth.test", false), ex);
        assertTrue(RealmCalls.validateOAuthToken(realm, "t").valid);
        assertEquals(1, ex.requests.size());
    }

    @Test
    public void cachedResultAvoidsSecondRequest() {
        ScriptedExchange ex = new ScriptedExchange();
        ex.respond(200, "{\"active\":true,\"username\":\"bob\",\"scope\":\"read\"}");
        OAuthRealm realm = realm(true, ex);
        Realm.TokenValidationResult first = RealmCalls.validateOAuthToken(realm, "same");
        Realm.TokenValidationResult second = RealmCalls.validateOAuthToken(realm, "same");
        assertTrue(first.valid);
        assertSame(first, second);
        assertEquals(1, ex.requests.size());
    }

    @Test
    public void failedValidationIsNotCached() {
        ScriptedExchange ex = new ScriptedExchange();
        ex.respond(200, "{\"active\":false}");
        OAuthRealm realm = realm(true, ex);
        assertFalse(RealmCalls.validateOAuthToken(realm, "same").valid);
        ex.respond(200, "{\"active\":true,\"username\":\"late\"}");
        assertTrue(RealmCalls.validateOAuthToken(realm, "same").valid);
        assertEquals(2, ex.requests.size());
    }

    @Test
    public void fullCacheEvictsToMakeRoom() {
        Properties config = config("http://auth.test", true);
        config.setProperty("oauth.cache.max.size", "2");
        config.setProperty("oauth.cache.ttl", "3600");
        ScriptedExchange ex = new ScriptedExchange();
        ex.respond(200, "{\"active\":true,\"username\":\"u\"}");
        OAuthRealm realm = realm(config, ex);
        for (int i = 0; i < 6; i++) {
            assertTrue(RealmCalls.validateOAuthToken(realm, "token-" + i).valid);
        }
        assertEquals(6, ex.requests.size());
    }

    @Test
    public void blankTokenNeverContactsServer() {
        ScriptedExchange ex = new ScriptedExchange();
        OAuthRealm realm = realm(false, ex);
        assertFalse(RealmCalls.validateOAuthToken(realm, null).valid);
        assertFalse(RealmCalls.validateOAuthToken(realm, "   ").valid);
        assertFalse(RealmCalls.validateBearerToken(realm, "").valid);
        assertTrue(ex.events.isEmpty());
    }

    @Test
    public void rebindingToTheSameLoopKeepsTheRealm() {
        OAuthRealm realm = new OAuthRealm(config("http://auth.test", false));
        InlineSelectorLoop loop = new InlineSelectorLoop();
        Realm bound = realm.forSelectorLoop(loop);
        assertNotSame(realm, bound);
        assertSame(bound, bound.forSelectorLoop(loop));
        assertSame(realm, realm.forSelectorLoop(null));
    }

    @Test
    public void unboundRealmCannotIntrospect() {
        ScriptedExchange ex = new ScriptedExchange();
        OAuthRealm unbound = new OAuthRealm(config("http://auth.test", false));
        unbound.exchange = ex;
        assertFalse(RealmCalls.validateOAuthToken(unbound, "t").valid);
        assertTrue(ex.events.isEmpty());
    }
}
