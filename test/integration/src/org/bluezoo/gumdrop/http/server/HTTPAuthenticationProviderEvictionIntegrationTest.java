/*
 * HTTPAuthenticationProviderEvictionIntegrationTest.java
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

package org.bluezoo.gumdrop.http.server;

import org.bluezoo.gumdrop.testsupport.InlineHttpAuthenticationProvider;
import org.bluezoo.gumdrop.auth.Realm;
import org.junit.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Collections;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import jakarta.servlet.http.HttpServletRequest;

import static org.junit.Assert.*;

/**
 * Regression tests for issue #192: {@link HttpAuthenticationProvider}'s
 * Digest nonce tracking must stay consistent while many requests are
 * challenged at once.
 *
 * <p>Integration test: races real threads through a thread pool and latches.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public class HTTPAuthenticationProviderEvictionIntegrationTest {

    /** Minimal Digest provider for exercising nonce issuance directly. */
    private static final class TestProvider extends InlineHttpAuthenticationProvider {
        @Override protected String getAuthMethod() {
            return HttpServletRequest.DIGEST_AUTH;
        }
        @Override protected String getRealmName() {
            return "test-realm";
        }
        @Override protected boolean passwordMatch(String realm, String user, String pass) {
            return false;
        }
        @Override protected String getDigestHA1(String realm, String username) {
            return null;
        }
        @Override protected Realm.TokenValidationResult validateBearerToken(String token) {
            return null;
        }
        @Override protected Realm.TokenValidationResult validateOAuthToken(String token) {
            return null;
        }
    }

    @Test
    public void testNoncesIssuedAtOnceAreAllTracked() throws Exception {
        final TestProvider provider = new TestProvider();
        final int threadCount = 32;
        final int perThread = 200; // 6,400 in all, within the table's limit
        final CountDownLatch ready = new CountDownLatch(threadCount);
        final CountDownLatch go = new CountDownLatch(1);
        final CountDownLatch done = new CountDownLatch(threadCount);
        final Set<String> issued = Collections.synchronizedSet(new HashSet<String>());

        final Method generateNonce =
                HttpAuthenticationProvider.class.getDeclaredMethod("generateNonce");
        generateNonce.setAccessible(true);

        ExecutorService pool = Executors.newFixedThreadPool(threadCount);
        try {
            for (int t = 0; t < threadCount; t++) {
                pool.submit(new Runnable() {
                    @Override
                    public void run() {
                        ready.countDown();
                        try {
                            go.await();
                            for (int i = 0; i < perThread; i++) {
                                issued.add((String) generateNonce.invoke(provider));
                            }
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        } catch (ReflectiveOperationException e) {
                            // leaves the count short
                        }
                        done.countDown();
                    }
                });
            }
            ready.await(5, TimeUnit.SECONDS);
            go.countDown();
            assertTrue("all threads should finish well within the timeout",
                    done.await(10, TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
        }

        assertEquals("every nonce is distinct", threadCount * perThread, issued.size());
        Field field = HttpAuthenticationProvider.class.getDeclaredField("nonces");
        field.setAccessible(true);
        assertEquals("every nonce is tracked", threadCount * perThread,
                ((Map<?, ?>) field.get(provider)).size());
    }
}
