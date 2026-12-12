/*
 * ReferencesThreader.java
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

import java.io.IOException;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * RFC 5256 REFERENCES threading.
 *
 * <p>The shape of a thread is chosen by the senders of its messages, through
 * their References headers, so nothing here may cost more than the number of
 * messages warrants. The tree is walked with explicit stacks, never by
 * recursion that a long chain of replies could overflow, and each step that
 * would otherwise search a whole list (the subject of a thread, a position
 * among siblings) uses a table or a remembered position instead. One bound
 * is a departure from the RFC: a message is not made the child of a message
 * more than {@link #MAX_DEPTH} levels deep, and starts a thread of its own
 * instead.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public final class ReferencesThreader {

    /**
     * The deepest ancestry followed when checking that a link would not
     * make a loop. Past it a link is refused, which bounds that check, and
     * with it the time taken by a References header that chains thousands
     * of messages together.
     */
    static final int MAX_DEPTH = 1000;

    private ReferencesThreader() {
    }

    public static List<ThreadBranch> thread(Mailbox mailbox,
            List<Integer> matches) throws IOException {
        if (matches.isEmpty()) {
            return new ArrayList<>();
        }
        List<Integer> seqOrder = new ArrayList<>(matches);
        seqOrder.sort(new Comparator<Integer>() {
            @Override
            public int compare(Integer a, Integer b) {
                return a.compareTo(b);
            }
        });

        List<ThreadMessageRecord> records =
                ThreadMessageRecord.load(mailbox, seqOrder);
        Map<String, RefNode> byId = new HashMap<>();
        RefNode root = new RefNode(null);
        Set<String> canonicalIds = new HashSet<>();

        for (ThreadMessageRecord rec : records) {
            String id = rec.messageId;
            if (canonicalIds.contains(id)) {
                id = ThreadHeaders.syntheticId(rec.sequenceNumber);
            } else {
                canonicalIds.add(id);
            }
            RefNode node = byId.get(id);
            if (node == null) {
                node = new RefNode(rec);
                node.messageId = id;
                byId.put(id, node);
            } else {
                node.attach(rec);
            }

            RefNode prev = null;
            for (String refId : rec.references) {
                RefNode refNode = byId.get(refId);
                if (refNode == null) {
                    refNode = new RefNode(null);
                    refNode.messageId = refId;
                    refNode.dummy = true;
                    byId.put(refId, refNode);
                }
                if (prev != null) {
                    linkIfAllowed(prev, refNode);
                }
                prev = refNode;
            }
            if (prev != null) {
                if (node.parent != null && node.parent != root) {
                    unlink(node);
                }
                linkIfAllowed(prev, node);
            }
        }

        for (RefNode node : byId.values()) {
            if (node.parent == null) {
                linkIfAllowed(root, node);
            }
        }

        pruneDummies(root);
        rememberSortDates(root);
        root.children.sort(sentDateComparator());
        mergeBySubject(root);
        sortSiblingsYoungestFirst(root);

        List<ThreadBranch> out = new ArrayList<>();
        for (RefNode child : root.children) {
            ThreadBranch branch = toBranch(child);
            if (branch != null) {
                out.add(branch);
            }
        }
        return out;
    }

    private static void linkIfAllowed(RefNode parent, RefNode child) {
        if (parent == child || wouldCreateLoop(parent, child)) {
            return;
        }
        if (child.parent != null) {
            if (child.parent == parent) {
                return;
            }
            unlink(child);
        }
        parent.children.add(child);
        child.parent = parent;
    }

    /**
     * Returns whether making {@code child} a child of {@code parent} would
     * make a loop, or would go deeper than {@link #MAX_DEPTH} levels.
     */
    private static boolean wouldCreateLoop(RefNode parent, RefNode child) {
        int steps = 0;
        RefNode walk = parent;
        while (walk != null) {
            if (walk == child) {
                return true;
            }
            if (++steps > MAX_DEPTH) {
                return true;
            }
            walk = walk.parent;
        }
        return false;
    }

    private static void unlink(RefNode child) {
        RefNode parent = child.parent;
        if (parent == null) {
            return;
        }
        if (parent.slotted) {
            parent.children.set(child.slot, null);
        } else {
            parent.children.remove(child);
        }
        child.parent = null;
    }

    /**
     * Returns the nodes of the tree below {@code root}, each after all the
     * nodes below it.
     */
    private static List<RefNode> childrenFirst(RefNode root) {
        List<RefNode> out = new ArrayList<>();
        ArrayDeque<RefNode> stack = new ArrayDeque<RefNode>();
        stack.push(root);
        while (!stack.isEmpty()) {
            RefNode node = stack.pop();
            out.add(node);
            for (RefNode child : node.children) {
                stack.push(child);
            }
        }
        Collections.reverse(out);
        return out;
    }

    private static void pruneDummies(RefNode root) {
        for (RefNode node : childrenFirst(root)) {
            pruneDummyChildren(node);
        }
    }

    /**
     * Replaces the dummy children of {@code node} that have no children by
     * nothing, and those that have by their own children, in one pass over
     * the list of children.
     */
    private static void pruneDummyChildren(RefNode node) {
        boolean any = false;
        for (RefNode child : node.children) {
            if (child.dummy) {
                any = true;
                break;
            }
        }
        if (!any) {
            return;
        }
        List<RefNode> kept = new ArrayList<>(node.children.size());
        for (RefNode child : node.children) {
            if (!child.dummy) {
                kept.add(child);
                continue;
            }
            if (child.children.isEmpty()) {
                child.parent = null;
                continue;
            }
            // RFC 5256 section 2.2: do not promote the children of a
            // dummy if that would make several of them children of the
            // root; they stay together under the dummy.
            if (node.parent == null && child.children.size() > 1) {
                kept.add(child);
                continue;
            }
            for (RefNode grand : child.children) {
                grand.parent = node;
                kept.add(grand);
            }
            child.children.clear();
            child.parent = null;
        }
        node.children.clear();
        node.children.addAll(kept);
    }

    private static Comparator<RefNode> sentDateComparator() {
        return new Comparator<RefNode>() {
            @Override
            public int compare(RefNode a, RefNode b) {
                int c = a.sortDate.compareTo(b.sortDate);
                if (c != 0) {
                    return c;
                }
                return Integer.compare(seqOrMax(a), seqOrMax(b));
            }
        };
    }

    /**
     * The date a node sorts by: its message's, or for a node with none
     * that of its first child. Children must have theirs already.
     */
    private static Instant sentDateForSort(RefNode node) {
        if (node.record != null) {
            return node.record.sentDate;
        }
        if (!node.children.isEmpty()) {
            return node.children.get(0).sortDate;
        }
        return Instant.EPOCH;
    }

    private static void rememberSortDates(RefNode root) {
        for (RefNode node : childrenFirst(root)) {
            node.sortDate = sentDateForSort(node);
        }
    }

    private static int seqOrMax(RefNode node) {
        return node.record != null ? node.record.sequenceNumber
                : Integer.MAX_VALUE;
    }

    private static void mergeBySubject(RefNode root) {
        // The thread's subject, as a key that is equal for subjects that
        // collate equal
        Map<String, RefNode> subjectTable = new HashMap<>();
        List<RefNode> top = new ArrayList<>(root.children);
        for (int i = 0; i < top.size(); i++) {
            top.get(i).slot = i;
        }
        for (RefNode child : top) {
            String subj = threadSubject(child);
            if (subj.isEmpty()) {
                continue;
            }
            String key = ImapUnicodeCasemap.key(subj);
            RefNode existing = subjectTable.get(key);
            if (existing == null) {
                subjectTable.put(key, child);
                continue;
            }
            if (!existing.dummy
                    && (child.dummy || (existing.record != null
                            && existing.record.replyOrForward
                            && child.record != null
                            && !child.record.replyOrForward))) {
                subjectTable.put(key, child);
            }
        }
        // Taking a thread out of the root is then a mark in its place, not
        // a search and a shift of everything after it
        root.slotted = true;
        for (RefNode child : top) {
            String subj = threadSubject(child);
            if (subj.isEmpty()) {
                continue;
            }
            String key = ImapUnicodeCasemap.key(subj);
            RefNode tableNode = subjectTable.get(key);
            if (tableNode == null) {
                continue;
            }
            if (tableNode == child) {
                continue;
            }
            mergePair(tableNode, child, subjectTable, key);
        }
        root.slotted = false;
        List<RefNode> kept = new ArrayList<>(root.children.size());
        for (RefNode child : root.children) {
            if (child != null) {
                kept.add(child);
            }
        }
        root.children.clear();
        root.children.addAll(kept);
    }

    private static void mergePair(RefNode tableNode, RefNode current,
            Map<String, RefNode> subjectTable, String key) {
        if (tableNode.dummy && current.dummy) {
            for (RefNode c : new ArrayList<>(current.children)) {
                unlink(c);
                linkIfAllowed(tableNode, c);
            }
            unlink(current);
            return;
        }
        if (tableNode.dummy && !current.dummy) {
            linkIfAllowed(tableNode, current);
            return;
        }
        if (current.record != null && current.record.replyOrForward
                && tableNode.record != null
                && !tableNode.record.replyOrForward) {
            linkIfAllowed(tableNode, current);
            return;
        }
        RefNode dummy = new RefNode(null);
        dummy.messageId = ThreadHeaders.syntheticId(-1);
        dummy.dummy = true;
        RefNode parent = tableNode.parent;
        boolean inSlots = parent.slotted;
        int idx = inSlots ? tableNode.slot : parent.children.indexOf(tableNode);
        unlink(tableNode);
        unlink(current);
        linkIfAllowed(dummy, tableNode);
        linkIfAllowed(dummy, current);
        if (inSlots) {
            parent.children.set(idx, dummy);
            dummy.slot = idx;
        } else {
            parent.children.add(idx, dummy);
        }
        dummy.parent = parent;
        subjectTable.put(key, dummy);
    }

    private static String threadSubject(RefNode node) {
        RefNode walk = node;
        while (true) {
            if (walk.record != null && !walk.record.baseSubject.isEmpty()) {
                return walk.record.baseSubject;
            }
            if (walk.children.isEmpty()) {
                return "";
            }
            walk = walk.children.get(0);
        }
    }

    private static void sortSiblingsYoungestFirst(RefNode root) {
        Comparator<RefNode> byDate = sentDateComparator();
        for (RefNode node : childrenFirst(root)) {
            if (node.children.size() > 1) {
                node.children.sort(byDate);
            }
            node.sortDate = sentDateForSort(node);
        }
    }

    /**
     * Builds the branch that starts at {@code top}, or null if there is
     * nothing in it. A chain of nodes with one child each is one branch;
     * a node with several children has a nested branch for each.
     */
    private static ThreadBranch toBranch(RefNode top) {
        if (isEmpty(top)) {
            return null;
        }
        ThreadBranch first = new ThreadBranch();
        ArrayDeque<Object[]> pending = new ArrayDeque<Object[]>();
        pending.push(new Object[] {top, first});
        while (!pending.isEmpty()) {
            Object[] work = pending.pop();
            RefNode node = (RefNode) work[0];
            ThreadBranch branch = (ThreadBranch) work[1];
            while (true) {
                if (node.record != null) {
                    branch.addMember((long) node.record.sequenceNumber);
                }
                int count = node.children.size();
                if (count == 0) {
                    break;
                }
                if (count == 1) {
                    node = node.children.get(0);
                    continue;
                }
                // RFC 5256: a node with several children (including a
                // dummy parent) yields one nested branch per child
                for (int i = 0; i < count; i++) {
                    RefNode child = node.children.get(i);
                    if (isEmpty(child)) {
                        continue;
                    }
                    ThreadBranch nested = new ThreadBranch();
                    branch.addNested(nested);
                    pending.push(new Object[] {child, nested});
                }
                break;
            }
        }
        return first;
    }

    private static boolean isEmpty(RefNode node) {
        return node.record == null && node.children.isEmpty();
    }

    private static final class RefNode {
        String messageId;
        ThreadMessageRecord record;
        boolean dummy;
        RefNode parent;
        final List<RefNode> children = new ArrayList<>();
        /** The date this node sorts by, as sentDateForSort. */
        Instant sortDate = Instant.EPOCH;
        /** Whether children may hold null where one has been taken out. */
        boolean slotted;
        /** Where this node is in its parent's children while that is slotted. */
        int slot;

        RefNode(ThreadMessageRecord record) {
            attach(record);
        }

        void attach(ThreadMessageRecord rec) {
            if (rec == null) {
                dummy = true;
                return;
            }
            record = rec;
            dummy = false;
        }
    }
}
