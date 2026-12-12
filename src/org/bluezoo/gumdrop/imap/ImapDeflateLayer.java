/*
 * ImapDeflateLayer.java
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

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.util.zip.DataFormatException;
import java.util.zip.Deflater;
import java.util.zip.Inflater;

/**
 * RFC 4978 DEFLATE compression for IMAP connections: raw DEFLATE (RFC 1951),
 * with no zlib header.
 *
 * <p>Each transmitted command or response line is compressed independently
 * with {@link Deflater#SYNC_FLUSH} so peers can decode incrementally.
 *
 * <h3>Decompression is a push codec</h3>
 * <p>Compressed bytes are pushed in with {@link #inflate(ByteBuffer, Sink)}
 * and come out as a sequence of {@link Sink#inflated(ByteBuffer)} events,
 * each carrying at most one fixed-size buffer of plaintext. Nothing is
 * accumulated: however far the data expands, memory stays at the one
 * buffer, whose size is set when the layer is created. A few kilobytes of
 * compressed zeros can stand for gigabytes of plaintext, and arrive as
 * that many events, each the same size.
 *
 * <p>The sink follows the same contract as
 * {@link org.bluezoo.gumdrop.ByteStreamLexer#feed(ByteBuffer)}: it takes
 * what it can, and leaves the buffer's position at the start of any
 * incomplete token. The layer keeps those unconsumed bytes at the front of
 * the buffer for the next event. A token that fills the whole buffer
 * without the sink being able to take any of it ends the stream with a
 * {@link DataFormatException}, so the unconsumed tail is bounded too.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 * @see <a href="https://www.rfc-editor.org/rfc/rfc4978">RFC 4978</a>
 */
public final class ImapDeflateLayer {

    /**
     * Receives decompressed data as it is produced.
     */
    public interface Sink {

        /**
         * Offers decompressed bytes.
         *
         * <p>The buffer is in read mode and valid only for the duration of
         * the call. The sink consumes what it can and leaves the position
         * at the first byte it could not use yet, typically the start of
         * an incomplete token; those bytes are offered again, followed by
         * more, in the next event.
         *
         * @param plaintext the decompressed bytes
         * @return true to carry on, false to stop here; the compressed
         *         input not yet used is then left in its buffer, to be
         *         given to a later {@link ImapDeflateLayer#inflate} call
         */
        boolean inflated(ByteBuffer plaintext);
    }

    private static final int SCRATCH_SIZE = 8192;

    /** Bytes of plaintext handed over at a time, above the pending tail. */
    private static final int CHUNK_SIZE = 8192;

    private final Deflater deflater;
    private final Inflater inflater;
    private final byte[] scratch = new byte[SCRATCH_SIZE];

    /**
     * Holds plaintext on its way to the sink, in write mode between calls,
     * with any bytes the sink has not yet consumed at the front.
     */
    private final ByteBuffer pending;

    /**
     * Creates a new DEFLATE layer for one IMAP connection, able to hold an
     * incomplete token of up to {@value #CHUNK_SIZE} bytes.
     */
    public ImapDeflateLayer() {
        this(CHUNK_SIZE);
    }

    /**
     * Creates a new DEFLATE layer for one IMAP connection.
     *
     * @param maxPending the longest incomplete token, in bytes, that the
     *        sink may leave unconsumed; the lexer's token limit
     */
    public ImapDeflateLayer(int maxPending) {
        if (maxPending < 1) {
            throw new IllegalArgumentException("maxPending " + maxPending);
        }
        deflater = new Deflater(Deflater.DEFAULT_COMPRESSION, true);
        inflater = new Inflater(true);
        pending = ByteBuffer.allocate(maxPending + CHUNK_SIZE);
    }

    /**
     * Compresses a single IMAP frame (typically one line including CRLF)
     * and flushes with SYNC_FLUSH.
     *
     * @param plaintext uncompressed wire bytes
     * @return compressed bytes to send on the connection
     */
    public byte[] compressAndFlush(byte[] plaintext) {
        deflater.setInput(plaintext);
        ByteArrayOutputStream out =
                new ByteArrayOutputStream(plaintext.length + 64);
        // Until the output is not filled: taking the input does not mean
        // all that it makes has been written
        int count;
        do {
            count = deflater.deflate(scratch, 0, scratch.length, Deflater.SYNC_FLUSH);
            out.write(scratch, 0, count);
        } while (count == scratch.length);
        return out.toByteArray();
    }

    /**
     * Decompresses bytes read from the connection, pushing the plaintext to
     * {@code sink} as it is produced.
     *
     * <p>All of {@code compressed} is consumed unless the sink stops early.
     * Then the caller keeps what is left and passes it, or an empty buffer
     * if nothing is left, to a later call to get the rest of the output.
     *
     * @param compressed incoming compressed data (may be partial); may be
     *        empty, or null to do nothing
     * @param sink receives the decompressed data
     * @throws DataFormatException if the stream is corrupt, ends (RFC 4978
     *         streams are never finished), asks for a dictionary, or leaves
     *         more unconsumed than the layer was created to hold
     */
    public void inflate(ByteBuffer compressed, Sink sink)
            throws DataFormatException {
        if (compressed == null) {
            return;
        }
        inflater.setInput(compressed);
        while (true) {
            if (!pending.hasRemaining()) {
                throw new DataFormatException(
                        "inflated data left unconsumed exceeds "
                        + pending.capacity() + " bytes");
            }
            int count = inflater.inflate(pending);
            if (count > 0) {
                pending.flip();
                boolean more = sink.inflated(pending);
                pending.compact();
                if (!more) {
                    return;
                }
            } else if (inflater.finished()) {
                throw new DataFormatException("deflate stream ended");
            } else if (inflater.needsDictionary()) {
                throw new DataFormatException("deflate stream needs a dictionary");
            } else if (inflater.needsInput()) {
                return;
            } else {
                throw new DataFormatException("deflate stream stalled");
            }
        }
    }

    /**
     * Releases native zlib resources.
     */
    public void close() {
        deflater.end();
        inflater.end();
    }
}
