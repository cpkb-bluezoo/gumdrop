/*
 * DecoderFieldSectionLimitTest.java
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
import java.nio.ByteBuffer;
import java.util.Arrays;

import org.bluezoo.gumdrop.http.HeaderFieldHandler;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.fail;

/**
 * The field section size limit applies while decoding, so that short
 * references to a large table entry cannot expand without bound.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public class DecoderFieldSectionLimitTest {

    private static final class Counter implements HeaderFieldHandler {
        int count;

        @Override
        public void field(ByteBuffer name, ByteBuffer value) {
            count++;
        }
    }

    private static Decoder decoderWithLargeEntry() {
        Decoder decoder = new Decoder(4096);
        decoder.setDynamicTableCapacity(4096);
        byte[] value = new byte[3000];
        Arrays.fill(value, (byte) 'a');
        decoder.insertWithLiteralName(new byte[] {'x'}, value);
        decoder.takePendingInstructions();
        return decoder;
    }

    // Required Insert Count 1, Base 1, then n references to the one entry
    private static ByteBuffer references(int n) {
        byte[] block = new byte[2 + n];
        block[0] = 0x02;
        Arrays.fill(block, 2, block.length, (byte) 0x80);
        return ByteBuffer.wrap(block);
    }

    @Test
    public void testDecodingStopsAtTheLimit() {
        Decoder decoder = decoderWithLargeEntry();
        Counter counter = new Counter();
        try {
            decoder.decode(0L, references(1000), counter, 8192L);
            fail("expected FieldSectionTooLargeException");
        } catch (ProtocolException e) {
            assertEquals(FieldSectionTooLargeException.class, e.getClass());
        }
        assertEquals(2, counter.count);
        // an abandoned section is not acknowledged
        assertEquals(0, decoder.takePendingInstructions().length);
    }

    @Test
    public void testSectionExactlyAtTheLimitIsDecoded() throws ProtocolException {
        Decoder decoder = decoderWithLargeEntry();
        Counter counter = new Counter();
        // each field counts name + value + 32 (RFC 9114 section 4.2.2)
        decoder.decode(0L, references(2), counter, 2L * (1 + 3000 + 32));
        assertEquals(2, counter.count);
    }
}
