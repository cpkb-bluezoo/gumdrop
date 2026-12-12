/*
 * BufferedAsyncMessageContent.java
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

package org.bluezoo.gumdrop.mailbox;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.ResourceBundle;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Where the stores of one mailbox factory publish their changes, and where
 * listeners for them are kept. Listeners are grouped by a key that a store
 * chooses for each user's mail, so that a change reaches those listening to
 * the same user's mail through any store of the factory, and no one else.
 *
 * <p>For implementations of {@link MailboxStore}.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public final class MailboxChangeHub {

    private static final ResourceBundle L10N =
            ResourceBundle.getBundle("org.bluezoo.gumdrop.mailbox.L10N");
    private static final Logger LOGGER =
            Logger.getLogger(MailboxChangeHub.class.getName());

    private final Map<Object, List<MailboxListener>> listeners =
            new HashMap<Object, List<MailboxListener>>();

    /**
     * Adds a listener for the mail named by a key.
     *
     * @param key names one user's mail
     * @param listener the listener
     */
    public synchronized void add(Object key, MailboxListener listener) {
        List<MailboxListener> list = listeners.get(key);
        if (list == null) {
            list = new ArrayList<MailboxListener>(1);
            listeners.put(key, list);
        }
        list.add(listener);
    }

    /**
     * Removes a listener; does nothing if it was not added.
     *
     * @param key the key it was added under
     * @param listener the listener
     */
    public synchronized void remove(Object key, MailboxListener listener) {
        List<MailboxListener> list = listeners.get(key);
        if (list != null && list.remove(listener) && list.isEmpty()) {
            listeners.remove(key);
        }
    }

    /**
     * Tells everyone listening under a key of a change. A listener that
     * throws is logged, and neither the change nor the others are affected.
     *
     * @param key names the user's mail that changed
     * @param change the change, already made
     */
    public void publish(Object key, MailboxChange change) {
        List<MailboxListener> told;
        synchronized (this) {
            List<MailboxListener> list = listeners.get(key);
            if (list == null) {
                return;
            }
            told = new ArrayList<MailboxListener>(list);
        }
        for (int i = 0; i < told.size(); i++) {
            try {
                told.get(i).mailboxChanged(change);
            } catch (RuntimeException e) {
                LOGGER.log(Level.WARNING,
                        L10N.getString("warn.mailbox_listener_failed"), e);
            }
        }
    }

}
