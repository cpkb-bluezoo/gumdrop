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

/**
 * Told of changes to a user's mail as a store makes them, so that nothing has
 * to look for them.
 *
 * <p>Calls come on whichever thread made the change, which is often a storage
 * thread and may belong to another connection. An implementation must return
 * at once: typically it hands the change to its own connection's event loop.
 * It must not call back into the store or a mailbox from here.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 * @see MailboxStore#addListener
 */
public interface MailboxListener {

    /**
     * A change has been made.
     *
     * @param change what changed
     */
    void mailboxChanged(MailboxChange change);

}
