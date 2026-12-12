/*
 * MessageSorter.java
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
import org.bluezoo.gumdrop.mailbox.MessageContext;

import java.io.IOException;
import java.time.Instant;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * RFC 5256 SORT ordering over a list of matching message sequence numbers.
  * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public final class MessageSorter {

    private MessageSorter() {
    }

    /**
     * Sorts message numbers in place according to the sort program.
     *
     * <p>A message's sort keys are read once, before sorting, not each time
     * it is compared: sorting n messages compares about n log n pairs, and
     * reading a key means finding a header, decoding it and, for a subject,
     * stripping it down to its base.
     *
     * @param mailbox mailbox for message context access
     * @param messageNumbers modifiable list of sequence numbers to sort
     * @param sortProgram sort criteria in priority order
     */
    public static void sort(Mailbox mailbox, List<Integer> messageNumbers,
            List<SortCriterion> sortProgram) throws IOException {
        if (messageNumbers.size() < 2 || sortProgram.isEmpty()) {
            return;
        }
        final int criteria = sortProgram.size();
        final Map<Integer, Comparable<?>[]> keys =
                new HashMap<Integer, Comparable<?>[]>();
        for (Integer num : messageNumbers) {
            if (keys.containsKey(num)) {
                continue;
            }
            MessageContext ctx = mailbox.getMessageContext(num);
            Comparable<?>[] row = new Comparable<?>[criteria];
            for (int i = 0; i < criteria; i++) {
                row[i] = key(sortProgram.get(i).getKey(), ctx);
            }
            keys.put(num, row);
        }
        final boolean[] reverse = new boolean[criteria];
        for (int i = 0; i < criteria; i++) {
            reverse[i] = sortProgram.get(i).isReverse();
        }
        Collections.sort(messageNumbers, new Comparator<Integer>() {
            @Override
            @SuppressWarnings({"unchecked", "rawtypes"})
            public int compare(Integer a, Integer b) {
                Comparable<?>[] ka = keys.get(a);
                Comparable<?>[] kb = keys.get(b);
                for (int i = 0; i < criteria; i++) {
                    int c = ((Comparable) ka[i]).compareTo(kb[i]);
                    if (c != 0) {
                        return reverse[i] ? -c : c;
                    }
                }
                return a.compareTo(b);
            }
        });
    }

    /**
     * Reads the value a message sorts by for one key. A message that
     * cannot be read, or has no such header, sorts as an empty value.
     */
    private static Comparable<?> key(SortKey key, MessageContext ctx) {
        if (ctx == null) {
            return emptyKey(key);
        }
        try {
            switch (key) {
                case ARRIVAL:
                    return orEpoch(SortKeyAccess.arrival(ctx));
                case DATE:
                    return orEpoch(SortKeyAccess.date(ctx));
                case SIZE:
                    return Long.valueOf(SortKeyAccess.size(ctx));
                case SUBJECT:
                    return ImapUnicodeCasemap.key(SortKeyAccess.subject(ctx));
                case FROM:
                    return ImapUnicodeCasemap.key(SortKeyAccess.from(ctx));
                case TO:
                    return ImapUnicodeCasemap.key(SortKeyAccess.to(ctx));
                case CC:
                    return ImapUnicodeCasemap.key(SortKeyAccess.cc(ctx));
                default:
                    return Integer.valueOf(0);
            }
        } catch (IOException e) {
            return emptyKey(key);
        }
    }

    private static Comparable<?> emptyKey(SortKey key) {
        switch (key) {
            case ARRIVAL:
            case DATE:
                return Instant.EPOCH;
            case SIZE:
                return Long.valueOf(0L);
            case SUBJECT:
            case FROM:
            case TO:
            case CC:
                return "";
            default:
                return Integer.valueOf(0);
        }
    }

    private static Instant orEpoch(Instant instant) {
        return instant != null ? instant : Instant.EPOCH;
    }
}
