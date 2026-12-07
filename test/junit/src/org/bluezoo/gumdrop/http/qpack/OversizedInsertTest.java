/*
 * OversizedInsertTest.java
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

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;

/**
 * RFC 9204 section 3.2.2: inserting an entry larger than the dynamic table
 * capacity is an encoder stream error.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public class OversizedInsertTest {

    @Test
    public void testOversizedLiteralInsertIsAnError() {
        Decoder decoder = new Decoder(64);
        decoder.insertWithLiteralName(new byte[] {'n'}, new byte[32]);
        assertNotNull(decoder.takeLastInstructionError());
        // the rejected insert is not acknowledged
        assertEquals(0, decoder.takePendingInstructions().length);
    }

    @Test
    public void testOversizedNameReferenceInsertIsAnError() {
        Decoder decoder = new Decoder(64);
        // static index 0 is ":authority"
        decoder.insertWithNameReference(true, 0, new byte[32]);
        assertNotNull(decoder.takeLastInstructionError());
        assertEquals(0, decoder.takePendingInstructions().length);
    }

    @Test
    public void testEntryExactlyFillingTheTableIsAccepted() {
        Decoder decoder = new Decoder(64);
        // name 1 + value 31 + 32 overhead
        decoder.insertWithLiteralName(new byte[] {'n'}, new byte[31]);
        assertNull(decoder.takeLastInstructionError());
        assertEquals(1, decoder.takePendingInstructions().length);
    }
}
