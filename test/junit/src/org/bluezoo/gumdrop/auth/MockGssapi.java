/*
 * MockGssapi.java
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

package org.bluezoo.gumdrop.auth;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;

import javax.security.auth.Subject;

import org.ietf.jgss.GSSContext;
import org.ietf.jgss.GSSName;

/**
 * A GSSAPI server and an exchange that succeeds at once, without a KDC, for
 * tests of the protocols that use them.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public final class MockGssapi {

    private MockGssapi() {
    }

    public static GssapiServer server() {
        return new GssapiServer(new Subject(), null, "socks@example.test");
    }

    /** An exchange whose context is established for the given principal. */
    public static GssapiServer.GssapiExchange established(GssapiServer server,
            final String principal) {
        final GSSName name = (GSSName) Proxy.newProxyInstance(
                MockGssapi.class.getClassLoader(), new Class<?>[] {GSSName.class},
                new InvocationHandler() {
                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) {
                        return "toString".equals(method.getName()) ? principal : null;
                    }
                });
        GSSContext context = (GSSContext) Proxy.newProxyInstance(
                MockGssapi.class.getClassLoader(), new Class<?>[] {GSSContext.class},
                new InvocationHandler() {
                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) {
                        String n = method.getName();
                        if ("isEstablished".equals(n)) {
                            return Boolean.TRUE;
                        }
                        if ("wrap".equals(n) || "unwrap".equals(n)) {
                            return new byte[] {1, 0, 0, 0};
                        }
                        if ("getSrcName".equals(n)) {
                            return name;
                        }
                        return null;
                    }
                });
        return server.new GssapiExchange(context);
    }
}
