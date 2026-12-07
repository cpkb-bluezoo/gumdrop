/*
 * FieldSectionTooLargeException.java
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

package org.bluezoo.gumdrop.http.qpack;

import java.net.ProtocolException;

/**
 * A field section expanded beyond the size the receiver will accept
 * (RFC 9114 section 4.2.2). The section was not acknowledged: the stream
 * must be abandoned with a Stream Cancellation (RFC 9204 section 4.4.2).
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public final class FieldSectionTooLargeException extends ProtocolException {

    private static final long serialVersionUID = 1L;

    FieldSectionTooLargeException(long limit) {
        super("QPACK field section is larger than " + limit + " octets");
    }
}
