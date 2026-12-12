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

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.util.zip.DataFormatException;

/**
 * Test helper: an {@link ImapDeflateLayer.Sink} that takes every inflated
 * byte and collects it, for tests whose input and output are both small.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
final class InflatedBytes implements ImapDeflateLayer.Sink {

    private final ByteArrayOutputStream collected = new ByteArrayOutputStream();

    @Override
    public boolean inflated(ByteBuffer plaintext) {
        byte[] chunk = new byte[plaintext.remaining()];
        plaintext.get(chunk);
        collected.write(chunk, 0, chunk.length);
        return true;
    }

    /**
     * Inflates {@code compressed} through {@code layer} and returns all the
     * plaintext it produced.
     */
    static byte[] of(ImapDeflateLayer layer, ByteBuffer compressed)
            throws DataFormatException {
        InflatedBytes sink = new InflatedBytes();
        layer.inflate(compressed, sink);
        return sink.collected.toByteArray();
    }
}
