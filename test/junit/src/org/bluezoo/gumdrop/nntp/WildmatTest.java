/*
 * WildmatTest.java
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

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Tests for {@link Wildmat}, including the examples of RFC 3977 section 4.2.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public class WildmatTest {

    @Test
    public void testNullMatchesEverything() {
        assertTrue(Wildmat.matches(null, "comp.lang.java"));
    }

    @Test
    public void testLiteral() {
        assertTrue(Wildmat.matches("comp.lang.java", "comp.lang.java"));
        assertFalse(Wildmat.matches("comp.lang.java", "comp.lang.javascript"));
    }

    @Test
    public void testStarCrossesDots() {
        assertTrue(Wildmat.matches("comp.*", "comp.lang.java"));
        assertTrue(Wildmat.matches("*", ""));
        assertTrue(Wildmat.matches("*.java", "comp.lang.java"));
        assertTrue(Wildmat.matches("c*g*a", "comp.lang.java"));
        assertFalse(Wildmat.matches("comp.*", "alt.comp.lang"));
    }

    @Test
    public void testQuestionMark() {
        assertTrue(Wildmat.matches("a?c", "abc"));
        assertFalse(Wildmat.matches("a?c", "ac"));
    }

    @Test
    public void testSets() {
        assertTrue(Wildmat.matches("a[bc]d", "abd"));
        assertTrue(Wildmat.matches("a[a-c]d", "acd"));
        assertFalse(Wildmat.matches("a[a-c]d", "aed"));
        assertTrue(Wildmat.matches("a[^a-c]d", "aed"));
    }

    @Test
    public void testEscape() {
        assertTrue(Wildmat.matches("a\\*b", "a*b"));
        assertFalse(Wildmat.matches("a\\*b", "axb"));
    }

    @Test
    public void testRfcExamples() {
        // RFC 3977 section 4.2: "a.*,!a.b.*" matches a.x but not a.b.c
        assertTrue(Wildmat.matches("a.*,!a.b.*", "a.x"));
        assertFalse(Wildmat.matches("a.*,!a.b.*", "a.b.c"));
        // the last pattern that matches decides
        assertTrue(Wildmat.matches("a.*,!a.b.*,a.b.c", "a.b.c"));
        assertFalse(Wildmat.matches("*,!*.test", "x.test"));
        assertTrue(Wildmat.matches("*,!*.test", "x.prod"));
    }

    @Test
    public void testNoMatchWithoutPositivePattern() {
        assertFalse(Wildmat.matches("!a.*", "b.c"));
    }


    @Test
    public void testUnclosedBracketIsLiteral() {
        assertTrue(Wildmat.matches("[abc", "[abc"));
        assertFalse(Wildmat.matches("[abc", "a"));
    }

    // ── the compiled form against the matcher it replaced ──

    /** The backtracking matcher this class used before it was compiled, kept as the reference. */
    private static boolean referenceMatches(String wildmat, String name) {
        if (wildmat == null) {
            return true;
        }
        boolean result = false;
        int len = wildmat.length();
        int start = 0;
        while (start <= len) {
            int end = wildmat.indexOf(',', start);
            if (end < 0) {
                end = len;
            }
            boolean exclude = start < end && wildmat.charAt(start) == '!';
            String pattern = wildmat.substring(exclude ? start + 1 : start, end);
            if (referenceGlob(pattern, name)) {
                result = !exclude;
            }
            start = end + 1;
        }
        return result;
    }

    private static boolean referenceGlob(String p, String s) {
        int pi = 0;
        int si = 0;
        int starP = -1;
        int starS = 0;
        while (si < s.length()) {
            if (pi < p.length()) {
                if (p.charAt(pi) == '*') {
                    starP = pi++;
                    starS = si;
                    continue;
                }
                int next = referenceOne(p, pi, s.charAt(si));
                if (next >= 0) {
                    pi = next;
                    si++;
                    continue;
                }
            }
            if (starP < 0) {
                return false;
            }
            pi = starP + 1;
            si = ++starS;
        }
        while (pi < p.length() && p.charAt(pi) == '*') {
            pi++;
        }
        return pi == p.length();
    }

    private static int referenceOne(String p, int pi, char ch) {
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
                return ch == '[' ? pi + 1 : -1;
            }
            return found != negate ? j + 1 : -1;
        }
        return c == ch ? pi + 1 : -1;
    }

    private static String random(java.util.Random r, String alphabet, int maxLength) {
        int n = r.nextInt(maxLength + 1);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < n; i++) {
            sb.append(alphabet.charAt(r.nextInt(alphabet.length())));
        }
        return sb.toString();
    }

    @Test
    public void compiledMatchesTheBacktrackingMatcherOnRandomInput() {
        java.util.Random r = new java.util.Random(20261212L);
        // the characters that mean something, and a few that do not
        String patternChars = "ab.*?[]^-!,\\*ab";
        String nameChars = "ab.-[]!c";
        for (int i = 0; i < 20000; i++) {
            String w = random(r, patternChars, 12);
            Wildmat compiled = Wildmat.compile(w);
            for (int j = 0; j < 8; j++) {
                String name = random(r, nameChars, 10);
                assertEquals("wildmat \"" + w + "\" name \"" + name + "\"",
                        referenceMatches(w, name), compiled.matches(name));
                assertEquals(referenceMatches(w, name), Wildmat.matches(w, name));
            }
        }
    }

    @Test
    public void aLongPatternAcrossSeveralWordsOfState() {
        StringBuilder p = new StringBuilder("*");
        for (int i = 0; i < 200; i++) {
            p.append('a');
        }
        p.append("b*[ab]?");
        Wildmat compiled = Wildmat.compile(p.toString());
        StringBuilder name = new StringBuilder();
        for (int i = 0; i < 200; i++) {
            name.append('a');
        }
        assertFalse(compiled.matches(name.toString()));
        assertTrue(compiled.matches("xx" + name + "bzzaq"));
        assertEquals(referenceMatches(p.toString(), name + "bab"), compiled.matches(name + "bab"));
    }

    @Test
    public void aCompiledWildmatCanBeUsedForManyNames() {
        Wildmat w = Wildmat.compile("comp.*,!comp.lang.*,comp.lang.java");
        assertTrue(w.matches("comp.os"));
        assertFalse(w.matches("comp.lang.c"));
        assertTrue(w.matches("comp.lang.java"));
        assertTrue(Wildmat.compile(null).matches("anything"));
    }
}
