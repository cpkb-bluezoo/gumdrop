/*
 * BaseSubject.java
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

import org.bluezoo.gumdrop.mime.rfc2047.Rfc2047Decoder;

/**
 * RFC 5256 base subject extraction (section 2.1).
 *
 * <p>A subject comes from a sender and can be as long, and as full of
 * leaders, trailers and forward wrappers, as the sender likes. Each step
 * therefore works on a range of one string, moving the start and the end
 * inwards, and never copies what is left: the cost is the length of the
 * subject, not that times the number of things stripped from it.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public final class BaseSubject {

    private BaseSubject() {
    }

    /**
     * Returns true if RFC 5256 treats the message as a reply or forward
     * based on the original Subject value.
     */
    public static boolean isReplyOrForward(String rawSubject) {
        if (rawSubject == null || rawSubject.isEmpty()) {
            return false;
        }
        String subject = Rfc2047Decoder.decodeHeaderValue(rawSubject);
        subject = ImapUnicodeCasemap.normalizeSpaces(subject);
        int[] range = trimmed(subject, 0, subject.length());
        removeTrailers(subject, range);
        if (range[0] != 0 || range[1] != subject.length()) {
            return true;
        }
        if (stripOneLeaderOrBlob(subject, range[0], range[1]) >= 0) {
            return true;
        }
        return startsWithForwardWrapper(subject, range[0], range[1])
                && range[1] > range[0] && subject.charAt(range[1] - 1) == ']';
    }

    /**
     * Extracts the base subject from a raw Subject header value.
     */
    public static String extract(String rawSubject) {
        if (rawSubject == null || rawSubject.isEmpty()) {
            return "";
        }
        String subject = Rfc2047Decoder.decodeHeaderValue(rawSubject);
        subject = ImapUnicodeCasemap.normalizeSpaces(subject);
        int[] range = trimmed(subject, 0, subject.length());
        for (;;) {
            removeTrailers(subject, range);
            removeLeadersAndBlobs(subject, range);
            if (!unwrapForwardWrapper(subject, range)) {
                return subject.substring(range[0], range[1]);
            }
        }
    }

    /** Returns {start, end} of the range with characters up to space cut off both ends. */
    private static int[] trimmed(String s, int start, int end) {
        while (start < end && s.charAt(start) <= ' ') {
            start++;
        }
        while (end > start && s.charAt(end - 1) <= ' ') {
            end--;
        }
        return new int[] {start, end};
    }

    private static void removeTrailers(String s, int[] range) {
        int start = range[0];
        int end = range[1];
        while (end - start >= 5 && s.regionMatches(true, end - 5, "(fwd)", 0, 5)) {
            end -= 5;
            while (end > start && s.charAt(end - 1) <= ' ') {
                end--;
            }
        }
        range[1] = end;
    }

    private static void removeLeadersAndBlobs(String s, int[] range) {
        int start = range[0];
        int end = range[1];
        for (;;) {
            int next = stripOneLeaderOrBlob(s, start, end);
            if (next < 0) {
                break;
            }
            start = next;
        }
        range[0] = start;
    }

    /**
     * Returns where the range starts once one leader ("Re:", "Fw:", "Fwd:")
     * or blob (text in square brackets that is followed by more) has been
     * taken off its start and the space after it, or -1 if it has none.
     */
    private static int stripOneLeaderOrBlob(String s, int start, int end) {
        if (start >= end) {
            return -1;
        }
        int after;
        if (s.charAt(start) == '[') {
            int close = s.indexOf(']', start);
            if (close < 0 || close >= end) {
                return -1;
            }
            after = close + 1;
            while (after < end && s.charAt(after) <= ' ') {
                after++;
            }
            return after < end ? after : -1;
        }
        if (end - start >= 3 && s.regionMatches(true, start, "re:", 0, 3)) {
            after = start + 3;
        } else if (end - start >= 3 && s.regionMatches(true, start, "fw:", 0, 3)) {
            after = start + 3;
        } else if (end - start >= 4 && s.regionMatches(true, start, "fwd:", 0, 4)) {
            after = start + 4;
        } else {
            return -1;
        }
        while (after < end && s.charAt(after) <= ' ') {
            after++;
        }
        return after;
    }

    private static boolean startsWithForwardWrapper(String s, int start, int end) {
        return end - start >= 5 && s.regionMatches(true, start, "[fwd:", 0, 5);
    }

    /**
     * Takes "[Fwd: ... ]" off the range, leaving what is inside it, if it
     * has something inside.
     */
    private static boolean unwrapForwardWrapper(String s, int[] range) {
        int start = range[0];
        int end = range[1];
        if (!startsWithForwardWrapper(s, start, end) || s.charAt(end - 1) != ']') {
            return false;
        }
        int[] inner = trimmed(s, start + 5, end - 1);
        if (inner[0] >= inner[1]) {
            return false;
        }
        range[0] = inner[0];
        range[1] = inner[1];
        return true;
    }
}
