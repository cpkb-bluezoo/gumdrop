/*
 * QuicTransportFactoryMigrationTest.java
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
 * along with gumdrop.
 * If not, see <http://www.gnu.org/licenses/>.
 */

package org.bluezoo.gumdrop.quic;

import org.junit.Test;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Whether the transport parameters a factory builds ask the peer not to
 * migrate (RFC 9000 section 18.2).
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public class QuicTransportFactoryMigrationTest {

    @Test
    public void disableActiveMigrationIsSentOnlyWhenAsked() {
        QuicTransportFactory factory = new QuicTransportFactory();
        byte[] scid = new byte[8];
        assertFalse(factory.buildTransportParameters(scid).isDisableActiveMigration());
        factory.setDisableActiveMigration(true);
        assertTrue(factory.buildTransportParameters(scid).isDisableActiveMigration());
    }
}
