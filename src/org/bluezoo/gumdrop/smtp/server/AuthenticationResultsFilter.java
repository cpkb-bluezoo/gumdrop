/*
 * AuthenticationResultsFilter.java
 * Copyright (C) 2025, 2026 Chris Burdess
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

package org.bluezoo.gumdrop.smtp.server;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;

/**
 * Removes from a message passing through the {@code Authentication-Results}
 * header fields that name this host (RFC 8601 section 5), so that a sender
 * cannot supply verdicts that would be taken for its own. The message is
 * pushed in as it arrives; only a field that may be one of these is held,
 * and nothing after the header section.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
final class AuthenticationResultsFilter {

    private static final String NAME = "Authentication-Results";

    /** More of one field than this is not held to be examined. */
    private static final int MAX_FIELD = 8192;

    private final String authservId;
    private final ByteArrayOutputStream field = new ByteArrayOutputStream();
    private boolean atLineStart = true;
    private boolean inBody;
    // set when the field being read has outgrown the limit and been judged
    private boolean judged;
    private boolean dropping;

    AuthenticationResultsFilter(String authservId) {
        this.authservId = authservId;
    }

    /**
     * @param chunk the next part of the message
     * @return what of it, and of what was held, may be passed on
     */
    byte[] filter(byte[] chunk) {
        if (inBody) {
            return chunk;
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream(chunk.length);
        for (int i = 0; i < chunk.length; i++) {
            byte b = chunk[i];
            if (atLineStart && b != ' ' && b != '\t') {
                flush(out);
                if (b == '\r' || b == '\n') {
                    inBody = true;
                    out.write(chunk, i, chunk.length - i);
                    break;
                }
            }
            atLineStart = b == '\n';
            if (!judged) {
                field.write(b);
                int held = field.size();
                if (held <= NAME.length()
                        && Character.toLowerCase((char) b)
                                != Character.toLowerCase(NAME.charAt(held - 1))) {
                    // some other field: no need to hold it
                    judged = true;
                    emit(out);
                } else if (held >= MAX_FIELD) {
                    dropping = isOurs(field.toByteArray(), true);
                    judged = true;
                    emit(out);
                }
            } else if (!dropping) {
                out.write(b);
            }
        }
        return out.toByteArray();
    }

    /**
     * @return what is still held at the end of the message
     */
    byte[] end() {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        flush(out);
        return out.toByteArray();
    }

    // the field being held is complete
    private void flush(ByteArrayOutputStream out) {
        if (!judged && field.size() > 0) {
            dropping = isOurs(field.toByteArray(), false);
            emit(out);
        }
        judged = false;
        dropping = false;
    }

    private void emit(ByteArrayOutputStream out) {
        if (!dropping) {
            byte[] held = field.toByteArray();
            out.write(held, 0, held.length);
        }
        field.reset();
    }

    // cut: the field goes on, so an identifier not yet seen may be ours
    private boolean isOurs(byte[] bytes, boolean cut) {
        String text = new String(bytes, StandardCharsets.UTF_8);
        if (!text.regionMatches(true, 0, NAME, 0, NAME.length())) {
            return false;
        }
        int length = text.length();
        int i = NAME.length();
        while (i < length && (text.charAt(i) == ' ' || text.charAt(i) == '\t')) {
            i++;
        }
        if (i >= length || text.charAt(i) != ':') {
            return false;
        }
        i++;
        // skip white space and comments (RFC 5322 section 3.2.2)
        int depth = 0;
        while (i < length) {
            char c = text.charAt(i);
            if (depth > 0 && c == '\\') {
                i++;
            } else if (c == '(') {
                depth++;
            } else if (depth > 0 && c == ')') {
                depth--;
            } else if (depth == 0 && c > ' ') {
                break;
            }
            i++;
        }
        if (i >= length) {
            return cut;
        }
        boolean quoted = text.charAt(i) == '"';
        if (quoted) {
            i++;
        }
        int start = i;
        while (i < length) {
            char c = text.charAt(i);
            if (quoted ? c == '"' : c <= ' ' || c == ';' || c == '(') {
                break;
            }
            i++;
        }
        return text.substring(start, i).equalsIgnoreCase(authservId);
    }
}
