/*
 * MboxUidList.java
 * Copyright (C) 2025 Chris Burdess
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

package org.bluezoo.gumdrop.mailbox.mbox;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.bluezoo.gumdrop.mailbox.Flag;

/**
 * The IMAP UIDs, flags and internal dates of an mbox file's messages, kept in a file beside it
 * since mbox has nowhere to record them. A message is known again by the hash of
 * its content; of identical messages the earlier takes the lower UID.
 *
 * <p>UIDs must ascend through the mailbox, so a message found after one with
 * a higher UID, which only a program reordering the file could cause, is
 * given a new one.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
final class MboxUidList {

    private static final String HEADER = "# gumdrop-mbox-uidlist v2";
    /** The first version, without flags, which is still read. */
    private static final String HEADER_1 = "# gumdrop-mbox-uidlist v1";
    /** How each permanent flag is written. */
    private static final Flag[] FLAGS =
        { Flag.DRAFT, Flag.FLAGGED, Flag.ANSWERED, Flag.SEEN, Flag.DELETED };
    private static final String LETTERS = "DFRST";

    private final Path path;
    private long uidValidity;
    private long uidNext = 1;
    private List<Long> uids = new ArrayList<Long>();
    private List<String> hashes = new ArrayList<String>();
    private Map<Long, OffsetDateTime> dates = new HashMap<Long, OffsetDateTime>();
    private Map<Long, Set<Flag>> flags = new HashMap<Long, Set<Flag>>();
    private boolean dirty;

    MboxUidList(Path mboxFile) {
        this.path = pathFor(mboxFile);
    }

    /** Where the list for an mbox file is kept. */
    static Path pathFor(Path mboxFile) {
        return mboxFile.resolveSibling(mboxFile.getFileName() + ".uidlist");
    }

    /**
     * Reads the list. A missing or unreadable one starts again under a new
     * UIDVALIDITY, which tells clients to forget the UIDs they had.
     */
    void load() throws IOException {
        uids.clear();
        hashes.clear();
        flags.clear();
        dates.clear();
        uidNext = 1;
        uidValidity = 0;
        if (Files.exists(path)) {
            BufferedReader in = Files.newBufferedReader(path, StandardCharsets.US_ASCII);
            try {
                String header = in.readLine();
                if (HEADER.equals(header) || HEADER_1.equals(header)) {
                    for (String line = in.readLine(); line != null; line = in.readLine()) {
                        int space = line.indexOf(' ');
                        String first = line.substring(0, Math.max(space, 0));
                        String rest = line.substring(space + 1);
                        if ("uidvalidity".equals(first)) {
                            uidValidity = Long.parseLong(rest);
                        } else if ("uidnext".equals(first)) {
                            uidNext = Long.parseLong(rest);
                        } else {
                            Long uid = Long.valueOf(first);
                            // hash, then flags, then date
                            String[] fields = rest.split(" ");
                            if (fields.length > 1) {
                                Set<Flag> set = parseFlags(fields[1]);
                                if (!set.isEmpty()) {
                                    flags.put(uid, set);
                                }
                            }
                            if (fields.length > 2) {
                                dates.put(uid, OffsetDateTime.parse(fields[2]));
                            }
                            uids.add(uid);
                            hashes.add(fields[0]);
                        }
                    }
                }
            } catch (NumberFormatException | DateTimeParseException e) {
                uidValidity = 0;
            } finally {
                in.close();
            }
        }
        if (uidValidity <= 0) {
            uids.clear();
            hashes.clear();
            flags.clear();
            dates.clear();
            uidNext = 1;
            uidValidity = System.currentTimeMillis() / 1000L;
            dirty = true;
        }
    }

    /**
     * Gives every message in the file its UID, keeping those already known,
     * and forgets the messages no longer there.
     *
     * @param content the content hashes, in file order
     * @return the UIDs, in the same order
     */
    long[] assign(List<String> content) {
        Map<String, Deque<Long>> known = new HashMap<String, Deque<Long>>();
        for (int i = 0; i < hashes.size(); i++) {
            Deque<Long> same = known.get(hashes.get(i));
            if (same == null) {
                same = new ArrayDeque<Long>(1);
                known.put(hashes.get(i), same);
            }
            same.add(uids.get(i));
        }
        long[] result = new long[content.size()];
        List<Long> assigned = new ArrayList<Long>(content.size());
        long last = 0;
        for (int i = 0; i < result.length; i++) {
            Deque<Long> same = known.get(content.get(i));
            Long uid = null;
            while (same != null && uid == null && !same.isEmpty()) {
                Long candidate = same.poll();
                if (candidate.longValue() > last) {
                    uid = candidate;
                }
            }
            if (uid == null) {
                uid = Long.valueOf(uidNext++);
            }
            last = uid.longValue();
            result[i] = last;
            assigned.add(uid);
        }
        if (!assigned.equals(uids) || !content.equals(hashes)) {
            uids = assigned;
            hashes = new ArrayList<String>(content);
            flags.keySet().retainAll(assigned);
            dates.keySet().retainAll(assigned);
            dirty = true;
        }
        return result;
    }

    /** Drops a message known to be going, so a twin does not take its UID. */
    void remove(long uid) {
        int i = uids.indexOf(Long.valueOf(uid));
        if (i >= 0) {
            uids.remove(i);
            hashes.remove(i);
            flags.remove(Long.valueOf(uid));
            dates.remove(Long.valueOf(uid));
            dirty = true;
        }
    }

    /** Writes the list, if it has changed, replacing the old one whole. */
    void save() throws IOException {
        if (!dirty) {
            return;
        }
        Path temp = path.resolveSibling(path.getFileName() + ".tmp");
        BufferedWriter out = Files.newBufferedWriter(temp, StandardCharsets.US_ASCII);
        try {
            out.write(HEADER + "\n");
            out.write("uidvalidity " + uidValidity + "\n");
            out.write("uidnext " + uidNext + "\n");
            for (int i = 0; i < uids.size(); i++) {
                out.write(uids.get(i) + " " + hashes.get(i));
                Set<Flag> set = flags.get(uids.get(i));
                OffsetDateTime date = dates.get(uids.get(i));
                if (set != null || date != null) {
                    out.write(set == null ? " -" : " ");
                    for (int f = 0; set != null && f < FLAGS.length; f++) {
                        if (set.contains(FLAGS[f])) {
                            out.write(LETTERS.charAt(f));
                        }
                    }
                }
                if (date != null) {
                    out.write(" " + date);
                }
                out.write('\n');
            }
        } finally {
            out.close();
        }
        Files.move(temp, path, StandardCopyOption.REPLACE_EXISTING);
        dirty = false;
    }

    private static Set<Flag> parseFlags(String letters) {
        Set<Flag> set = EnumSet.noneOf(Flag.class);
        for (int i = 0; i < letters.length(); i++) {
            int at = LETTERS.indexOf(letters.charAt(i));
            if (at >= 0) {
                set.add(FLAGS[at]);
            }
        }
        return set;
    }

    /** A copy of the permanent flags of a message. */
    Set<Flag> getFlags(long uid) {
        Set<Flag> copy = EnumSet.noneOf(Flag.class);
        Set<Flag> set = flags.get(Long.valueOf(uid));
        if (set != null) {
            copy.addAll(set);
        }
        return copy;
    }

    /** Whether the message is listed. */
    boolean contains(long uid) {
        return uids.contains(Long.valueOf(uid));
    }

    /** Records the flags of a listed message; only permanent ones are kept. */
    void setFlags(long uid, Set<Flag> set) {
        Set<Flag> kept = EnumSet.noneOf(Flag.class);
        kept.addAll(set);
        kept.retainAll(Flag.permanentFlags());
        if (kept.equals(getFlags(uid))) {
            return;
        }
        if (kept.isEmpty()) {
            flags.remove(Long.valueOf(uid));
        } else {
            flags.put(Long.valueOf(uid), kept);
        }
        dirty = true;
    }

    /** When the message entered the mailbox, or null if not yet recorded. */
    OffsetDateTime getInternalDate(long uid) {
        return dates.get(Long.valueOf(uid));
    }

    void setInternalDate(long uid, OffsetDateTime date) {
        if (!date.equals(dates.put(Long.valueOf(uid), date))) {
            dirty = true;
        }
    }

    long getUidValidity() {
        return uidValidity;
    }

    long getUidNext() {
        return uidNext;
    }
}
