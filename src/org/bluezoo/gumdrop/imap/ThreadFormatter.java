/*
 * ThreadFormatter.java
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

import java.util.ArrayDeque;
import java.util.List;

/**
 * Serializes {@link ThreadBranch} trees into RFC 5256 THREAD data.
  * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public final class ThreadFormatter {

    private ThreadFormatter() {
    }

    public static String format(List<ThreadBranch> threads) {
        if (threads == null || threads.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (ThreadBranch thread : threads) {
            formatBranch(sb, thread);
        }
        return sb.toString();
    }

    /** A branch being written, and how many of its nested branches are done. */
    private static final class Frame {
        final ThreadBranch branch;
        final boolean hadMembers;
        int next;

        Frame(ThreadBranch branch) {
            this.branch = branch;
            this.hadMembers = !branch.getMembers().isEmpty();
        }
    }

    /**
     * Writes a branch and everything nested in it. The nesting of a thread
     * follows the References headers its senders chose, so it is walked with
     * a stack of its own, not by recursion that a deep thread could
     * overflow.
     */
    private static void formatBranch(StringBuilder sb, ThreadBranch root) {
        ArrayDeque<Frame> stack = new ArrayDeque<Frame>();
        stack.push(open(sb, root));
        while (!stack.isEmpty()) {
            Frame frame = stack.peek();
            List<ThreadBranch> nested = frame.branch.getNested();
            if (frame.next < nested.size()) {
                if (frame.next == 0 && frame.hadMembers) {
                    sb.append(' ');
                }
                stack.push(open(sb, nested.get(frame.next++)));
            } else {
                sb.append(')');
                stack.pop();
            }
        }
    }

    private static Frame open(StringBuilder sb, ThreadBranch branch) {
        sb.append('(');
        boolean first = true;
        for (Long num : branch.getMembers()) {
            if (!first) {
                sb.append(' ');
            }
            sb.append(num);
            first = false;
        }
        return new Frame(branch);
    }
}
