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

package org.bluezoo.gumdrop.mailbox;

import java.util.HashMap;
import java.util.Map;

/**
 * An IMAP mailbox name pattern (RFC 9051 section 6.3.9): {@code *} matches
 * any run of characters, including the hierarchy delimiter, and {@code %}
 * matches any run that does not contain it. Other characters match
 * themselves, ignoring case.
 *
 * <p>A pattern is compiled once and then matched against any number of
 * names. Matching reads each character of a name once, however many
 * wildcards the pattern has, so a pattern cannot be made to take long: the
 * cost is the length of the name times a word of state for every 64
 * characters of pattern. A matcher that tries every way of dividing the name
 * between the wildcards takes time that grows exponentially with their
 * number.
 *
 * <p>The state of the match is a set of positions in the pattern held as
 * bits, as in the shift-and method of string matching. A literal moves a
 * position on when the name's character is it; a wildcard stays where it is
 * for each character it takes, and lets the position after it be reached
 * without taking any. Adjacent wildcards are first merged into one, so a
 * wildcard is always followed by a literal or the end.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public final class MailboxPattern {

    private static final int STAR = 1;
    private static final int PERCENT = 2;
    private static final int LITERAL = 3;

    private final char delimiter;
    private final int length;
    private final int words;
    private final long[] star;
    private final long[] percent;
    private final long[] wild;
    private final Map<Character, long[]> literals;
    private final long[] initial;

    private MailboxPattern(char delimiter, int[] kinds, char[] chars, int length) {
        this.delimiter = delimiter;
        this.length = length;
        this.words = (length + 1 + 63) / 64;
        star = new long[words];
        percent = new long[words];
        wild = new long[words];
        literals = new HashMap<Character, long[]>();
        for (int i = 0; i < length; i++) {
            switch (kinds[i]) {
                case STAR:
                    set(star, i);
                    set(wild, i);
                    break;
                case PERCENT:
                    set(percent, i);
                    set(wild, i);
                    break;
                default:
                    Character key = Character.valueOf(chars[i]);
                    long[] bits = literals.get(key);
                    if (bits == null) {
                        bits = new long[words];
                        literals.put(key, bits);
                    }
                    set(bits, i);
                    break;
            }
        }
        initial = new long[words];
        set(initial, 0);
        long[] skip = new long[words];
        and(skip, initial, wild);
        shiftOrInto(initial, skip);
    }

    /**
     * Compiles a pattern.
     *
     * @param pattern the pattern, using {@code *} and {@code %} as wildcards
     * @param delimiter the hierarchy delimiter, which {@code %} does not match
     * @return the compiled pattern
     */
    public static MailboxPattern compile(String pattern, char delimiter) {
        int n = pattern.length();
        int[] kinds = new int[n];
        char[] chars = new char[n];
        int count = 0;
        for (int i = 0; i < n; i++) {
            char c = pattern.charAt(i);
            if (c == '*') {
                if (count > 0 && kinds[count - 1] == PERCENT) {
                    kinds[count - 1] = STAR;
                } else if (count == 0 || kinds[count - 1] != STAR) {
                    kinds[count++] = STAR;
                }
            } else if (c == '%') {
                if (count == 0 || (kinds[count - 1] != STAR
                        && kinds[count - 1] != PERCENT)) {
                    kinds[count++] = PERCENT;
                }
            } else {
                kinds[count] = LITERAL;
                chars[count] = Character.toLowerCase(c);
                count++;
            }
        }
        return new MailboxPattern(delimiter, kinds, chars, count);
    }

    /**
     * Returns whether a mailbox name matches the pattern.
     *
     * @param name the mailbox name
     * @return true if the whole name matches
     */
    public boolean matches(String name) {
        long[] state = initial.clone();
        long[] next = new long[words];
        long[] scratch = new long[words];
        int n = name.length();
        for (int i = 0; i < n; i++) {
            char c = name.charAt(i);
            long[] bits = literals.get(Character.valueOf(Character.toLowerCase(c)));
            // wildcards that take this character stay where they are
            boolean any = false;
            for (int w = 0; w < words; w++) {
                long keep = state[w] & star[w];
                if (c != delimiter) {
                    keep |= state[w] & percent[w];
                }
                next[w] = keep;
            }
            // literals that are this character move on
            if (bits != null) {
                and(scratch, state, bits);
                shiftOrInto(next, scratch);
            }
            // a wildcard just reached may take nothing, so the position
            // after it is reached too
            and(scratch, next, wild);
            shiftOrInto(next, scratch);
            for (int w = 0; w < words; w++) {
                if (next[w] != 0) {
                    any = true;
                    break;
                }
            }
            if (!any) {
                return false;
            }
            long[] swap = state;
            state = next;
            next = swap;
        }
        return (state[length >>> 6] & (1L << (length & 63))) != 0;
    }

    private static void set(long[] bits, int index) {
        bits[index >>> 6] |= 1L << (index & 63);
    }

    private static void and(long[] out, long[] a, long[] b) {
        for (int w = 0; w < out.length; w++) {
            out[w] = a[w] & b[w];
        }
    }

    /** Sets in {@code out} the bit after each bit set in {@code in}. */
    private static void shiftOrInto(long[] out, long[] in) {
        long carry = 0;
        for (int w = 0; w < out.length; w++) {
            long v = in[w];
            out[w] |= (v << 1) | carry;
            carry = v >>> 63;
        }
    }
}
