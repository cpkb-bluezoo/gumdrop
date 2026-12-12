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

import org.junit.Test;

import static org.junit.Assert.assertEquals;

/**
 * Checks the threader and the base subject extraction against the versions
 * they replaced, on many small random inputs, so that making them safe on
 * large ones changed no answer on small ones.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public class ThreadingAgainstOracleTest {

    private static final String[] SUBJECTS = {
        "topic", "Re: topic", "RE: Re: topic", "Fwd: topic", "[list] topic",
        "[list] Re: topic", "other", "Re: other", "[Fwd: other]",
        "topic (fwd)", "Topic", "TOPIC (FWD) (fwd)", "", "Re:", "[x]",
        "Re: [y] Re: Z", "t\u00d6pic", "T\u00d6PIC"
    };

    private static String message(String subject, String id, String refs,
            String inReplyTo, int day) {
        StringBuilder sb = new StringBuilder();
        sb.append("From: a@x.com\r\n");
        sb.append("Subject: ").append(subject).append("\r\n");
        sb.append("Date: Mon, 0").append(day).append(" May 2025 10:00:00 +0000\r\n");
        if (id != null) {
            sb.append("Message-ID: ").append(id).append("\r\n");
        }
        if (refs != null) {
            sb.append("References: ").append(refs).append("\r\n");
        }
        if (inReplyTo != null) {
            sb.append("In-Reply-To: ").append(inReplyTo).append("\r\n");
        }
        sb.append("\r\nbody\r\n");
        return sb.toString();
    }

    @Test
    public void theThreaderAnswersAsItDid() throws Exception {
        Random random = new Random(5256L);
        for (int round = 0; round < 6000; round++) {
            int count = 1 + random.nextInt(14);
            int ids = 1 + random.nextInt(count + 3);
            String[] bodies = new String[count];
            for (int i = 0; i < count; i++) {
                String id = random.nextInt(12) == 0 ? null
                        : "<i" + random.nextInt(ids) + "@t>";
                StringBuilder refs = null;
                int n = random.nextInt(4);
                if (n > 0) {
                    refs = new StringBuilder();
                    for (int r = 0; r < n; r++) {
                        if (r > 0) {
                            refs.append(' ');
                        }
                        refs.append("<i").append(random.nextInt(ids + 2)).append("@t>");
                    }
                }
                String irt = random.nextInt(6) == 0
                        ? "<i" + random.nextInt(ids) + "@t>" : null;
                bodies[i] = message(SUBJECTS[random.nextInt(SUBJECTS.length)],
                        id, refs != null ? refs.toString() : null, irt,
                        1 + random.nextInt(4));
            }
            List<Integer> all = new ArrayList<Integer>();
            for (int i = 1; i <= count; i++) {
                all.add(Integer.valueOf(i));
            }
            String expected = ThreadFormatter.format(ReferencesThreaderOracle.thread(
                    new MessageSorterTest.SortMailbox(bodies), all));
            String actual = ThreadFormatter.format(ReferencesThreader.thread(
                    new MessageSorterTest.SortMailbox(bodies), all));
            assertEquals("round " + round + "\n" + String.join("\n---\n", bodies),
                    expected, actual);
        }
    }

    @Test
    public void theBaseSubjectIsAsItWas() {
        String[] pieces = {"Re:", "RE:", "fw:", "Fwd:", "fwd:", "[Fwd:", "]", "[",
            " ", "  ", "\t", "\u0001", "(fwd)", "(FWD)", "x", "topic", "[list]",
            "\u00d6", "re", ":", "Re: "};
        Random random = new Random(2047L);
        for (int round = 0; round < 60000; round++) {
            StringBuilder sb = new StringBuilder();
            int n = random.nextInt(9);
            for (int i = 0; i < n; i++) {
                sb.append(pieces[random.nextInt(pieces.length)]);
            }
            String raw = sb.toString();
            assertEquals("extract [" + raw + "]", BaseSubjectOracle.extract(raw),
                    BaseSubject.extract(raw));
            assertEquals("reply [" + raw + "]", BaseSubjectOracle.isReplyOrForward(raw),
                    BaseSubject.isReplyOrForward(raw));
        }
    }

    @Test(timeout = 20000)
    public void aSubjectOfMillionsOfLeadersIsLinear() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 300000; i++) {
            sb.append("Re:");
        }
        sb.append(" x");
        assertEquals("x", BaseSubject.extract(sb.toString()));
        // a wrapper inside a wrapper is a blob up to its first closing
        // bracket, as it was before, leaving the rest of the brackets
        StringBuilder wrapped = new StringBuilder();
        for (int i = 0; i < 100000; i++) {
            wrapped.append("[Fwd: ");
        }
        wrapped.append("y");
        for (int i = 0; i < 100000; i++) {
            wrapped.append("]");
        }
        assertEquals(99999, BaseSubject.extract(wrapped.toString()).length());
        StringBuilder inside = new StringBuilder("[Fwd: ");
        for (int i = 0; i < 300000; i++) {
            inside.append("Re:");
        }
        inside.append(" x]");
        assertEquals("x", BaseSubject.extract(inside.toString()));
        StringBuilder trailers = new StringBuilder("z");
        for (int i = 0; i < 200000; i++) {
            trailers.append(" (fwd)");
        }
        assertEquals("z", BaseSubject.extract(trailers.toString()));
    }
}
