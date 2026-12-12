/*
 * SubstringMatcher.java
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
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU Lesser General Public License for more details.
 *
 * You should have received a copy of the GNU Lesser General Public License
 * along with gumdrop.
 * If not, see <http://www.gnu.org/licenses/>.
 */

package org.bluezoo.gumdrop.mailbox;

import java.util.Locale;

/**
 * Looks for a string, ignoring case, in text that arrives a piece at a time,
 * without keeping the text (Knuth-Morris-Pratt).
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
final class SubstringMatcher {

    private final int[] pattern;
    // how far to fall back in the pattern after a mismatch
    private final int[] fallback;
    private int matched;
    private boolean found;

    SubstringMatcher(String text) {
        String lower = text.toLowerCase(Locale.ROOT);
        pattern = new int[lower.codePointCount(0, lower.length())];
        for (int i = 0, at = 0; i < pattern.length; i++) {
            pattern[i] = lower.codePointAt(at);
            at += Character.charCount(pattern[i]);
        }
        fallback = new int[pattern.length];
        for (int i = 1, k = 0; i < pattern.length; i++) {
            while (k > 0 && pattern[i] != pattern[k]) {
                k = fallback[k - 1];
            }
            if (pattern[i] == pattern[k]) {
                k++;
            }
            fallback[i] = k;
        }
        found = pattern.length == 0;
    }

    /** Takes the next piece, which must not split a surrogate pair. */
    void accept(CharSequence text) {
        int length = text.length();
        for (int i = 0; !found && i < length; ) {
            int c = Character.codePointAt(text, i);
            i += Character.charCount(c);
            c = Character.toLowerCase(c);
            while (matched > 0 && pattern[matched] != c) {
                matched = fallback[matched - 1];
            }
            if (pattern[matched] == c) {
                matched++;
                found = matched == pattern.length;
            }
        }
    }

    /** Starts on a new text, so that no match spans the two. */
    void reset() {
        matched = 0;
    }

    boolean found() {
        return found;
    }
}
