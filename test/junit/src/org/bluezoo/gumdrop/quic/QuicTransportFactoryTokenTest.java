/*
 * QuicTransportFactoryTokenTest.java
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

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.Test;

import org.bluezoo.gumdrop.testsupport.memfs.MemoryFileSystem;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * The key a factory seals address validation tokens with.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public class QuicTransportFactoryTokenTest {

    private final MemoryFileSystem memFs = MemoryFileSystem.create();

    private Path file(byte[] content) throws Exception {
        Path path = memFs.getPath("token.key");
        Files.write(path, content);
        return path;
    }

    private static byte[] key() {
        byte[] key = new byte[32];
        for (int i = 0; i < key.length; i++) {
            key[i] = (byte) i;
        }
        return key;
    }

    @Test
    public void keyIsReadRawOrAsHex() throws Exception {
        QuicTransportFactory raw = new QuicTransportFactory();
        raw.setAddressTokenKeyFile(file(key()));
        assertArrayEquals(key(), raw.getAddressTokenKey());

        QuicTransportFactory hex = new QuicTransportFactory();
        hex.setAddressTokenKeyFile(file(
                "000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f\n"
                        .getBytes(StandardCharsets.US_ASCII)));
        assertArrayEquals(key(), hex.getAddressTokenKey());
    }

    @Test
    public void keyOfTheWrongLengthIsRefused() throws Exception {
        try {
            new QuicTransportFactory().setAddressTokenKey(new byte[16]);
            fail("expected IllegalArgumentException");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("32"));
        }
    }
}
