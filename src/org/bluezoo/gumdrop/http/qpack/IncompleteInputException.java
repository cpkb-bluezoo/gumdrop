/*
 * IncompleteInputException.java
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
 * The input ended part way through a value. On an instruction stream, which
 * has no length framing, this means "wait for more"; any other
 * {@link ProtocolException} means the input is malformed.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
final class IncompleteInputException extends ProtocolException {

    private static final long serialVersionUID = 1L;

    IncompleteInputException(String message) {
        super(message);
    }
}
