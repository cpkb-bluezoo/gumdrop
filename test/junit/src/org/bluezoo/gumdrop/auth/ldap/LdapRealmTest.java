/*
 * LdapRealmTest.java
 * Copyright (C) 2026 Chris Burdess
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

package org.bluezoo.gumdrop.auth.ldap;

import org.bluezoo.gumdrop.tls.KeystoreFormat;
import org.bluezoo.gumdrop.tls.TlsConfig;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.IOException;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.InvalidKeyException;
import java.security.NoSuchAlgorithmException;
import java.security.NoSuchProviderException;
import java.security.Principal;
import java.security.PublicKey;
import java.security.SignatureException;
import java.security.cert.CertificateEncodingException;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import javax.security.auth.x500.X500Principal;

import org.bluezoo.gumdrop.auth.CapturedCallback;
import org.bluezoo.gumdrop.auth.Realm;
import org.bluezoo.gumdrop.auth.SaslClientMechanism;
import org.bluezoo.gumdrop.auth.SaslMechanism;
import org.bluezoo.gumdrop.TimerHandle;
import org.bluezoo.gumdrop.ldap.client.AddResultHandler;
import org.bluezoo.gumdrop.ldap.client.BindResultHandler;
import org.bluezoo.gumdrop.ldap.client.CompareResultHandler;
import org.bluezoo.gumdrop.ldap.client.Control;
import org.bluezoo.gumdrop.ldap.client.DeleteResultHandler;
import org.bluezoo.gumdrop.ldap.client.ExtendedResultHandler;
import org.bluezoo.gumdrop.ldap.client.LdapConnected;
import org.bluezoo.gumdrop.ldap.client.LdapPostTLS;
import org.bluezoo.gumdrop.ldap.client.LdapConnectionReady;
import org.bluezoo.gumdrop.ldap.client.LdapResult;
import org.bluezoo.gumdrop.ldap.client.LdapResultCode;
import org.bluezoo.gumdrop.ldap.client.LdapSession;
import org.bluezoo.gumdrop.ldap.client.Modification;
import org.bluezoo.gumdrop.ldap.client.ModifyDNResultHandler;
import org.bluezoo.gumdrop.ldap.client.ModifyResultHandler;
import org.bluezoo.gumdrop.ldap.client.SearchRequest;
import org.bluezoo.gumdrop.ldap.client.SearchResultEntry;
import org.bluezoo.gumdrop.ldap.client.SearchResultHandler;
import org.bluezoo.gumdrop.ldap.client.StartTLSResultHandler;
import org.junit.Before;
import org.junit.Test;

/**
 * Tests {@link LdapRealm} against an in-memory scripted LDAP server that
 * is plugged in through the realm's test seam, so authentication, role
 * lookup and certificate lookup logic run without any network I/O.
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public class LdapRealmTest {

    private static final LdapResult OK =
            new LdapResult(LdapResultCode.SUCCESS, "", "", null);
    private static final LdapResult DENIED = new LdapResult(
            LdapResultCode.INVALID_CREDENTIALS, "", "denied", null);

    /** What the mock server does and what it saw. */
    private static final class Script {
        LdapResult searchResult = OK;
        boolean connectError;
        boolean neverReady;
        Runnable timeoutTask;
        boolean timeoutCancelled;
        boolean serviceBindOk = true;
        boolean startTlsOk = true;
        int startTlsCalls;
        final Map<String, String> passwords = new HashMap<String, String>();
        final List<SearchResultEntry> results =
                new ArrayList<SearchResultEntry>();
        final List<String> binds = new ArrayList<String>();
        final List<SearchRequest> searches = new ArrayList<SearchRequest>();
        int unbinds;
        int connects;
    }

    private static final class MockSession implements LdapSession {
        private final Script script;

        MockSession(Script script) {
            this.script = script;
        }

        @Override
        public void search(SearchRequest request, SearchResultHandler cb) {
            script.searches.add(request);
            for (SearchResultEntry e : script.results) {
                cb.handleEntry(e);
            }
            cb.handleDone(script.searchResult, this);
        }

        @Override public void modify(String dn, List<Modification> m,
                ModifyResultHandler cb) { }
        @Override public void add(String dn,
                Map<String, List<byte[]>> attrs, AddResultHandler cb) { }
        @Override public void delete(String dn, DeleteResultHandler cb) { }
        @Override public void compare(String dn, String attribute,
                byte[] value, CompareResultHandler cb) { }
        @Override public void modifyDN(String dn, String newRDN,
                boolean deleteOldRDN, ModifyDNResultHandler cb) { }
        @Override public void modifyDN(String dn, String newRDN,
                boolean deleteOldRDN, String newSuperior,
                ModifyDNResultHandler cb) { }
        @Override public void extended(String oid, byte[] value,
                ExtendedResultHandler cb) { }
        @Override public void rebind(String dn, String password,
                BindResultHandler cb) {
            script.binds.add("simple:" + dn + ":" + password);
            if (password.equals(script.passwords.get(dn))) {
                cb.handleBindSuccess(this);
            } else {
                cb.handleBindFailure(DENIED, new MockConnection(script));
            }
        }
        @Override public void rebindSASL(SaslClientMechanism c,
                BindResultHandler cb) {
            script.binds.add("sasl");
            cb.handleBindSuccess(this);
        }
        @Override public void abandon(int messageId) { }
        @Override public void setRequestControls(List<Control> controls) { }
        @Override public void unbind() {
            script.unbinds++;
        }
    }

    private static final class MockConnection implements LdapConnected {
        private final Script script;

        MockConnection(Script script) {
            this.script = script;
        }

        @Override
        public void bind(String dn, String password, BindResultHandler cb) {
            script.binds.add("simple:" + dn + ":" + password);
            boolean ok;
            if (script.passwords.containsKey(dn)) {
                ok = script.passwords.get(dn).equals(password);
            } else {
                ok = script.serviceBindOk;
            }
            finishBind(ok, cb);
        }

        @Override
        public void bindAnonymous(BindResultHandler cb) {
            script.binds.add("anonymous");
            finishBind(script.serviceBindOk, cb);
        }

        @Override
        public void bindSASL(SaslClientMechanism mechanism,
                BindResultHandler cb) {
            script.binds.add("sasl");
            finishBind(true, cb);
        }

        private void finishBind(boolean ok, BindResultHandler cb) {
            if (ok) {
                cb.handleBindSuccess(new MockSession(script));
            } else {
                cb.handleBindFailure(DENIED, this);
            }
        }

        @Override
        public void startTLS(StartTLSResultHandler cb) {
            script.startTlsCalls++;
            script.binds.add("starttls");
            if (script.startTlsOk) {
                cb.handleTLSEstablished(new MockPostTls());
            } else {
                cb.handleStartTLSFailure(DENIED, this);
            }
        }

        @Override
        public void unbind() {
            script.unbinds++;
        }

        /** The same server after a successful STARTTLS upgrade. */
        private final class MockPostTls implements LdapPostTLS {
            @Override
            public void bind(String dn, String password, BindResultHandler cb) {
                MockConnection.this.bind(dn, password, cb);
            }

            @Override
            public void bindSASL(SaslClientMechanism mechanism,
                    BindResultHandler cb) {
                MockConnection.this.bindSASL(mechanism, cb);
            }

            @Override
            public void bindAnonymous(BindResultHandler cb) {
                MockConnection.this.bindAnonymous(cb);
            }

            @Override
            public void unbind() {
                MockConnection.this.unbind();
            }
        }
    }

    private static final class ScriptedRealm extends LdapRealm {
        private final Script script;

        ScriptedRealm(Script script) {
            this.script = script;
        }

        @Override
        TimerHandle scheduleTimeout(long delayMs, Runnable task) {
            script.timeoutTask = task;
            return new TimerHandle() {
                @Override
                public void cancel() {
                    script.timeoutCancelled = true;
                }

                @Override
                public boolean isCancelled() {
                    return script.timeoutCancelled;
                }
            };
        }

        @Override
        void connectClientForTesting(LdapConnectionReady ready) {
            script.connects++;
            if (script.neverReady) {
                return;
            }
            if (script.connectError) {
                ready.onError(new IOException("refused"));
                return;
            }
            ready.handleReady(new MockConnection(script));
        }
    }

    /** Certificate that only knows its DER bytes and subject. */
    private static final class MockCert extends X509Certificate {
        private final byte[] der;
        private final X500Principal subject;

        MockCert(byte[] der, String subject) {
            this.der = der;
            this.subject = new X500Principal(subject);
        }

        @Override public byte[] getEncoded()
                throws CertificateEncodingException { return der; }
        @Override public X500Principal getSubjectX500Principal() {
            return subject;
        }
        @Override public void checkValidity() { }
        @Override public void checkValidity(Date date) { }
        @Override public int getVersion() { return 3; }
        @Override public BigInteger getSerialNumber() {
            return BigInteger.ONE;
        }
        @Override public Principal getIssuerDN() { return subject; }
        @Override public Principal getSubjectDN() { return subject; }
        @Override public Date getNotBefore() { return new Date(0); }
        @Override public Date getNotAfter() { return new Date(0); }
        @Override public byte[] getTBSCertificate() { return der; }
        @Override public byte[] getSignature() { return der; }
        @Override public String getSigAlgName() { return "none"; }
        @Override public String getSigAlgOID() { return "0"; }
        @Override public byte[] getSigAlgParams() { return null; }
        @Override public boolean[] getIssuerUniqueID() { return null; }
        @Override public boolean[] getSubjectUniqueID() { return null; }
        @Override public boolean[] getKeyUsage() { return null; }
        @Override public int getBasicConstraints() { return -1; }
        @Override public void verify(PublicKey key)
                throws CertificateException, NoSuchAlgorithmException,
                InvalidKeyException, NoSuchProviderException,
                SignatureException { }
        @Override public void verify(PublicKey key, String sigProvider)
                throws CertificateException, NoSuchAlgorithmException,
                InvalidKeyException, NoSuchProviderException,
                SignatureException { }
        @Override public String toString() { return "MockCert"; }
        @Override public PublicKey getPublicKey() { return null; }
        @Override public boolean hasUnsupportedCriticalExtension() {
            return false;
        }
        @Override public Set<String> getCriticalExtensionOIDs() {
            return null;
        }
        @Override public Set<String> getNonCriticalExtensionOIDs() {
            return null;
        }
        @Override public byte[] getExtensionValue(String oid) {
            return null;
        }
    }

    private Script script;
    private ScriptedRealm realm;

    @Before
    public void setUp() {
        script = new Script();
        realm = new ScriptedRealm(script);
        realm.baseDN("dc=example,dc=com");
    }

    private static SearchResultEntry entry(String dn, String attribute,
            String... values) {
        Map<String, List<byte[]>> attrs = new HashMap<String, List<byte[]>>();
        List<byte[]> list = new ArrayList<byte[]>();
        for (String v : values) {
            list.add(v.getBytes(StandardCharsets.UTF_8));
        }
        attrs.put(attribute, list);
        return new SearchResultEntry(dn, attrs);
    }

    private void addUser(String uid, String password) {
        String dn = "uid=" + uid + ",dc=example,dc=com";
        script.results.add(entry(dn, "uid", uid));
        script.passwords.put(dn, password);
    }

    // The mock server answers inline, so every call completes before it
    // returns; a failed lookup counts as rejection (the realm fails closed).

    private static boolean passwordMatch(final Realm r, final String user, final String pw) {
        CapturedCallback<Boolean> cb = new CapturedCallback<Boolean>();
        r.passwordMatch(user, pw, cb);
        assertTrue(cb.isDone());
        return Boolean.TRUE.equals(cb.value());
    }

    private static boolean userExists(Realm r, String user) {
        CapturedCallback<Boolean> cb = new CapturedCallback<Boolean>();
        r.userExists(user, cb);
        assertTrue(cb.isDone());
        return Boolean.TRUE.equals(cb.value());
    }

    private static boolean isUserInRole(Realm r, String user, String role) {
        CapturedCallback<Boolean> cb = new CapturedCallback<Boolean>();
        r.isUserInRole(user, role, cb);
        assertTrue(cb.isDone());
        return Boolean.TRUE.equals(cb.value());
    }

    private static Realm.CertificateAuthenticationResult authenticateCertificate(
            Realm r, X509Certificate cert) {
        CapturedCallback<Realm.CertificateAuthenticationResult> cb =
                new CapturedCallback<Realm.CertificateAuthenticationResult>();
        r.authenticateCertificate(cert, cb);
        assertTrue(cb.isDone());
        if (cb.failure() != null) {
            return Realm.CertificateAuthenticationResult.failure();
        }
        return cb.value();
    }

    // -- Removed MD5 mechanisms --

    @Test
    public void md5SaslMechanismsAreRejectedWhenConfigured() {
        String[] md5 = {"DIGEST-MD5", "digest-md5", "CRAM-MD5"};
        for (int i = 0; i < md5.length; i++) {
            try {
                new LdapRealm().saslMechanism(md5[i]);
                fail(md5[i] + " must be rejected at configuration time");
            } catch (IllegalArgumentException expected) {
                // expected
            }
        }
    }

    // -- STARTTLS --

    @Test
    public void startTlsIsNegotiatedBeforeAnyBind() {
        realm.startTLS(true);
        addUser("alice", "secret");
        assertTrue(passwordMatch(realm, "alice", "secret"));
        assertEquals("starttls", script.binds.get(0));
        assertEquals("anonymous", script.binds.get(1));
        assertEquals("simple:uid=alice,dc=example,dc=com:secret",
                script.binds.get(2));
        assertEquals("the operation's one connection is upgraded", 1, script.startTlsCalls);
    }

    @Test
    public void startTlsIsNotAttemptedByDefault() {
        addUser("alice", "secret");
        assertTrue(passwordMatch(realm, "alice", "secret"));
        assertEquals(0, script.startTlsCalls);
    }

    @Test
    public void startTlsIsNotAttemptedOverLdaps() {
        realm.secure(true).startTLS(true);
        addUser("alice", "secret");
        assertTrue(passwordMatch(realm, "alice", "secret"));
        assertEquals("TLS is already established", 0, script.startTlsCalls);
    }

    @Test
    public void failedStartTlsFailsClosedWithoutSendingCredentials() {
        realm.startTLS(true);
        script.startTlsOk = false;
        addUser("alice", "secret");
        assertFalse(passwordMatch(realm, "alice", "secret"));
        assertFalse(isUserInRole(realm, "alice", "admins"));
        assertFalse(userExists(realm, "alice"));
        for (String bind : script.binds) {
            assertEquals("no bind may follow a failed STARTTLS", "starttls", bind);
        }
    }

    // -- passwordMatch --

    @Test
    public void correctPasswordAuthenticates() {
        addUser("alice", "secret");
        assertTrue(passwordMatch(realm, "alice", "secret"));
        assertEquals("anonymous", script.binds.get(0));
        assertEquals("simple:uid=alice,dc=example,dc=com:secret",
                script.binds.get(1));
        SearchRequest search = script.searches.get(0);
        assertEquals("(uid=alice)", search.getFilter());
        assertEquals("dc=example,dc=com", search.getBaseDN());
        assertEquals("two, to tell a match that is not the only one", 2,
                search.getSizeLimit());
        assertEquals("one connection per operation, closed afterwards", 1, script.unbinds);
    }

    @Test
    public void wrongPasswordRejected() {
        addUser("alice", "secret");
        assertFalse(passwordMatch(realm, "alice", "guess"));
    }

    @Test
    public void unknownUserRejectedWithoutUserBind() {
        assertFalse(passwordMatch(realm, "nobody", "x"));
        assertEquals(1, script.binds.size());
    }

    @Test
    public void emptyPasswordRejectedWithoutConnecting() {
        // a directory that permits unauthenticated binds (RFC 4513
        // section 5.1.2) reports success for a DN with an empty password
        addUser("alice", "");
        assertFalse(passwordMatch(realm, "alice", ""));
        assertEquals(0, script.connects);
    }

    @Test
    public void nullCredentialsRejectedWithoutConnecting() {
        assertFalse(passwordMatch(realm, null, "x"));
        assertFalse(passwordMatch(realm, "alice", null));
        assertEquals(0, script.connects);
    }

    @Test
    public void filterMetacharactersEscaped() {
        passwordMatch(realm, "a*(b)\\c" + (char) 0, "x");
        assertEquals("(uid=a\\2a\\28b\\29\\5cc\\00)",
                script.searches.get(0).getFilter());
    }

    @Test
    public void customUserFilterUsed() {
        realm.userFilter("(&(objectClass=person)(mail={0}))");
        passwordMatch(realm, "a@b.c", "x");
        assertEquals("(&(objectClass=person)(mail=a@b.c))",
                script.searches.get(0).getFilter());
    }

    @Test
    public void serviceAccountBindUsedWhenConfigured() {
        realm.bindDN("cn=svc,dc=example,dc=com");
        realm.bindPassword("svcpw");
        addUser("alice", "secret");
        assertTrue(passwordMatch(realm, "alice", "secret"));
        assertEquals("simple:cn=svc,dc=example,dc=com:svcpw",
                script.binds.get(0));
    }

    @Test
    public void serviceBindFailureRejects() {
        script.serviceBindOk = false;
        addUser("alice", "secret");
        assertFalse(passwordMatch(realm, "alice", "secret"));
    }

    @Test
    public void connectionErrorRejects() {
        script.connectError = true;
        assertFalse(passwordMatch(realm, "alice", "secret"));
        assertFalse(userExists(realm, "alice"));
        assertFalse(isUserInRole(realm, "alice", "admin"));
    }

    @Test
    public void timeoutRejects() {
        script.neverReady = true;
        CapturedCallback<Boolean> cb = new CapturedCallback<Boolean>();
        realm.passwordMatch("alice", "secret", cb);
        assertFalse("must wait for the directory", cb.isDone());
        script.timeoutTask.run();
        assertTrue(cb.isDone());
        assertNotNull("a slow directory is a failure, not a rejection", cb.failure());
        script.timeoutTask.run();
        assertNotNull(cb.failure());
    }

    @Test
    public void completedOperationCancelsItsTimeout() {
        addUser("alice", "secret");
        assertTrue(passwordMatch(realm, "alice", "secret"));
        assertTrue(script.timeoutCancelled);
    }

    @Test
    public void saslBindUsedWhenMechanismConfigured() {
        realm.saslMechanism("PLAIN");
        realm.bindDN("cn=svc,dc=example,dc=com");
        realm.bindPassword("svcpw");
        addUser("alice", "secret");
        passwordMatch(realm, "alice", "secret");
        assertEquals("sasl", script.binds.get(0));
    }

    @Test
    public void unknownSaslMechanismFailsBind() {
        realm.saslMechanism("NOT-A-MECHANISM");
        realm.bindDN("cn=svc,dc=example,dc=com");
        addUser("alice", "secret");
        assertFalse(passwordMatch(realm, "alice", "secret"));
        assertTrue(script.binds.isEmpty());
    }

    @Test
    public void unconfiguredRealmWithoutRuntimeRejects() {
        LdapRealm bare = new LdapRealm();
        assertFalse(passwordMatch(bare, "alice", "x"));
        assertFalse(userExists(bare, "alice"));
        assertFalse(isUserInRole(bare, "alice", "r"));
    }

    // -- userExists / roles --

    @Test
    public void userExistsReflectsSearchResult() {
        assertFalse(userExists(realm, "alice"));
        addUser("alice", "x");
        assertTrue(userExists(realm, "alice"));
        assertFalse(userExists(realm, null));
    }

    @Test
    public void roleMatchedCaseInsensitivelyWithPrefix() {
        realm.rolePrefix("cn=");
        script.results.add(entry("uid=alice,dc=example,dc=com", "memberOf",
                "CN=Admins,ou=groups", "cn=users,ou=groups"));
        assertTrue(isUserInRole(realm, "alice", "admins"));
        assertFalse(isUserInRole(realm, "alice", "staff"));
        assertEquals("(uid=alice)", script.searches.get(0).getFilter());
        assertEquals(Arrays.asList("memberOf"),
                script.searches.get(0).getAttributes());
    }

    /** A role is a group's name, not any text found within one. */
    @Test
    public void aRoleIsNotMatchedByPartOfAName() {
        script.results.add(entry("uid=alice,dc=example,dc=com", "memberOf",
                "cn=notadmins,ou=groups", "cn=admin-readonly,ou=groups",
                "cn=staff,ou=admin,dc=example"));
        assertFalse(isUserInRole(realm, "alice", "admin"));
        assertFalse(isUserInRole(realm, "alice", "admins"));
        realm.rolePrefix("cn=");
        assertFalse(isUserInRole(realm, "alice", "admin"));
    }

    @Test
    public void aRoleMatchesTheGroupNameOrTheWholeValue() {
        script.results.add(entry("uid=alice,dc=example,dc=com", "memberOf",
                "CN=Admins,OU=groups", "cn=R\\2cD,ou=groups", "auditors"));
        assertTrue(isUserInRole(realm, "alice", "admins"));
        assertTrue(isUserInRole(realm, "alice", "R,D"));
        assertTrue(isUserInRole(realm, "alice", "auditors"));
        assertTrue(isUserInRole(realm, "alice", "cn=admins,ou=groups"));
        assertFalse(isUserInRole(realm, "alice", "groups"));
    }

    /** A name that fits two entries identifies neither. */
    @Test
    public void anAmbiguousMatchIsRefused() {
        LdapResult limited = new LdapResult(
                LdapResultCode.SIZE_LIMIT_EXCEEDED, "", "", null);
        for (int i = 0; i < 2; i++) {
            setUp();
            script.passwords.put("uid=alice,dc=example,dc=com", "pw");
            script.results.add(entry("uid=alice,dc=example,dc=com", "memberOf", "cn=staff"));
            if (i == 0) {
                script.results.add(entry("uid=alice,ou=other,dc=example,dc=com",
                        "memberOf", "cn=admins"));
            } else {
                // the server says there was more than it sent
                script.searchResult = limited;
            }
            assertFalse(passwordMatch(realm, "alice", "pw"));
            assertFalse(isUserInRole(realm, "alice", "staff"));
            assertFalse(script.binds.toString(),
                    script.binds.contains("simple:uid=alice,dc=example,dc=com:pw"));
        }
    }

    @Test
    public void anAmbiguousCertificateMatchIsRefused() {
        realm.certLookupMode(LdapRealm.CertLookupMode.SUBJECT).certSubjectFilter("(cn={CN})");
        script.results.add(entry("uid=alice,dc=example,dc=com", "uid", "alice"));
        script.results.add(entry("uid=bob,dc=example,dc=com", "uid", "bob"));
        Realm.CertificateAuthenticationResult result = authenticateCertificate(
                realm, new MockCert(new byte[] { 1 }, "CN=Smith"));
        assertNull(result.username);
    }

    /** Passwords are not sent across a network in clear unless asked for. */
    @Test
    public void aRemoteDirectoryNeedsTls() {
        String[] remote = { "ldap.example.com", "192.0.2.1", "2001:db8::1",
            "127.example.com", "localhost.example.com" };
        for (int i = 0; i < remote.length; i++) {
            setUp();
            script.passwords.put("uid=alice,dc=example,dc=com", "pw");
            script.results.add(entry("uid=alice,dc=example,dc=com", "uid", "alice"));
            realm.host(remote[i]);
            CapturedCallback<Boolean> cb = new CapturedCallback<Boolean>();
            realm.passwordMatch("alice", "pw", cb);
            assertTrue(remote[i], cb.isDone());
            assertNotNull(remote[i], cb.failure());
            assertEquals("nothing is even connected", 0, script.connects);
        }
    }

    @Test
    public void tlsLocalHostsAndExplicitPermissionAreAccepted() {
        String[] local = { "localhost", "LOCALHOST", "dir.localhost", "127.0.0.2", "::1" };
        for (int i = 0; i < local.length; i++) {
            assertConnects(new ScriptedRealm(script).host(local[i]));
        }
        assertConnects(new ScriptedRealm(script).host("ldap.example.com").secure(true));
        assertConnects(new ScriptedRealm(script).host("ldap.example.com").startTLS(true));
        LdapRealm allowed = new ScriptedRealm(script).host("ldap.example.com")
                .allowPlaintext(true);
        assertConnects(allowed);
    }

    private void assertConnects(LdapRealm r) {
        int before = script.connects;
        script.neverReady = true;
        r.userExists("alice", new CapturedCallback<Boolean>());
        assertEquals(before + 1, script.connects);
    }

    @Test
    public void customRoleAttributeQueried() {
        realm.roleAttribute("groups");
        script.results.add(entry("uid=alice,dc=example,dc=com", "groups",
                "staff"));
        assertTrue(isUserInRole(realm, "alice", "staff"));
        assertEquals(Arrays.asList("groups"),
                script.searches.get(0).getAttributes());
    }

    @Test
    public void roleCheckWithNullArgumentsIsFalse() {
        assertFalse(isUserInRole(realm, null, "r"));
        assertFalse(isUserInRole(realm, "u", null));
        assertEquals(0, script.connects);
    }

    @Test
    public void roleCheckServiceBindFailureIsFalse() {
        script.serviceBindOk = false;
        assertFalse(isUserInRole(realm, "alice", "r"));
    }

    // -- certificate authentication --

    @Test
    public void certificateAuthenticationDisabledByDefault() {
        assertNull(authenticateCertificate(realm, new MockCert(
                new byte[] {1}, "CN=alice")));
        assertEquals(0, script.connects);
    }

    @Test
    public void noCertificateModeYieldsNull() {
        assertNull(authenticateCertificate(realm, new MockCert(
                new byte[] {1}, "CN=alice")));
    }

    @Test
    public void binaryModeSearchesEscapedDerAndReturnsUsername() {
        realm.certLookupMode(LdapRealm.CertLookupMode.BINARY);
        script.results.add(entry("uid=alice,dc=example,dc=com", "uid",
                "alice"));
        Realm.CertificateAuthenticationResult r =
                authenticateCertificate(realm, new MockCert(
                        new byte[] {1, (byte) 0xab}, "CN=alice"));
        assertTrue(r.valid);
        assertEquals("alice", r.username);
        assertEquals("(&(userCertificate;binary=\\01\\ab)"
                + "(objectClass=person))",
                script.searches.get(0).getFilter());
        assertEquals(Arrays.asList("uid"),
                script.searches.get(0).getAttributes());
    }

    @Test
    public void binaryModeNoMatchFails() {
        realm.certLookupMode(LdapRealm.CertLookupMode.BINARY);
        assertFalse(authenticateCertificate(realm, new MockCert(
                new byte[] {1}, "CN=alice")).valid);
    }

    @Test
    public void subjectModeSubstitutesRdnPlaceholders() {
        realm.certLookupMode(LdapRealm.CertLookupMode.SUBJECT);
        realm.certSubjectFilter("(&(cn={CN})(o={O}))");
        realm.certUsernameAttribute("mail");
        script.results.add(entry("uid=alice,dc=example,dc=com", "mail",
                "alice@example.com"));
        Realm.CertificateAuthenticationResult r =
                authenticateCertificate(realm, new MockCert(new byte[] {1},
                        "CN=alice,O=Acme\\, Inc"));
        assertTrue(r.valid);
        assertEquals("alice@example.com", r.username);
        // RFC 2253 escapes in the DN value must be removed before the
        // value is escaped for use in a filter
        assertEquals("(&(cn=alice)(o=Acme, Inc))",
                script.searches.get(0).getFilter());
    }

    @Test
    public void subjectModeUnescapesSpecialCharactersInRdnValues() {
        realm.certLookupMode(LdapRealm.CertLookupMode.SUBJECT);
        realm.certSubjectFilter("(cn={CN})");
        script.results.add(entry("uid=x,dc=example,dc=com", "uid", "x"));
        authenticateCertificate(realm, new MockCert(new byte[] {1},
                "CN=a\\+b"));
        assertEquals("(cn=a+b)", script.searches.get(0).getFilter());
    }

    @Test
    public void subjectModeWithoutFilterFails() {
        realm.certLookupMode(LdapRealm.CertLookupMode.SUBJECT);
        assertFalse(authenticateCertificate(realm, new MockCert(
                new byte[] {1}, "CN=alice")).valid);
        assertEquals(0, script.connects);
    }

    @Test
    public void certificateLookupErrorFails() {
        realm.certLookupMode(LdapRealm.CertLookupMode.BINARY);
        script.connectError = true;
        assertFalse(authenticateCertificate(realm, new MockCert(
                new byte[] {1}, "CN=alice")).valid);
    }

    // -- misc --

    @Test
    public void staticCapabilities() {
        CapturedCallback<String> ha1 = new CapturedCallback<String>();
        realm.getDigestHA1("alice", "realm", ha1);
        assertTrue(ha1.isDone());
        assertNull(ha1.value());
        Set<SaslMechanism> mechanisms = realm.getSupportedSASLMechanisms();
        assertTrue(mechanisms.contains(SaslMechanism.PLAIN));
        assertTrue(mechanisms.contains(SaslMechanism.LOGIN));
        assertTrue(mechanisms.contains(SaslMechanism.EXTERNAL));
        assertEquals(3, mechanisms.size());
    }

    @Test
    public void forSelectorLoopReturnsIndependentCopy() {
        realm.host("ldap.example.org");
        Realm copy = realm.forSelectorLoop(null);
        assertNotNull(copy);
        assertNotSame(realm, copy);
        assertTrue(copy instanceof LdapRealm);
    }

    @Test
    public void settersAcceptAllConfiguration() {
        LdapRealm r = new LdapRealm();
        r.host("h");
        r.port(1389);
        r.secure(true);
        r.startTLS(true);
        r.tls(new TlsConfig().keystoreFile(Path.of("/tmp/none.p12"))
                .keystorePass("pw").keystoreFormat(KeystoreFormat.JKS));
        r.bindDN("cn=x");
        r.bindPassword("p");
        r.selectorLoop(null);
        assertNotNull(r.forSelectorLoop(null));
    }

    @Test
    public void binaryEscapeFormatsEveryByte() {
        assertEquals("", LdapRealm.toLDAPBinaryEscape(new byte[0]));
        assertEquals("\\00\\7f\\80\\ff", LdapRealm.toLDAPBinaryEscape(
                new byte[] {0, 0x7f, (byte) 0x80, (byte) 0xff}));
    }
}
