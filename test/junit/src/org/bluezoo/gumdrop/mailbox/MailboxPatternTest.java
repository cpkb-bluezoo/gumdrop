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

import java.util.Random;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Tests for {@link MailboxPattern}: that it answers as the backtracking
 * matcher it replaced did, and that no pattern can make it take long.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public class MailboxPatternTest {

    private static final char DELIM = '/';

    /** The matcher the stores used to have, kept to compare against. */
    private static boolean old(String name, int nameIdx, String pattern, int patIdx) {
        while (patIdx < pattern.length()) {
            char pc = pattern.charAt(patIdx);
            if (pc == '*') {
                patIdx++;
                if (patIdx >= pattern.length()) {
                    return true;
                }
                for (int i = nameIdx; i <= name.length(); i++) {
                    if (old(name, i, pattern, patIdx)) {
                        return true;
                    }
                }
                return false;
            } else if (pc == '%') {
                patIdx++;
                if (patIdx >= pattern.length()) {
                    for (int i = nameIdx; i < name.length(); i++) {
                        if (name.charAt(i) == DELIM) {
                            return false;
                        }
                    }
                    return true;
                }
                for (int i = nameIdx; i <= name.length(); i++) {
                    if (i > nameIdx && name.charAt(i - 1) == DELIM) {
                        break;
                    }
                    if (old(name, i, pattern, patIdx)) {
                        return true;
                    }
                }
                return false;
            } else {
                if (nameIdx >= name.length()) {
                    return false;
                }
                char nc = name.charAt(nameIdx);
                if (Character.toLowerCase(nc) != Character.toLowerCase(pc)) {
                    return false;
                }
                nameIdx++;
                patIdx++;
            }
        }
        return nameIdx >= name.length();
    }

    private static boolean matches(String name, String pattern) {
        return MailboxPattern.compile(pattern, DELIM).matches(name);
    }

    @Test
    public void literalsStarAndPercent() {
        assertTrue(matches("INBOX", "INBOX"));
        assertTrue(matches("inbox", "INBOX"));
        assertFalse(matches("INBOX/a", "INBOX"));
        assertTrue(matches("a/b/c", "*"));
        assertTrue(matches("", "*"));
        assertTrue(matches("a", "%"));
        assertFalse(matches("a/b", "%"));
        assertTrue(matches("a/b", "a/%"));
        assertFalse(matches("a/b/c", "a/%"));
        assertTrue(matches("a/b/c", "a/*"));
        assertTrue(matches("a/b/c", "*c"));
        assertTrue(matches("xay", "%a%"));
        assertFalse(matches("x/ay", "%a%"));
        assertFalse(matches("a", ""));
        assertTrue(matches("", ""));
    }

    @Test
    public void thePatternIsCompiledOnceForManyNames() {
        MailboxPattern p = MailboxPattern.compile("a/%", DELIM);
        assertTrue(p.matches("a/b"));
        assertFalse(p.matches("a/b/c"));
        assertTrue(p.matches("A/zz"));
    }

    @Test
    public void answersAsTheBacktrackingMatcherDid() {
        Random random = new Random(20260612L);
        String patternAlphabet = "ab/*%AB*%";
        String nameAlphabet = "abAB//";
        for (int round = 0; round < 40000; round++) {
            StringBuilder pattern = new StringBuilder();
            int plen = random.nextInt(9);
            for (int i = 0; i < plen; i++) {
                pattern.append(patternAlphabet.charAt(
                        random.nextInt(patternAlphabet.length())));
            }
            MailboxPattern compiled = MailboxPattern.compile(pattern.toString(), DELIM);
            for (int n = 0; n < 8; n++) {
                StringBuilder name = new StringBuilder();
                int nlen = random.nextInt(9);
                for (int i = 0; i < nlen; i++) {
                    name.append(nameAlphabet.charAt(random.nextInt(nameAlphabet.length())));
                }
                assertEquals("pattern [" + pattern + "] name [" + name + "]",
                        old(name.toString(), 0, pattern.toString(), 0),
                        compiled.matches(name.toString()));
            }
        }
    }

    @Test
    public void aPatternLongerThanAWordOfStateMatches() {
        StringBuilder pattern = new StringBuilder();
        StringBuilder name = new StringBuilder();
        for (int i = 0; i < 200; i++) {
            pattern.append("a*");
            name.append("ab");
        }
        assertTrue(matches(name.toString(), pattern.toString()));
        assertFalse(matches(name.toString(), pattern.toString() + "c"));
    }

    @Test(timeout = 20000)
    public void manyStarsAreNotExponential() {
        StringBuilder pattern = new StringBuilder();
        for (int i = 0; i < 30; i++) {
            pattern.append("*a");
        }
        pattern.append("*b");
        StringBuilder name = new StringBuilder();
        for (int i = 0; i < 200; i++) {
            name.append('a');
        }
        assertFalse(matches(name.toString(), pattern.toString()));
        assertTrue(matches(name + "b", pattern.toString()));
    }

    @Test(timeout = 20000)
    public void manyPercentsAreNotExponential() {
        StringBuilder pattern = new StringBuilder();
        for (int i = 0; i < 30; i++) {
            pattern.append("%a");
        }
        pattern.append("%b");
        StringBuilder name = new StringBuilder();
        for (int i = 0; i < 200; i++) {
            name.append('a');
        }
        assertFalse(matches(name.toString(), pattern.toString()));
    }
}
