/*
 * QuicTlsAlertException.java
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

package org.bluezoo.gumdrop.quic.tls;

import java.io.IOException;

import org.bluezoo.gumdrop.tls.TlsProtocolError;

/**
 * A QUIC TLS handshake failure, with the TLS alert that the connection
 * close has to carry (RFC 9001 section 4.8).
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public final class QuicTlsAlertException extends IOException {

    private static final long serialVersionUID = 1L;

    private final int alert;

    QuicTlsAlertException(TlsProtocolError error) {
        super(error.toString());
        this.alert = error.getAlert().getCode();
    }

    /**
     * Returns the TLS alert code.
     *
     * @return the alert
     */
    public int getAlert() {
        return alert;
    }

}
