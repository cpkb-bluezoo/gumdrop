/*
 * ResponseCookieTest.java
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

package org.bluezoo.gumdrop.servlet;

import org.bluezoo.gumdrop.SelectorLoop;
import org.bluezoo.gumdrop.SecurityInfo;
import org.bluezoo.gumdrop.http.server.HttpResponse;
import org.bluezoo.gumdrop.http.HttpVersion;
import org.bluezoo.gumdrop.websocket.WebSocketEventHandler;

import org.junit.Test;

import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.nio.ByteBuffer;
import java.security.Principal;

import jakarta.servlet.http.Cookie;

import static org.junit.Assert.*;

/**
 * Tests {@link Response#addCookie(Cookie)} header formatting.
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public class ResponseCookieTest {

    @Test
    public void testAddCookieHttpOnlyAndSameSite() throws Exception {
        StubHTTPResponseState state = new StubHTTPResponseState();
        StubServletHandler handler = new StubServletHandler(state);
        Request request = new Request(handler, 8192, "GET", "/test", new ServletHeaders(), new RequestBodyStream());
        Response response = new Response(handler, request, 8192);

        Cookie cookie = new Cookie("sid", "abc");
        cookie.setHttpOnly(true);
        cookie.setSecure(true);
        cookie.setAttribute("SameSite", "Strict");
        cookie.setAttribute("Partitioned", "");
        response.addCookie(cookie);

        String header = response.getHeader("Set-Cookie");
        assertNotNull(header);
        assertTrue(header.contains("sid=abc"));
        assertTrue(header.contains("HttpOnly"));
        assertTrue(header.contains("Secure"));
        assertTrue(header.contains("SameSite=Strict"));
        assertTrue(header.contains("Partitioned"));
    }

    private static final class StubServletHandler extends ServletHandler {
        private final HttpResponse stubState;

        StubServletHandler(HttpResponse stubState) {
            super(new Container(), stubState, 8192);
            this.stubState = stubState;
        }

        @Override
        HttpResponse getState() {
            return stubState;
        }
    }

    private static final class StubHTTPResponseState implements HttpResponse {
        @Override public SocketAddress getRemoteAddress() {
            return new InetSocketAddress("127.0.0.1", 54321);
        }
        @Override public SocketAddress getLocalAddress() {
            return new InetSocketAddress("127.0.0.1", 8080);
        }
        @Override public boolean isSecure() { return false; }
        @Override public SecurityInfo getSecurityInfo() { return null; }
        @Override public HttpVersion getVersion() { return HttpVersion.HTTP_1_1; }
        @Override public String getScheme() { return "http"; }
        @Override public SelectorLoop getSelectorLoop() { return null; }
        @Override public Principal getPrincipal() { return null; }
        @Override public void status(int code) { }
        @Override public void header(String name, ByteBuffer rawValue) { }
        @Override public void endHeaders() { }
        @Override public void bodyContent(ByteBuffer data) { data.position(data.limit()); }
        @Override public void endMessage() { }
        @Override public void execute(Runnable task) { task.run(); }
        @Override public void onWritable(Runnable callback) { }
        @Override public void pauseRequestBody() { }
        @Override public void resumeRequestBody() { }
        @Override public void startPushPromise(org.bluezoo.gumdrop.http.HttpMethod method, String target) { }
        @Override public boolean endPushPromise() { return false; }
        @Override public void upgradeToWebSocket(String subprotocol, WebSocketEventHandler handler) { }
        @Override public void cancel() { }
    }
}
