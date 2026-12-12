/*
 * CoveredRanges.java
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

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * The numbers named so far by a message set, kept as a few intervals.
 *
 * <p>A message set can name the same messages over and over, such as
 * {@code 1:*,1:*,1:*} for a thousand times in a few kilobytes of command.
 * Walking every range in full would cost the number of ranges times the
 * number of messages. Asking this for each range what is new about it
 * costs the number of ranges, and the number of messages once in all.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
final class CoveredRanges {

    /** Start of each covered interval to its end, inclusive; intervals do not touch. */
    private final TreeMap<Integer, Integer> covered = new TreeMap<Integer, Integer>();

    /**
     * Marks {@code lo} to {@code hi} (inclusive) as named and returns the
     * parts of it that had not been, in ascending order, each as
     * {start, end}.
     *
     * @param lo the first number
     * @param hi the last number, not less than {@code lo}
     * @return the new parts
     */
    List<int[]> add(int lo, int hi) {
        List<int[]> fresh = new ArrayList<int[]>(2);
        long next = lo;
        Map.Entry<Integer, Integer> before = covered.floorEntry(lo);
        if (before != null && before.getValue() >= lo) {
            next = (long) before.getValue() + 1;
        }
        for (Map.Entry<Integer, Integer> e
                : covered.subMap(lo, false, hi, true).entrySet()) {
            if (e.getKey() > next) {
                fresh.add(new int[] {(int) next, e.getKey() - 1});
            }
            next = Math.max(next, (long) e.getValue() + 1);
        }
        if (next <= hi) {
            fresh.add(new int[] {(int) next, hi});
        }
        // Take in everything this overlaps or touches
        int start = lo;
        int end = hi;
        Map.Entry<Integer, Integer> left = covered.lowerEntry(lo);
        if (left != null && (long) left.getValue() >= (long) lo - 1) {
            start = left.getKey();
            end = Math.max(end, left.getValue());
            covered.remove(left.getKey());
        }
        Map.Entry<Integer, Integer> right;
        while ((right = covered.ceilingEntry(lo)) != null
                && (long) right.getKey() <= (long) end + 1) {
            end = Math.max(end, right.getValue());
            covered.remove(right.getKey());
        }
        covered.put(start, end);
        return fresh;
    }
}
