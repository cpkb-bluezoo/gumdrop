/*
 * MboxMessageDescriptor.java
 * Copyright (C) 2025 Chris Burdess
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

package org.bluezoo.gumdrop.mailbox.mbox;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

import org.junit.Test;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;

/**
 * The unescaping of an mbox message, whatever the size of the pieces it is
 * fed in and the room it is written to.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public class FromLineTransformTest {

    private static byte[] bytes(String s) {
        return s.getBytes(StandardCharsets.ISO_8859_1);
    }

    /** The whole message at once, as the code this replaced did it. */
    private static byte[] reference(byte[] content) {
        int headerEnd = -1;
        for (int i = 0; i < content.length - 1 && headerEnd < 0; i++) {
            if (content[i] == '\n') {
                int next = i + 1;
                if (next < content.length && content[next] == '\r') {
                    next++;
                }
                if (next < content.length && content[next] == '\n') {
                    headerEnd = next + 1;
                }
            }
        }
        if (headerEnd < 0 || headerEnd >= content.length) {
            return content;
        }
        byte[] prefix = bytes(">From ");
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(content, 0, headerEnd);
        boolean atLineStart = true;
        int i = headerEnd;
        while (i < content.length) {
            boolean match = atLineStart && i + prefix.length <= content.length;
            for (int j = 0; match && j < prefix.length; j++) {
                match = content[i + j] == prefix[j];
            }
            if (match) {
                out.write(prefix, 1, prefix.length - 1);
                i += prefix.length;
                atLineStart = false;
                continue;
            }
            out.write(content[i]);
            atLineStart = content[i] == '\n';
            i++;
        }
        return out.toByteArray();
    }

    /** The whole message at once, as the code this replaced did it. */
    private static byte[] escapeReference(byte[] content) {
        int headerEnd = -1;
        for (int i = 0; i < content.length - 1 && headerEnd < 0; i++) {
            if (content[i] == '\n') {
                int next = i + 1;
                if (next < content.length && content[next] == '\r') {
                    next++;
                }
                if (next < content.length && content[next] == '\n') {
                    headerEnd = next + 1;
                }
            }
        }
        if (headerEnd < 0 || headerEnd >= content.length) {
            return content;
        }
        byte[] prefix = bytes("From ");
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(content, 0, headerEnd);
        boolean atLineStart = true;
        int i = headerEnd;
        while (i < content.length) {
            boolean match = atLineStart && i + prefix.length <= content.length;
            for (int j = 0; match && j < prefix.length; j++) {
                match = content[i + j] == prefix[j];
            }
            if (match) {
                out.write('>');
                out.write(prefix, 0, prefix.length);
                i += prefix.length;
                atLineStart = false;
                continue;
            }
            out.write(content[i]);
            atLineStart = content[i] == '\n';
            i++;
        }
        return out.toByteArray();
    }

    private static byte[] run(byte[] content, int piece, int room) {
        return run(FromLineTransform.unescaping(), content, piece, room);
    }

    private static byte[] run(FromLineTransform u, byte[] content, int piece, int room) {
        ByteArrayOutputStream result = new ByteArrayOutputStream();
        ByteBuffer out = ByteBuffer.allocate(room);
        int off = 0;
        while (off < content.length) {
            ByteBuffer in = ByteBuffer.wrap(content, off, Math.min(piece, content.length - off));
            off += in.remaining();
            while (true) {
                u.receive(in, out);
                out.flip();
                result.write(out.array(), 0, out.limit());
                out.clear();
                if (!in.hasRemaining()) {
                    break;
                }
            }
        }
        boolean more = true;
        while (more) {
            more = !u.finish(out);
            out.flip();
            result.write(out.array(), 0, out.limit());
            out.clear();
        }
        return result.toByteArray();
    }

    private void check(String message) {
        byte[] content = bytes(message);
        byte[] expected = reference(content);
        for (int piece = 1; piece <= content.length + 1; piece++) {
            for (int room = 1; room <= 8; room += 3) {
                assertArrayEquals("piece " + piece + " room " + room, expected, run(content, piece, room));
            }
        }
    }

    private void checkEscaping(String message) {
        byte[] content = bytes(message);
        byte[] expected = escapeReference(content);
        for (int piece = 1; piece <= content.length + 1; piece++) {
            for (int room = 1; room <= 8; room += 3) {
                assertArrayEquals("escaping, piece " + piece + " room " + room, expected,
                        run(FromLineTransform.escaping(), content, piece, room));
            }
        }
    }

    @Test
    public void aFromLineInTheBodyIsEscaped() {
        checkEscaping("Subject: s\r\n\r\nhello\r\nFrom me\r\nbye\r\n");
    }

    @Test
    public void aFromLineInTheHeaderIsLeftAlone() {
        checkEscaping("Subject: s\r\nFrom x\r\n\r\nbody\r\n");
    }

    @Test
    public void escapingLookAlikes() {
        checkEscaping("S: s\n\nFrom me\nFrom\nFromage\n From x\n>From y\nFrom ");
    }

    @Test
    public void escapingThenUnescapingGivesTheMessageBack() {
        byte[] content = bytes("S: s\r\n\r\nFrom a\r\nplain\r\nFrom b\r\nFrom ");
        byte[] stored = run(FromLineTransform.escaping(), content, 3, 5);
        assertArrayEquals(content, run(FromLineTransform.unescaping(), stored, 4, 8));
    }

    @Test
    public void anEscapedLineInTheBodyIsRestored() {
        check("Subject: s\r\n\r\nhello\r\n>From me\r\nbye\r\n");
    }

    @Test
    public void anEscapedLineInTheHeaderIsLeftAlone() {
        check("Subject: s\r\n>From x\r\n\r\nbody\r\n");
    }

    @Test
    public void lineFeedOnlyMessages() {
        check("Subject: s\n\n>From me\n>>From you\n>From\n>Frog\n>From ");
    }

    @Test
    public void lookAlikesAreNotChanged() {
        check("S: s\r\n\r\n>Fro\r\n>Fromx\r\n x>From a\r\n>>From b\r\n>From");
    }

    @Test
    public void noBlankLine() {
        check("Subject: only headers\r\n>From x\r\n");
    }

    @Test
    public void emptyMessage() {
        check("");
    }

    @Test
    public void aHeaderEndedByAnLfCrLf() {
        check("A: b\n\r\n>From x\r\n");
    }

    @Test
    public void bodyStartIsWhereTheBlankLineEnds() {
        FromLineTransform u = FromLineTransform.unescaping();
        ByteBuffer in = ByteBuffer.wrap(bytes("A: b\r\n\r\n>From x\r\n"));
        ByteBuffer out = ByteBuffer.allocate(64);
        u.receive(in, out);
        u.finish(out);
        assertEquals(8L, u.bodyStart());
        assertEquals(out.position(), u.produced());
    }
}
