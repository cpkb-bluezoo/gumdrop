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

package org.bluezoo.gumdrop.imap;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import org.bluezoo.gumdrop.mailbox.MessageSet;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * Tests for {@link CoveredRanges} and the resolution of message sets that
 * repeat themselves.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public class CoveredRangesTest {

    @Test
    public void onlyWhatIsNotYetCoveredIsReturned() {
        CoveredRanges covered = new CoveredRanges();
        assertEquals("[1-5]", show(covered.add(1, 5)));
        assertEquals("[6-8]", show(covered.add(3, 8)));
        assertEquals("[]", show(covered.add(2, 7)));
        assertEquals("[10-12]", show(covered.add(10, 12)));
        assertEquals("[9-9, 13-15]", show(covered.add(5, 15)));
        assertEquals("[]", show(covered.add(1, 15)));
        assertEquals("[0-0, 16-20]", show(covered.add(0, 20)));
    }

    @Test
    public void answersAsASetOfNumbersWould() {
        Random random = new Random(9051L);
        for (int round = 0; round < 3000; round++) {
            CoveredRanges covered = new CoveredRanges();
            boolean[] seen = new boolean[40];
            for (int step = 0; step < 12; step++) {
                int lo = random.nextInt(40);
                int hi = lo + random.nextInt(40 - lo);
                List<Integer> expected = new ArrayList<Integer>();
                for (int n = lo; n <= hi; n++) {
                    if (!seen[n]) {
                        seen[n] = true;
                        expected.add(Integer.valueOf(n));
                    }
                }
                List<Integer> actual = new ArrayList<Integer>();
                for (int[] piece : covered.add(lo, hi)) {
                    for (int n = piece[0]; n <= piece[1]; n++) {
                        actual.add(Integer.valueOf(n));
                    }
                }
                assertEquals("round " + round + " step " + step, expected, actual);
            }
        }
    }

    private static String show(List<int[]> pieces) {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < pieces.size(); i++) {
            if (i > 0) {
                sb.append(", ");
            }
            sb.append(pieces.get(i)[0]).append('-').append(pieces.get(i)[1]);
        }
        return sb.append(']').toString();
    }

    private static MessageSet repeated(String range, int times) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < times; i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(range);
        }
        return MessageSet.parse(sb.toString());
    }

    private static MessageSorterTest.SortMailbox mailbox(int count) {
        String[] bodies = new String[count];
        for (int i = 0; i < count; i++) {
            bodies[i] = "x";
        }
        return new MessageSorterTest.SortMailbox(bodies);
    }

    @Test(timeout = 1500)
    public void aUidSetThatRepeatsItselfIsResolvedOnce() throws Exception {
        int count = 200000;
        MessageSorterTest.SortMailbox mbox = mailbox(count);
        UidSequenceIndex index = UidSequenceIndex.build(mbox);
        List<Integer> out = index.resolve(repeated("1:*", 3000), count);
        assertEquals(count, out.size());
        assertEquals(Integer.valueOf(1), out.get(0));
        assertEquals(Integer.valueOf(count), out.get(count - 1));
    }

    @Test(timeout = 1500)
    public void aSequenceSetThatRepeatsItselfIsResolvedOnce() throws Exception {
        int count = 200000;
        MessageSorterTest.SortMailbox mbox = mailbox(count);
        List<Integer> out = SequenceSetResolver.resolve(mbox, repeated("1:*", 3000));
        assertEquals(count, out.size());
        assertEquals(Integer.valueOf(1), out.get(0));
        assertEquals(Integer.valueOf(count), out.get(count - 1));
    }

    @Test
    public void aSequenceSetKeepsTheOrderItNamesMessagesIn() throws Exception {
        MessageSorterTest.SortMailbox mbox = mailbox(10);
        List<Integer> out = SequenceSetResolver.resolve(mbox,
                MessageSet.parse("5,1:3,2:6,*"));
        assertEquals("[5, 1, 2, 3, 4, 6, 10]", out.toString());
        assertTrue(SequenceSetResolver.resolve(mbox, MessageSet.parse("7:8")).size() == 2);
    }
}
