/*
 * ImapDeflateLayerTest.java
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

package org.bluezoo.gumdrop.imap;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.zip.DataFormatException;
import java.util.zip.Deflater;

import org.junit.Test;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.*;

/**
 * Unit tests for {@link ImapDeflateLayer}.
  * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public class ImapDeflateLayerTest {

    @Test
    public void testRoundTripSingleLine() throws DataFormatException {
        ImapDeflateLayer client = new ImapDeflateLayer();
        ImapDeflateLayer server = new ImapDeflateLayer();
        byte[] plain = "a001 NOOP\r\n".getBytes(StandardCharsets.US_ASCII);
        byte[] onWire = client.compressAndFlush(plain);
        byte[] decoded = InflatedBytes.of(server, ByteBuffer.wrap(onWire));
        assertArrayEquals(plain, decoded);
        client.close();
        server.close();
    }

    @Test
    public void testRoundTripMultipleLines() throws DataFormatException {
        ImapDeflateLayer enc = new ImapDeflateLayer();
        ImapDeflateLayer dec = new ImapDeflateLayer();
        String[] lines = {
            "tag1 OK DEFLATE active\r\n",
            "* CAPABILITY IMAP4rev2\r\n",
            "tag2 OK NOOP completed\r\n"
        };
        for (String line : lines) {
            byte[] plain = line.getBytes(StandardCharsets.US_ASCII);
            byte[] wire = enc.compressAndFlush(plain);
            byte[] out = InflatedBytes.of(dec, ByteBuffer.wrap(wire));
            assertEquals(line, new String(out, StandardCharsets.US_ASCII));
        }
        enc.close();
        dec.close();
    }

    /** Deflates {@code data} as one raw sync-flushed stream. */
    private static byte[] deflate(byte[] data, boolean finish) {
        Deflater d = new Deflater(Deflater.DEFAULT_COMPRESSION, true);
        d.setInput(data);
        if (finish) {
            d.finish();
        }
        byte[] buf = new byte[data.length / 100 + 1024];
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        int mode = finish ? Deflater.NO_FLUSH : Deflater.SYNC_FLUSH;
        while (true) {
            int n = d.deflate(buf, 0, buf.length, mode);
            if (n > 0) {
                out.write(buf, 0, n);
            }
            if (finish ? d.finished() : (n < buf.length && d.needsInput())) {
                break;
            }
        }
        d.end();
        return out.toByteArray();
    }

    /** Takes only whole CRLF-terminated lines, as the lexer takes tokens. */
    private static final class LineSink implements ImapDeflateLayer.Sink {
        final java.util.List<String> lines = new java.util.ArrayList<String>();
        int largestChunk;
        int calls;
        boolean keepGoing = true;

        @Override
        public boolean inflated(ByteBuffer plaintext) {
            calls++;
            largestChunk = Math.max(largestChunk, plaintext.remaining());
            int start = plaintext.position();
            for (int i = plaintext.position(); i + 1 < plaintext.limit(); i++) {
                if (plaintext.get(i) == '\r' && plaintext.get(i + 1) == '\n') {
                    byte[] b = new byte[i - start];
                    for (int k = 0; k < b.length; k++) {
                        b[k] = plaintext.get(start + k);
                    }
                    lines.add(new String(b, StandardCharsets.US_ASCII));
                    start = i + 2;
                    i++;
                }
            }
            plaintext.position(start);
            return keepGoing;
        }
    }

    @Test(timeout = 60000)
    public void aDecompressionBombIsDeliveredInBoundedChunks()
            throws DataFormatException {
        // 256 MiB of zero bytes deflates to a few hundred KiB.
        byte[] zeros = new byte[1 << 20];
        Deflater d = new Deflater(Deflater.BEST_COMPRESSION, true);
        java.io.ByteArrayOutputStream wire = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[65536];
        for (int i = 0; i < 256; i++) {
            d.setInput(zeros);
            while (!d.needsInput()) {
                int n = d.deflate(buf, 0, buf.length, Deflater.NO_FLUSH);
                wire.write(buf, 0, n);
            }
        }
        int n;
        while ((n = d.deflate(buf, 0, buf.length, Deflater.SYNC_FLUSH)) > 0) {
            wire.write(buf, 0, n);
            if (n < buf.length) {
                break;
            }
        }
        d.end();

        final long[] total = new long[1];
        final int[] largest = new int[1];
        ImapDeflateLayer layer = new ImapDeflateLayer();
        layer.inflate(ByteBuffer.wrap(wire.toByteArray()),
                new ImapDeflateLayer.Sink() {
            @Override
            public boolean inflated(ByteBuffer plaintext) {
                total[0] += plaintext.remaining();
                largest[0] = Math.max(largest[0], plaintext.remaining());
                plaintext.position(plaintext.limit());
                return true;
            }
        });
        layer.close();
        assertEquals(256L << 20, total[0]);
        assertTrue("one chunk held " + largest[0] + " bytes",
                largest[0] <= 32 * 1024);
    }

    @Test(timeout = 10000)
    public void aStreamThatEndsIsRefusedNotSpunOn() throws Exception {
        // A final block, then one more byte. The inflater reports no
        // output, finished and not wanting input: the case that used to
        // loop for ever.
        byte[] ended = deflate("a1 NOOP\r\n".getBytes(StandardCharsets.US_ASCII), true);
        byte[] wire = new byte[ended.length + 1];
        System.arraycopy(ended, 0, wire, 0, ended.length);
        wire[ended.length] = 0x03;
        ImapDeflateLayer layer = new ImapDeflateLayer();
        try {
            InflatedBytes.of(layer, ByteBuffer.wrap(wire));
            fail("expected DataFormatException");
        } catch (DataFormatException e) {
            assertNotNull(e.getMessage());
        } finally {
            layer.close();
        }
    }

    @Test(timeout = 10000)
    public void aStreamNeedingADictionaryIsRefused() throws Exception {
        // zlib header with FDICT set (0x78 0xBB), then a dictionary id.
        byte[] wire = new byte[] { 0x78, (byte) 0xBB, 0, 0, 0, 1, 3, 0 };
        ImapDeflateLayer layer = new ImapDeflateLayer();
        try {
            InflatedBytes.of(layer, ByteBuffer.wrap(wire));
            fail("expected DataFormatException");
        } catch (DataFormatException e) {
            assertNotNull(e.getMessage());
        } finally {
            layer.close();
        }
    }

    @Test
    public void aLineSplitAcrossChunksSurvivesAnyByteSplit() throws Exception {
        ImapDeflateLayer sender = new ImapDeflateLayer();
        ImapDeflateLayer receiver = new ImapDeflateLayer();
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < 40; i++) {
            text.append("a").append(i).append(" SELECT folder-number-").append(i)
                    .append("\r\n");
        }
        byte[] wire = sender.compressAndFlush(
                text.toString().getBytes(StandardCharsets.US_ASCII));
        LineSink sink = new LineSink();
        for (int i = 0; i < wire.length; i++) {
            receiver.inflate(ByteBuffer.wrap(wire, i, 1), sink);
        }
        assertEquals(40, sink.lines.size());
        assertEquals("a0 SELECT folder-number-0", sink.lines.get(0));
        assertEquals("a39 SELECT folder-number-39", sink.lines.get(39));
        sender.close();
        receiver.close();
    }

    @Test
    public void aLineLongerThanTheBufferFailsInsteadOfGrowing() throws Exception {
        ImapDeflateLayer sender = new ImapDeflateLayer();
        ImapDeflateLayer receiver = new ImapDeflateLayer(100);
        byte[] longLine = new byte[100000];
        java.util.Arrays.fill(longLine, (byte) 'x');
        byte[] wire = sender.compressAndFlush(longLine);
        try {
            receiver.inflate(ByteBuffer.wrap(wire), new LineSink());
            fail("expected DataFormatException");
        } catch (DataFormatException e) {
            assertNotNull(e.getMessage());
        } finally {
            sender.close();
            receiver.close();
        }
    }

    @Test
    public void aSinkThatStopsLeavesTheRestOfTheInput() throws Exception {
        ImapDeflateLayer sender = new ImapDeflateLayer();
        ImapDeflateLayer receiver = new ImapDeflateLayer();
        byte[] wire = sender.compressAndFlush(new byte[1 << 20]);
        LineSink sink = new LineSink();
        sink.keepGoing = false;
        ByteBuffer in = ByteBuffer.wrap(wire);
        receiver.inflate(in, sink);
        assertEquals("the sink is not offered more once it has stopped",
                1, sink.calls);
        assertTrue("what is left of the input is kept", in.hasRemaining());
        sender.close();
        receiver.close();
    }

    @Test(timeout = 10000)
    public void aFrameIsCompressedWholeHoweverLargeItComesOut() throws Exception {
        // incompressible, so it comes out larger than any one output buffer
        byte[] plain = new byte[100000];
        new java.util.Random(1).nextBytes(plain);
        ImapDeflateLayer sender = new ImapDeflateLayer();
        ImapDeflateLayer receiver = new ImapDeflateLayer();
        try {
            byte[] wire = sender.compressAndFlush(plain);
            assertArrayEquals(plain, InflatedBytes.of(receiver, ByteBuffer.wrap(wire)));
        } finally {
            sender.close();
            receiver.close();
        }
    }

}
