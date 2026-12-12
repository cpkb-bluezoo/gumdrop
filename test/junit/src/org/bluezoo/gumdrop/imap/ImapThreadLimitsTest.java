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
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * Tests that THREAD and SORT cost no more than their input warrants:
 * the shape of a thread, which a sender controls through its References
 * header, cannot overflow the stack or make the work grow with the square
 * of the number of messages.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public class ImapThreadLimitsTest {

    private static String message(String subject, String id, String refs) {
        StringBuilder sb = new StringBuilder();
        sb.append("From: a@x.com\r\n");
        sb.append("Subject: ").append(subject).append("\r\n");
        sb.append("Date: Mon, 05 May 2025 10:00:00 +0000\r\n");
        sb.append("Message-ID: ").append(id).append("\r\n");
        if (refs != null) {
            sb.append("References: ").append(refs).append("\r\n");
        }
        sb.append("\r\nbody\r\n");
        return sb.toString();
    }

    private static List<ThreadBranch> thread(List<String> bodies) throws Exception {
        MessageSorterTest.SortMailbox mbox = new MessageSorterTest.SortMailbox(
                bodies.toArray(new String[0]));
        List<Integer> all = new ArrayList<Integer>();
        for (int i = 1; i <= bodies.size(); i++) {
            all.add(Integer.valueOf(i));
        }
        return ReferencesThreader.thread(mbox, all);
    }

    /** The message numbers in a formatted thread list, each once. */
    private static void assertEveryMessageOnce(String formatted, int count) {
        Set<String> seen = new HashSet<String>();
        int digits = 0;
        StringBuilder number = new StringBuilder();
        for (int i = 0; i <= formatted.length(); i++) {
            char c = i < formatted.length() ? formatted.charAt(i) : ' ';
            if (c >= '0' && c <= '9') {
                number.append(c);
            } else if (number.length() > 0) {
                assertTrue("repeated " + number, seen.add(number.toString()));
                number.setLength(0);
                digits++;
            }
        }
        assertEquals(count, digits);
    }

    @Test(timeout = 60000)
    public void aLongChainOfRepliesIsThreaded() throws Exception {
        int count = 30000;
        List<String> bodies = new ArrayList<String>();
        for (int i = 0; i < count; i++) {
            bodies.add(message("Re: topic", "<m" + i + "@t>",
                    i == 0 ? null : "<m" + (i - 1) + "@t>"));
        }
        assertEveryMessageOnce(ThreadFormatter.format(thread(bodies)), count);
    }

    @Test(timeout = 60000)
    public void aThreadThatBranchesAtEveryLevelIsThreaded() throws Exception {
        int levels = 10000;
        List<String> bodies = new ArrayList<String>();
        bodies.add(message("topic", "<a0@t>", null));
        for (int k = 0; k < levels; k++) {
            bodies.add(message("Re: topic", "<a" + (k + 1) + "@t>", "<a" + k + "@t>"));
            bodies.add(message("Re: topic", "<l" + k + "@t>", "<a" + k + "@t>"));
        }
        assertEveryMessageOnce(ThreadFormatter.format(thread(bodies)),
                2 * levels + 1);
    }

    @Test(timeout = 10000)
    public void manySeparateThreadsAreMerged() throws Exception {
        int count = 20000;
        List<String> bodies = new ArrayList<String>();
        for (int i = 0; i < count; i++) {
            bodies.add(message("subject " + i, "<s" + i + "@t>", null));
        }
        assertEveryMessageOnce(ThreadFormatter.format(thread(bodies)), count);
    }

    @Test(timeout = 60000)
    public void aDeeplyNestedResponseIsFormatted() {
        int depth = 100000;
        ThreadBranch top = new ThreadBranch();
        top.addMember(0L);
        ThreadBranch current = top;
        for (int i = 1; i <= depth; i++) {
            ThreadBranch next = new ThreadBranch();
            next.addMember((long) i);
            current.addNested(next);
            current = next;
        }
        List<ThreadBranch> list = new ArrayList<ThreadBranch>();
        list.add(top);
        String formatted = ThreadFormatter.format(list);
        assertEquals(depth + 1, count(formatted, '('));
        assertEquals(count(formatted, '('), count(formatted, ')'));
    }

    private static int count(String s, char c) {
        int n = 0;
        for (int i = 0; i < s.length(); i++) {
            if (s.charAt(i) == c) {
                n++;
            }
        }
        return n;
    }

    @Test
    public void sortReadsEachMessagesHeadersOnce() throws Exception {
        int count = 200;
        String[] bodies = new String[count];
        for (int i = 0; i < count; i++) {
            bodies[i] = message("subject " + ((i * 37) % count), "<s" + i + "@t>", null);
        }
        MessageSorterTest.SortMailbox mbox = new MessageSorterTest.SortMailbox(bodies);
        List<Integer> numbers = new ArrayList<Integer>();
        for (int i = 1; i <= count; i++) {
            numbers.add(Integer.valueOf(i));
        }
        List<SortCriterion> program = new ArrayList<SortCriterion>();
        program.add(new SortCriterion(SortKey.SUBJECT, false));
        MessageSorter.sort(mbox, numbers, program);
        assertTrue("headers read " + mbox.headerReads,
                mbox.headerReads <= count);
        assertEquals(count, numbers.size());
    }
}
