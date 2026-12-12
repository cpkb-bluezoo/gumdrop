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

import java.util.Collections;
import java.util.EnumSet;
import java.util.Set;

/**
 * One change a mail store has made, as told to a {@link MailboxListener}. It
 * says which mailbox changed and how, and never carries message content.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public final class MailboxChange {

    /** What happened. */
    public enum Type {
        /** A message was added: by delivery, append, copy or move. */
        MESSAGE_ADDED,
        /** A message was removed for good. */
        MESSAGE_EXPUNGED,
        /** A message's flags changed; {@link #getFlags} gives the new set. */
        FLAGS_CHANGED,
        /** A mailbox was created. */
        MAILBOX_CREATED,
        /** A mailbox was deleted. */
        MAILBOX_DELETED,
        /** A mailbox was renamed, to {@link #getNewName}. */
        MAILBOX_RENAMED,
        /** A mailbox was subscribed to. */
        SUBSCRIBED,
        /** A subscription was dropped. */
        UNSUBSCRIBED
    }

    private final Type type;
    private final String mailboxName;
    private final String newName;
    private final String uniqueId;
    private final Set<Flag> flags;
    private final String storedAs;

    private MailboxChange(Type type, String mailboxName, String newName,
            String uniqueId, Set<Flag> flags, String storedAs) {
        this.storedAs = storedAs;
        this.type = type;
        this.mailboxName = mailboxName;
        this.newName = newName;
        this.uniqueId = uniqueId;
        Set<Flag> copy = EnumSet.noneOf(Flag.class);
        if (flags != null) {
            copy.addAll(flags);
        }
        this.flags = Collections.unmodifiableSet(copy);
    }

    /**
     * A change to one message.
     *
     * @param type one of the message types
     * @param mailboxName the mailbox it happened in
     * @param uniqueId the message, as {@link Mailbox#getUniqueId} names it
     * @param flags the message's flags now, or null for none
     * @param storedAs what the store calls the message's data now, so that
     *        another view of the mailbox can find it without searching; only
     *        the store that published it can read it, and it may be null
     * @return the change
     */
    public static MailboxChange message(Type type, String mailboxName,
            String uniqueId, Set<Flag> flags, String storedAs) {
        return new MailboxChange(type, mailboxName, null, uniqueId, flags, storedAs);
    }

    /**
     * A change to a mailbox or a subscription.
     *
     * @param type one of the mailbox or subscription types
     * @param mailboxName the mailbox
     * @return the change
     */
    public static MailboxChange mailbox(Type type, String mailboxName) {
        return new MailboxChange(type, mailboxName, null, null, null, null);
    }

    /**
     * A rename.
     *
     * @param oldName the name the mailbox had
     * @param newName the name it has now
     * @return the change
     */
    public static MailboxChange renamed(String oldName, String newName) {
        return new MailboxChange(Type.MAILBOX_RENAMED, oldName, newName, null, null, null);
    }

    /** @return what happened */
    public Type getType() {
        return type;
    }

    /** @return the mailbox; for a rename, its old name */
    public String getMailboxName() {
        return mailboxName;
    }

    /** @return the new name of a renamed mailbox, else null */
    public String getNewName() {
        return newName;
    }

    /** @return the message, for a change to a message, else null */
    public String getUniqueId() {
        return uniqueId;
    }

    /** @return what the publishing store calls the message's data, or null */
    public String getStoredAs() {
        return storedAs;
    }

    /** @return the message's flags; empty where they do not apply */
    public Set<Flag> getFlags() {
        return flags;
    }

    @Override
    public String toString() {
        StringBuilder sb = new StringBuilder();
        sb.append(type).append(' ').append(mailboxName);
        if (newName != null) {
            sb.append(" -> ").append(newName);
        }
        if (uniqueId != null) {
            sb.append(' ').append(uniqueId).append(' ').append(flags);
        }
        return sb.toString();
    }

}
