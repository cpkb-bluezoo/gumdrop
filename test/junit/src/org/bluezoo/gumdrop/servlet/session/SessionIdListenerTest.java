/*
 * SessionIdListenerTest.java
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

package org.bluezoo.gumdrop.servlet.session;

import java.util.ArrayList;
import java.util.List;

import jakarta.servlet.http.HttpSession;
import jakarta.servlet.http.HttpSessionEvent;
import jakarta.servlet.http.HttpSessionIdListener;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;

/**
 * Tests that listeners are told when a session's id changes (Servlet 6.1
 * section 11.3, {@code HttpSessionIdListener}).
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public class SessionIdListenerTest {

    private static final class Recorder implements HttpSessionIdListener {
        final List<String> oldIds = new ArrayList<String>();
        final List<String> newIds = new ArrayList<String>();
        final List<HttpSession> sessions = new ArrayList<HttpSession>();

        @Override
        public void sessionIdChanged(HttpSessionEvent event, String oldSessionId) {
            oldIds.add(oldSessionId);
            newIds.add(event.getSession().getId());
            sessions.add(event.getSession());
        }
    }

    @Test
    public void listenerIsToldTheOldIdAndSeesTheNewOne() {
        MockSessionContext context = new MockSessionContext();
        Recorder recorder = new Recorder();
        context.addSessionIdListener(recorder);
        SessionManager manager = new SessionManager(context);
        HttpSession session = manager.createSession();
        String oldId = session.getId();

        String newId = manager.changeSessionId(oldId);

        assertEquals(1, recorder.oldIds.size());
        assertEquals(oldId, recorder.oldIds.get(0));
        assertEquals(newId, recorder.newIds.get(0));
        assertSame(session, recorder.sessions.get(0));
    }

    @Test
    public void unknownSessionIsNotReported() {
        MockSessionContext context = new MockSessionContext();
        Recorder recorder = new Recorder();
        context.addSessionIdListener(recorder);
        SessionManager manager = new SessionManager(context);

        assertNull(manager.changeSessionId("nosuchsession"));
        assertEquals(0, recorder.oldIds.size());
    }
}
