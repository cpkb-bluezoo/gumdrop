/*
 * InstructionStreamErrorTest.java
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

import java.nio.ByteBuffer;
import java.util.Arrays;

import org.junit.Test;

import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;

/**
 * Malformed instructions on the QPACK encoder and decoder streams are
 * reported, and are not mistaken for instructions that are still arriving.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public class InstructionStreamErrorTest {

    private static ByteBuffer bytes(int... values) {
        byte[] out = new byte[values.length];
        for (int i = 0; i < values.length; i++) {
            out[i] = (byte) values[i];
        }
        return ByteBuffer.wrap(out);
    }

    @Test
    public void testBadHuffmanStringIsReported() {
        Decoder decoder = new Decoder(4096);
        // Insert With Literal Name, Huffman name with zero padding
        decoder.feedEncoderStream(bytes(0x61, 0x00, 0x01, 'v'));
        assertNotNull(decoder.takeLastInstructionError());
    }

    @Test
    public void testIntegerOverflowOnEncoderStreamIsReported() {
        Decoder decoder = new Decoder(4096);
        decoder.feedEncoderStream(bytes(0x3f, 0xff, 0xff, 0xff, 0xff, 0xff,
                0xff, 0xff, 0xff, 0xff, 0xff, 0x01));
        assertNotNull(decoder.takeLastInstructionError());
    }

    @Test
    public void testInstructionTooLargeForTheTableIsReported() {
        Decoder decoder = new Decoder(4096);
        // Insert With Literal Name declaring a name of about 2 MiB
        decoder.feedEncoderStream(bytes(0x5f, 0xff, 0xff, 0x7f));
        decoder.feedEncoderStream(ByteBuffer.wrap(new byte[32768]));
        assertNotNull(decoder.takeLastInstructionError());
    }

    @Test
    public void testLargeInstructionArrivingInPiecesIsAccepted() {
        Decoder decoder = new Decoder(4096);
        decoder.setDynamicTableCapacity(4096);
        byte[] value = new byte[4000];
        Arrays.fill(value, (byte) 'a');
        ByteBuffer out = ByteBuffer.allocate(4100);
        EncoderStreamWriter.writeInsertWithLiteralName(out, new byte[] {'x'}, value);
        out.flip();
        while (out.hasRemaining()) {
            decoder.feedEncoderStream(bytes(out.get()));
        }
        assertNull(decoder.takeLastInstructionError());
    }

    @Test
    public void testIntegerOverflowOnDecoderStreamIsReported() {
        Encoder encoder = new Encoder(4096);
        encoder.feedDecoderStream(bytes(0xff, 0xff, 0xff, 0xff, 0xff, 0xff,
                0xff, 0xff, 0xff, 0xff, 0xff, 0x01));
        assertNotNull(encoder.takeLastInstructionError());
    }
}
