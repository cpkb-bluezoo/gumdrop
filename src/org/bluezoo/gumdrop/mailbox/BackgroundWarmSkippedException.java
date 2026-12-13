/*
 * BackgroundWarmSkippedException.java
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

import java.io.IOException;

/**
 * Normal completion signal for a background index-warming job that chose
 * not to open a mailbox because another session already holds it open
 * (issue #163). Not an error; {@link org.bluezoo.gumdrop.mailbox.index.MailboxIndexer}
 * treats this as success with no client-visible failure.
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public final class BackgroundWarmSkippedException extends IOException {

    private static final long serialVersionUID = 1L;

    public BackgroundWarmSkippedException(String message) {
        super(message);
    }
}
