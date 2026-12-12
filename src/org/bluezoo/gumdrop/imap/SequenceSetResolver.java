/*
 * SequenceSetResolver.java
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

import org.bluezoo.gumdrop.mailbox.Mailbox;
import org.bluezoo.gumdrop.mailbox.MessageSet;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * Resolves a message set of sequence numbers to the messages it names.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
final class SequenceSetResolver {

    private SequenceSetResolver() {
    }

    /**
     * Returns the numbers of the messages the set names that have not been
     * deleted, each once, in the order the set first names them.
     */
    static List<Integer> resolve(Mailbox mailbox, MessageSet seqSet)
            throws IOException {
        int msgCount = mailbox.getMessageCount();
        List<Integer> matching = new ArrayList<Integer>();
        CoveredRanges named = new CoveredRanges();
        for (MessageSet.Range range : seqSet.getRanges()) {
            long start = bound(range.getStart(), msgCount);
            long end = bound(range.getEnd(), msgCount);
            if (start > end) {
                long tmp = start;
                start = end;
                end = tmp;
            }
            for (int[] piece : named.add((int) start, (int) end)) {
                for (int msgNum = piece[0]; msgNum <= piece[1]; msgNum++) {
                    if (!mailbox.isDeleted(msgNum)) {
                        matching.add(Integer.valueOf(msgNum));
                    }
                }
            }
        }
        return matching;
    }

    private static long bound(long bound, int msgCount) {
        if (bound == MessageSet.WILDCARD) {
            return msgCount;
        }
        return Math.min(bound, msgCount);
    }
}
