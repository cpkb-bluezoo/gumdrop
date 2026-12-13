/*
 * LdapFilterEncoder.java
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

package org.bluezoo.gumdrop.ldap.client;

import org.bluezoo.gumdrop.asn1.BerEncoder;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.text.MessageFormat;

/**
 * Encodes the string form of a search filter (RFC 4515) as its BER form
 * (RFC 4511 section 4.5.1.7), in one pass over the string.
 *
 * <p>The parentheses around the outermost filter may be left out. Anything
 * else that is not a filter is rejected rather than guessed at.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
final class LdapFilterEncoder {

    private static final int MAX_NESTING = 64;

    private final BerEncoder encoder;
    private final String filter;
    private int pos;

    private LdapFilterEncoder(BerEncoder encoder, String filter) {
        this.encoder = encoder;
        this.filter = filter;
    }

    /**
     * Writes a filter.
     *
     * @throws IllegalArgumentException if the string is not a filter
     */
    static void encode(BerEncoder encoder, String filter) {
        LdapFilterEncoder parser = new LdapFilterEncoder(encoder, filter.trim());
        if (parser.filter.startsWith("(")) {
            parser.filter(0);
        } else {
            parser.item();
        }
        if (parser.pos != parser.filter.length()) {
            throw parser.malformed();
        }
    }

    private void filter(int depth) {
        if (depth >= MAX_NESTING || !accept('(')) {
            throw malformed();
        }
        if (accept('&')) {
            list(0, depth);
        } else if (accept('|')) {
            list(1, depth);
        } else if (accept('!')) {
            encoder.beginContext(2, true);
            skipSpaces();
            filter(depth + 1);
            skipSpaces();
            encoder.endContext();
        } else {
            item();
        }
        if (!accept(')')) {
            throw malformed();
        }
    }

    // RFC 4526: an empty AND is true and an empty OR is false
    private void list(int tag, int depth) {
        encoder.beginContext(tag, true);
        skipSpaces();
        while (pos < filter.length() && filter.charAt(pos) == '(') {
            filter(depth + 1);
            skipSpaces();
        }
        encoder.endContext();
    }

    // Attribute descriptions cannot contain "=", so the first one is the
    // operator, or the end of it
    private void item() {
        int end = filter.indexOf(')', pos);
        if (end < 0) {
            end = filter.length();
        }
        int equals = filter.indexOf('=', pos);
        if (equals <= pos || equals >= end) {
            throw malformed();
        }
        char before = filter.charAt(equals - 1);
        int valueStart = equals + 1;
        if (before == '~') {
            assertion(8, attribute(pos, equals - 1), value(valueStart, end));
        } else if (before == '>') {
            assertion(5, attribute(pos, equals - 1), value(valueStart, end));
        } else if (before == '<') {
            assertion(6, attribute(pos, equals - 1), value(valueStart, end));
        } else if (before == ':') {
            extensible(filter.substring(pos, equals - 1), value(valueStart, end));
        } else {
            String attribute = attribute(pos, equals);
            int star = filter.indexOf('*', valueStart);
            if (star < 0 || star >= end) {
                assertion(3, attribute, value(valueStart, end));
            } else if (end == valueStart + 1) {
                encoder.writeContext(7, attribute.getBytes(StandardCharsets.UTF_8));
            } else {
                substrings(attribute, valueStart, end);
            }
        }
        pos = end;
    }

    private void assertion(int tag, String attribute, byte[] value) {
        encoder.beginContext(tag, true);
        encoder.writeOctetString(attribute);
        encoder.writeOctetString(value);
        encoder.endContext();
    }

    private void substrings(String attribute, int start, int end) {
        encoder.beginContext(4, true);
        encoder.writeOctetString(attribute);
        encoder.beginSequence();
        boolean initial = true;
        boolean any = false;
        while (true) {
            int star = filter.indexOf('*', start);
            boolean last = star < 0 || star >= end;
            byte[] part = value(start, last ? end : star);
            if (part.length > 0) {
                // initial [0], any [1], final [2]
                encoder.writeContext(initial ? 0 : last ? 2 : 1, part);
                any = true;
            }
            if (last) {
                break;
            }
            initial = false;
            start = star + 1;
        }
        if (!any) {
            throw malformed();
        }
        encoder.endSequence();
        encoder.endContext();
    }

    // [attr] [":dn"] [":" matchingRule], then ":=" value
    private void extensible(String left, byte[] value) {
        int colon = left.indexOf(':');
        String attribute = (colon < 0 ? left : left.substring(0, colon)).trim();
        String matchingRule = null;
        boolean dnAttributes = false;
        while (colon >= 0) {
            int next = left.indexOf(':', colon + 1);
            String part = left.substring(colon + 1, next < 0 ? left.length() : next).trim();
            if (!dnAttributes && matchingRule == null && "dn".equalsIgnoreCase(part)) {
                dnAttributes = true;
            } else if (matchingRule == null && !part.isEmpty()) {
                matchingRule = part;
            } else {
                throw malformed();
            }
            colon = next;
        }
        if (attribute.isEmpty() && matchingRule == null) {
            throw malformed();
        }
        encoder.beginContext(9, true);
        if (matchingRule != null) {
            encoder.writeContext(1, matchingRule.getBytes(StandardCharsets.UTF_8));
        }
        if (!attribute.isEmpty()) {
            encoder.writeContext(2, attribute.getBytes(StandardCharsets.UTF_8));
        }
        encoder.writeContext(3, value);
        if (dnAttributes) {
            encoder.writeContext(4, new byte[] { (byte) 0xFF });
        }
        encoder.endContext();
    }

    private String attribute(int start, int end) {
        String attribute = filter.substring(start, end).trim();
        if (attribute.isEmpty() || attribute.indexOf('(') >= 0
                || attribute.indexOf('*') >= 0 || attribute.indexOf('\\') >= 0) {
            throw malformed();
        }
        return attribute;
    }

    /** The octets of a value: its text in UTF-8, with "\xx" escapes decoded. */
    private byte[] value(int start, int end) {
        ByteArrayOutputStream octets = new ByteArrayOutputStream(end - start);
        int literal = start;
        int i = start;
        while (i < end) {
            char c = filter.charAt(i);
            if (c == '\\') {
                append(octets, literal, i);
                int high = i + 2 < end ? Character.digit(filter.charAt(i + 1), 16) : -1;
                int low = high < 0 ? -1 : Character.digit(filter.charAt(i + 2), 16);
                if (low < 0) {
                    throw malformed();
                }
                octets.write((high << 4) | low);
                i += 3;
                literal = i;
            } else if (c == '(' || c == '*' || c == 0) {
                throw malformed();
            } else {
                i++;
            }
        }
        append(octets, literal, end);
        return octets.toByteArray();
    }

    private void append(ByteArrayOutputStream octets, int start, int end) {
        byte[] bytes = filter.substring(start, end).getBytes(StandardCharsets.UTF_8);
        octets.write(bytes, 0, bytes.length);
    }

    private boolean accept(char c) {
        if (pos < filter.length() && filter.charAt(pos) == c) {
            pos++;
            return true;
        }
        return false;
    }

    private void skipSpaces() {
        while (pos < filter.length() && filter.charAt(pos) == ' ') {
            pos++;
        }
    }

    private IllegalArgumentException malformed() {
        return new IllegalArgumentException(MessageFormat.format(
                LdapClientProtocolHandler.L10N.getString("err.invalid_filter"), filter));
    }

}
