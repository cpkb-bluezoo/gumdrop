/*
 * EncoderOutstandingSectionsTest.java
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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;

import org.bluezoo.gumdrop.http.Header;
import org.junit.Test;

/**
 * Tests the encoder's record of field sections the peer has yet to
 * acknowledge (RFC 9204 section 2.1).
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public class EncoderOutstandingSectionsTest {

    /** Encodes one field and returns the section. */
    private static ByteBuffer encode(Encoder encoder, ByteBuffer instructions,
            long streamId, String name, String value) {
        List<Header> fields = new ArrayList<Header>();
        fields.add(new Header(name, value));
        ByteBuffer section = ByteBuffer.allocate(256);
        encoder.encode(section, instructions, streamId, fields);
        section.flip();
        return section;
    }

    /** An encoder whose one table entry the peer is known to have. */
    private static Encoder primed(int capacity) {
        Encoder encoder = new Encoder(capacity);
        encode(encoder, ByteBuffer.allocate(256), 0, "x-name", "a");
        encoder.insertCountIncrement(1);
        assertNull(encoder.takeLastInstructionError());
        return encoder;
    }

    @Test
    public void everySectionOfAStreamCanBeAcknowledged() {
        Encoder encoder = primed(4096);
        // headers, then trailers
        encode(encoder, ByteBuffer.allocate(256), 4, "x-name", "a");
        encode(encoder, ByteBuffer.allocate(256), 4, "x-name", "a");
        encoder.sectionAcknowledgment(4);
        encoder.sectionAcknowledgment(4);
        assertNull(encoder.takeLastInstructionError());
        encoder.sectionAcknowledgment(4);
        assertTrue(encoder.takeLastInstructionError() != null);
    }

    @Test
    public void theTableIsNotUsedWhileTooManySectionsAreUnacknowledged() {
        Encoder encoder = primed(4096);
        ByteBuffer section = null;
        for (int i = 1; i <= 2000; i++) {
            section = encode(encoder, ByteBuffer.allocate(256), i * 4L, "x-name", "a");
        }
        // Required Insert Count 0: nothing to acknowledge
        assertEquals(0, section.get(0));
        encoder.sectionAcknowledgment(4);
        section = encode(encoder, ByteBuffer.allocate(256), 9000, "x-name", "a");
        assertTrue("room again", section.get(0) != 0);
    }

    @Test
    public void anEntryReferencedForItsNameIsNotEvicted() {
        // room for two of these entries and no more
        Encoder encoder = primed(90);
        encode(encoder, ByteBuffer.allocate(256), 4, "x-name", "b");
        ByteBuffer instructions = ByteBuffer.allocate(256);
        encode(encoder, instructions, 8, "x-other", "c");
        assertEquals("inserting would evict an entry in use", 0, instructions.position());
    }
}
