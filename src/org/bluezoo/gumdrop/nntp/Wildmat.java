/*
 * Wildmat.java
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

package org.bluezoo.gumdrop.nntp;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Matching of newsgroup names against a wildmat (RFC 3977 section 4.2).
 *
 * <p>A wildmat is a comma separated list of patterns. A pattern may start
 * with {@code !} to exclude what it matches. A name matches the wildmat if
 * the last pattern that matches it is not an exclusion. Within a pattern,
 * {@code *} matches any run of characters, {@code ?} any one character,
 * {@code [...]} a set (with ranges and {@code ^} to negate), and a
 * backslash quotes the character after it.
 *
 * <p>A wildmat is {@linkplain #compile compiled} once and then matched
 * against any number of names. Matching reads each character of a name
 * once and does a fixed amount of work for it (a few machine words for each
 * 64 characters of pattern), so a crafted pattern cannot make it backtrack.
 * A compiled wildmat is not safe for use by several threads at once.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public final class Wildmat {

    /** Characters below this have their match sets kept in an array; others in a small map. */
    private static final int ARRAY_CHARS = 256;

    /** How many other characters' match sets a compiled wildmat keeps. */
    private static final int MAX_CACHED_OTHERS = 128;

    /** The wildmat that matches every name. */
    private static final Wildmat ALL = new Wildmat(null);

    // Every pattern of the wildmat shares one set of positions, each pattern having
    // a run of them: a position for each element and one after the last, which
    // means the whole pattern has matched. A name is read once against all of them.
    private final String[] texts;       // each pattern's text, without any !
    private final boolean[] exclude;
    private final int[] elementStart;   // position -> where its element begins in its text
    private final int[] elementText;    // position -> which pattern's text
    private final boolean[] isStar;
    private final boolean[] isEnd;
    private final int[] end;            // pattern -> its last position (the whole matched)
    private final int positions;
    private final int words;
    private final long[] starMask;
    private final long[] first;
    private final long[][] acceptsLow = new long[ARRAY_CHARS][];
    private Map<Character, long[]> acceptsOther;
    private long[] state;
    private long[] next;

    private Wildmat(String wildmat) {
        if (wildmat == null) {
            texts = null;
            exclude = null;
            elementStart = null;
            elementText = null;
            isStar = null;
            isEnd = null;
            end = null;
            positions = 0;
            words = 0;
            starMask = null;
            first = null;
            return;
        }
        List<String> list = new ArrayList<String>();
        List<Boolean> excluded = new ArrayList<Boolean>();
        int len = wildmat.length();
        int from = 0;
        while (from <= len) {
            int comma = wildmat.indexOf(',', from);
            if (comma < 0) {
                comma = len;
            }
            boolean bang = from < comma && wildmat.charAt(from) == '!';
            list.add(wildmat.substring(bang ? from + 1 : from, comma));
            excluded.add(Boolean.valueOf(bang));
            from = comma + 1;
        }
        texts = list.toArray(new String[list.size()]);
        exclude = new boolean[texts.length];
        end = new int[texts.length];
        // count the positions, then lay the patterns out
        int total = 0;
        for (int k = 0; k < texts.length; k++) {
            exclude[k] = excluded.get(k).booleanValue();
            total += elementCount(texts[k]) + 1;
        }
        positions = total;
        words = (total + 63) >>> 6;
        elementStart = new int[total];
        elementText = new int[total];
        isStar = new boolean[total];
        isEnd = new boolean[total];
        starMask = new long[words];
        first = new long[words];
        int at = 0;
        for (int k = 0; k < texts.length; k++) {
            String t = texts[k];
            first[at >>> 6] |= 1L << (at & 63);
            int i = 0;
            while (i < t.length()) {
                elementStart[at] = i;
                elementText[at] = k;
                if (t.charAt(i) == '*') {
                    isStar[at] = true;
                    starMask[at >>> 6] |= 1L << (at & 63);
                    while (i < t.length() && t.charAt(i) == '*') {
                        i++; // a run of stars is one star
                    }
                } else {
                    i = elementEnd(t, i);
                }
                at++;
            }
            end[k] = at;
            isEnd[at++] = true;
        }
        close(first);
        state = new long[words];
        next = new long[words];
    }

    private static int elementCount(String t) {
        int count = 0;
        int i = 0;
        while (i < t.length()) {
            if (t.charAt(i) == '*') {
                while (i < t.length() && t.charAt(i) == '*') {
                    i++;
                }
            } else {
                i = elementEnd(t, i);
            }
            count++;
        }
        return count;
    }

    /**
     * Compiles a wildmat.
     *
     * @param wildmat the wildmat, or null to match every name
     * @return the compiled wildmat
     */
    public static Wildmat compile(String wildmat) {
        return wildmat == null ? ALL : new Wildmat(wildmat);
    }

    /**
     * Tests a name against this wildmat.
     *
     * @param name the name
     * @return true if the name matches
     */
    public boolean matches(String name) {
        if (texts == null) {
            return true;
        }
        System.arraycopy(first, 0, state, 0, words);
        int n = name.length();
        for (int i = 0; i < n; i++) {
            long[] acc = accepting(name.charAt(i));
            // a star stays where it is; any other element, if it matches, moves on
            long carry = 0;
            for (int w = 0; w < words; w++) {
                long moved = state[w] & acc[w];
                next[w] = (moved << 1) | carry | (state[w] & starMask[w]);
                carry = moved >>> 63;
            }
            close(next);
            long[] t = state;
            state = next;
            next = t;
        }
        // the last pattern to match decides
        for (int k = texts.length - 1; k >= 0; k--) {
            if ((state[end[k] >>> 6] & (1L << (end[k] & 63))) != 0) {
                return !exclude[k];
            }
        }
        return false;
    }

    /**
     * Tests a name against a wildmat. To test many names against one
     * wildmat, {@linkplain #compile compile} it instead.
     *
     * @param wildmat the wildmat, or null to match every name
     * @param name the name
     * @return true if the name matches
     */
    public static boolean matches(String wildmat, String name) {
        return compile(wildmat).matches(name);
    }

    /** Adds the position after each star in the set: a star may match nothing. */
    private void close(long[] set) {
        for (int w = words - 1; w >= 0; w--) {
            long stars = set[w] & starMask[w];
            if (stars == 0) {
                continue;
            }
            set[w] |= stars << 1;
            if (w + 1 < words) {
                set[w + 1] |= stars >>> 63;
            }
        }
    }

    /** The positions, other than stars, that a character matches. */
    private long[] accepting(char ch) {
        if (ch < ARRAY_CHARS) {
            long[] cached = acceptsLow[ch];
            if (cached == null) {
                cached = build(ch);
                acceptsLow[ch] = cached;
            }
            return cached;
        }
        Character key = Character.valueOf(ch);
        long[] mask = acceptsOther != null ? acceptsOther.get(key) : null;
        if (mask != null) {
            return mask;
        }
        mask = build(ch);
        if (acceptsOther == null) {
            acceptsOther = new HashMap<Character, long[]>();
        }
        if (acceptsOther.size() < MAX_CACHED_OTHERS) {
            acceptsOther.put(key, mask);
        }
        return mask;
    }

    private long[] build(char ch) {
        long[] mask = new long[words];
        for (int j = 0; j < positions; j++) {
            if (!isStar[j] && !isEnd[j] && matchOne(texts[elementText[j]], elementStart[j], ch) >= 0) {
                mask[j >>> 6] |= 1L << (j & 63);
            }
        }
        return mask;
    }

    /** Where the single-character element at pi ends. */
    private static int elementEnd(String p, int pi) {
        int len = p.length();
        char c = p.charAt(pi);
        if (c == '\\' && pi + 1 < len) {
            return pi + 2;
        }
        if (c == '[') {
            int j = pi + 1;
            if (j < len && p.charAt(j) == '^') {
                j++;
            }
            boolean first = true;
            while (j < len && (first || p.charAt(j) != ']')) {
                first = false;
                if (j + 2 < len && p.charAt(j + 1) == '-' && p.charAt(j + 2) != ']') {
                    j += 3;
                } else {
                    j++;
                }
            }
            if (j >= len) {
                return pi + 1; // no closing bracket: a literal [
            }
            return j + 1;
        }
        return pi + 1;
    }

    /** Matches the single-character pattern at pi; returns the index after it, or -1. */
    private static int matchOne(String p, int pi, char ch) {
        int len = p.length();
        char c = p.charAt(pi);
        if (c == '?') {
            return pi + 1;
        }
        if (c == '\\' && pi + 1 < len) {
            return p.charAt(pi + 1) == ch ? pi + 2 : -1;
        }
        if (c == '[') {
            int j = pi + 1;
            boolean negate = false;
            if (j < len && p.charAt(j) == '^') {
                negate = true;
                j++;
            }
            boolean found = false;
            boolean first = true;
            while (j < len && (first || p.charAt(j) != ']')) {
                first = false;
                char lo = p.charAt(j);
                if (j + 2 < len && p.charAt(j + 1) == '-' && p.charAt(j + 2) != ']') {
                    char hi = p.charAt(j + 2);
                    if (ch >= lo && ch <= hi) {
                        found = true;
                    }
                    j += 3;
                } else {
                    if (ch == lo) {
                        found = true;
                    }
                    j++;
                }
            }
            if (j >= len) {
                return ch == '[' ? pi + 1 : -1; // no closing bracket: literal
            }
            return found != negate ? j + 1 : -1;
        }
        return c == ch ? pi + 1 : -1;
    }

}
