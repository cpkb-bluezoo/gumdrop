/*
 * ImapNotifySupport.java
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

import org.bluezoo.gumdrop.StorageExecutor;
import org.bluezoo.gumdrop.mailbox.Mailbox;
import org.bluezoo.gumdrop.mailbox.MailboxChange;
import org.bluezoo.gumdrop.mailbox.MailboxStore;

import java.io.IOException;
import java.text.ParseException;
import java.util.ResourceBundle;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;

/**
 * RFC 5465 NOTIFY subscription state and delivery for one IMAP session.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public final class ImapNotifySupport {

    private static final ResourceBundle L10N =
            ResourceBundle.getBundle("org.bluezoo.gumdrop.imap.L10N");

    /** The most mailboxes or mailbox changes held before notifying. */
    private static final int MAX_WAITING_CHANGES = 1000;
    private static final int MAX_WATCHED_MAILBOXES = 128;

    private static final Set<ImapNotifyEventType> SUPPORTED_EVENTS =
            EnumSet.of(
                    ImapNotifyEventType.MESSAGE_NEW,
                    ImapNotifyEventType.MESSAGE_EXPUNGE,
                    ImapNotifyEventType.FLAG_CHANGE,
                    ImapNotifyEventType.MAILBOX_NAME,
                    ImapNotifyEventType.SUBSCRIPTION_CHANGE);

    private static final String SUPPORTED_EVENTS_BADEVENT =
            "BADEVENT (MessageNew MessageExpunge FlagChange MailboxName "
                    + "SubscriptionChange)";

    /**
     * Session callbacks into {@link ImapProtocolHandler}.
     */
    public interface Host {
        ImapListener getServer();

        MailboxStore getStore();

        Mailbox getSelectedMailbox();

        String getSelectedMailboxName();

        boolean isSelectedState();


        boolean isNotifyEnabled();

        boolean isCondstoreEnabled();

        boolean isQresyncEnabled();

        boolean canDeliverUnsolicited();

        void sendUntagged(String line) throws IOException;

        void sendTaggedOk(String tag, String message) throws IOException;

        void sendTaggedNo(String tag, String message) throws IOException;

        void sendTaggedBad(String tag, String message) throws IOException;

        void sendSelectedMailboxUpdates() throws IOException;

        /** Runs store work off the event loop; the callback comes back to it. */
        <T> void offload(Callable<T> op, StorageExecutor.Callback<T> callback);

        boolean isStorageBusy();

        String quoteMailboxName(String mailboxName);

    }

    private final Host host;
    private ImapNotifyRequest subscription;
    /** Whether a look at the store is under way; at most one is at a time. */
    private boolean looking;
    /** Mailboxes with messages changed that have not been looked at. */
    private final Map<String, Interest> changedMailboxes =
            new LinkedHashMap<String, Interest>();
    /** Mailboxes created, removed or re-subscribed, not yet listed. */
    private final List<MailboxChange> changedNames = new ArrayList<MailboxChange>();

    public ImapNotifySupport(Host host) {
        this.host = host;
    }

    public boolean hasActiveSubscription() {
        return subscription != null && subscription.getForm()
                == ImapNotifyRequest.Form.SET;
    }

    public void disconnected() {
        subscription = null;
        changedMailboxes.clear();
        changedNames.clear();
    }

    public void handleEnableNotify() {
        // Activation flag is set on the handler; nothing else here.
    }

    public void handleNotify(String tag, String args) throws IOException {
        if (!host.getServer().isEnableNOTIFY()) {
            host.sendTaggedBad(tag,
                    L10N.getString("imap.err.unknown_command"));
            return;
        }
        if (!host.isNotifyEnabled()) {
            host.sendTaggedNo(tag,
                    L10N.getString("imap.err.notify_not_enabled"));
            return;
        }
        if (args == null || args.trim().isEmpty()) {
            host.sendTaggedBad(tag,
                    L10N.getString("imap.err.invalid_arguments"));
            return;
        }
        ImapNotifyRequest request;
        try {
            request = new ImapNotifyParser(args).parse();
        } catch (ParseException e) {
            host.sendTaggedBad(tag,
                    L10N.getString("imap.err.notify_syntax"));
            return;
        }
        if (request.getForm() == ImapNotifyRequest.Form.NONE) {
            applySubscription(null);
            host.sendTaggedOk(tag, L10N.getString("imap.notify_complete"));
            return;
        }
        String validationError = validateSetRequest(request);
        if (validationError != null) {
            if (validationError.startsWith("BADEVENT:")) {
                host.sendTaggedNo(tag, validationError.substring(9));
            } else if (validationError.startsWith("BAD:")) {
                host.sendTaggedBad(tag, validationError.substring(4));
            } else if (validationError.startsWith("OVERFLOW")) {
                sendOverflow(tag);
            } else {
                host.sendTaggedNo(tag, validationError);
            }
            return;
        }
        final ImapNotifyRequest wanted = request;
        final String subscriptionTag = tag;
        final MailboxStore store = host.getStore();
        final String selected = host.getSelectedMailboxName();
        host.offload(new Callable<Observation>() {
            @Override
            public Observation call() throws IOException {
                return observeForCommand(store, selected, wanted);
            }
        }, new StorageExecutor.Callback<Observation>() {
            @Override
            public void completed(Observation observation) {
                try {
                    subscribed(subscriptionTag, wanted, observation);
                } catch (IOException e) {
                    failed(e);
                }
            }

            @Override
            public void failed(Throwable error) {
                try {
                    host.sendTaggedNo(subscriptionTag,
                            L10N.getString("imap.err.notify_failed"));
                } catch (IOException e) {
                    // the connection is closing
                }
            }
        });
    }

    /** What the store showed when a NOTIFY command asked. Runs off the loop. */
    private static Observation observeForCommand(MailboxStore store, String selected,
            ImapNotifyRequest request) throws IOException {
        Observation observation = new Observation();
        if (store == null) {
            return observation;
        }
        Map<String, Interest> watched = resolveWatched(store, selected, request);
        observation.overflow = watched.size() > MAX_WATCHED_MAILBOXES;
        if (!observation.overflow && request.isStatusIndicator()) {
            snapshot(store, selected, watched, observation);
        }
        return observation;
    }

    /** The store has been looked at: answer the NOTIFY command. */
    private void subscribed(String tag, ImapNotifyRequest request,
            Observation observation) throws IOException {
        if (observation.overflow) {
            sendOverflow(tag);
            return;
        }
        applySubscription(request);
        for (int i = 0; i < observation.names.size(); i++) {
            String name = observation.names.get(i);
            MailboxWatchState state = observation.states.get(i);
            host.sendUntagged(buildStatusLine(name, state, true, true));
        }
        if (host.isSelectedState() && host.getSelectedMailbox() != null) {
            host.sendSelectedMailboxUpdates();
        }
        host.sendTaggedOk(tag, L10N.getString("imap.notify_complete"));
    }

    private void sendOverflow(String tag) throws IOException {
        host.sendTaggedNo(tag, "[NOTIFICATIONOVERFLOW] "
                + L10N.getString("imap.err.notify_overflow"));
    }

    private void applySubscription(ImapNotifyRequest request) {
        changedMailboxes.clear();
        changedNames.clear();
        subscription = request;
    }

    private String validateSetRequest(ImapNotifyRequest request) {
        boolean sawSelected = false;
        Set<ImapNotifyEventType> requestedUnsupported =
                new LinkedHashSet<ImapNotifyEventType>();
        for (ImapNotifyEventGroup group : request.getEventGroups()) {
            ImapNotifyMailboxFilter filter = group.getMailboxFilter();
            if (filter.affectsSelectedMailbox()) {
                if (sawSelected) {
                    return "BAD:"
                            + L10N.getString("imap.err.notify_one_selected");
                }
                sawSelected = true;
            }
            if (group.isEventsNone()) {
                continue;
            }
            for (ImapNotifyEventSpec spec : group.getEvents()) {
                ImapNotifyEventType type = spec.getType();
                if (!SUPPORTED_EVENTS.contains(type)) {
                    requestedUnsupported.add(type);
                }
                if (filter.affectsSelectedMailbox() && !type.isMessageEvent()) {
                    return "BAD:"
                            + L10N.getString("imap.err.notify_selected_events");
                }
            }
            if (!group.isEventsNone()) {
                String pairError = validateMessageEventPairing(group.getEvents());
                if (pairError != null) {
                    return "BAD:" + pairError;
                }
            }
        }
        if (!requestedUnsupported.isEmpty()) {
            return "BADEVENT:" + SUPPORTED_EVENTS_BADEVENT;
        }
        // the names a client spells out are bounded before the store is asked
        // about any of them
        int named = 0;
        for (ImapNotifyEventGroup group : request.getEventGroups()) {
            ImapNotifyMailboxFilter filter = group.getMailboxFilter();
            if (filter.getMailboxNames() != null) {
                named += filter.getMailboxNames().size();
            }
        }
        if (named > MAX_WATCHED_MAILBOXES) {
            return "OVERFLOW";
        }
        return null;
    }

    private static String validateMessageEventPairing(
            List<ImapNotifyEventSpec> events) {
        boolean messageNew = false;
        boolean messageExpunge = false;
        boolean flagChange = false;
        for (ImapNotifyEventSpec spec : events) {
            ImapNotifyEventType type = spec.getType();
            if (type == ImapNotifyEventType.MESSAGE_NEW) {
                messageNew = true;
            } else if (type == ImapNotifyEventType.MESSAGE_EXPUNGE) {
                messageExpunge = true;
            } else if (type == ImapNotifyEventType.FLAG_CHANGE) {
                flagChange = true;
            }
        }
        if ((messageNew || messageExpunge)
                && !(messageNew && messageExpunge)) {
            return L10N.getString("imap.err.notify_message_pair");
        }
        if (flagChange && !(messageNew && messageExpunge)) {
            return L10N.getString("imap.err.notify_flag_requires_messages");
        }
        return null;
    }

    /**
     * A store has changed something. Notes what a subscription wants to hear
     * of it, then sends what it can. Changes to the selected mailbox are the
     * connection's to report, not this class's.
     */
    void changed(MailboxChange change) throws IOException {
        if (!hasActiveSubscription()) {
            return;
        }
        if (change.getUniqueId() == null) {
            changedNames.add(change);
        } else {
            String name = change.getMailboxName();
            if (host.isSelectedState()
                    && name.equalsIgnoreCase(host.getSelectedMailboxName())) {
                return;
            }
            Interest interest = changedMailboxes.get(name);
            if (interest == null) {
                interest = new Interest();
                changedMailboxes.put(name, interest);
            }
            if (change.getType() == MailboxChange.Type.FLAGS_CHANGED) {
                interest.flags = true;
            } else {
                interest.messages = true;
            }
        }
        if (changedMailboxes.size() + changedNames.size() > MAX_WAITING_CHANGES) {
            applySubscription(null);
            host.sendUntagged("OK [NOTIFICATIONOVERFLOW] "
                    + L10N.getString("imap.err.notify_overflow"));
            return;
        }
        flush();
    }

    /** Whether changes to the selected mailbox are to be sent unasked. */
    boolean wantsSelectedUpdates() {
        return hasActiveSubscription() && wantsSelectedMessageEvents();
    }

    /**
     * Looks at what has changed, if anything has and the connection is free
     * to. Called when a change arrives and when the connection stops being
     * busy.
     */
    void flush() {
        if (looking || !hasActiveSubscription()
                || (changedMailboxes.isEmpty() && changedNames.isEmpty())
                || !host.canDeliverUnsolicited() || host.isStorageBusy()) {
            return;
        }
        final MailboxStore store = host.getStore();
        if (store == null) {
            return;
        }
        final ImapNotifyRequest watching = subscription;
        final Map<String, Interest> mailboxes =
                new LinkedHashMap<String, Interest>(changedMailboxes);
        final List<MailboxChange> names = new ArrayList<MailboxChange>(changedNames);
        changedMailboxes.clear();
        changedNames.clear();
        looking = true;
        host.offload(new Callable<Observation>() {
            @Override
            public Observation call() throws IOException {
                return observeChanges(store, watching, mailboxes, names);
            }
        }, new StorageExecutor.Callback<Observation>() {
            @Override
            public void completed(Observation observation) {
                looking = false;
                if (subscription == watching) {
                    try {
                        report(observation);
                    } catch (IOException e) {
                        // Best effort; connection may be closing.
                    }
                }
                flush();
            }

            @Override
            public void failed(Throwable error) {
                looking = false;
            }
        });
    }

    /**
     * Keeps of the changes those the subscription's filters name, and looks
     * at the mailboxes whose messages changed. Runs off the event loop.
     */
    private static Observation observeChanges(MailboxStore store,
            ImapNotifyRequest request, Map<String, Interest> mailboxes,
            List<MailboxChange> names) throws IOException {
        Observation observation = new Observation();
        String delimiter = String.valueOf(store.getHierarchyDelimiter());
        observation.delimiter = delimiter;
        Set<String> subscribed = null;
        for (ImapNotifyEventGroup group : request.getEventGroups()) {
            if (group.getMailboxFilter().getKind()
                    == ImapNotifyMailboxFilter.Kind.SUBSCRIBED) {
                subscribed = new LinkedHashSet<String>(store.listSubscribed("", "*"));
                break;
            }
        }
        for (Map.Entry<String, Interest> entry : mailboxes.entrySet()) {
            String name = entry.getKey();
            Interest changed = entry.getValue();
            Set<ImapNotifyEventType> wanted =
                    wantedFor(request, name, delimiter, subscribed, false);
            Interest report = new Interest();
            report.messages = changed.messages
                    && (wanted.contains(ImapNotifyEventType.MESSAGE_NEW)
                    || wanted.contains(ImapNotifyEventType.MESSAGE_EXPUNGE));
            report.flags = changed.flags
                    && wanted.contains(ImapNotifyEventType.FLAG_CHANGE);
            if (report.messages || report.flags) {
                MailboxWatchState state = snapshotMailbox(store, name);
                if (state != null) {
                    observation.names.add(name);
                    observation.states.add(state);
                    observation.interests.add(report);
                }
            }
        }
        for (MailboxChange change : names) {
            boolean subscription = change.getType() == MailboxChange.Type.SUBSCRIBED
                    || change.getType() == MailboxChange.Type.UNSUBSCRIBED;
            ImapNotifyEventType event = subscription
                    ? ImapNotifyEventType.SUBSCRIPTION_CHANGE
                    : ImapNotifyEventType.MAILBOX_NAME;
            // a name just unsubscribed is no longer in the list to match
            boolean wanted = wantedFor(request, change.getMailboxName(), delimiter,
                    subscribed, subscription).contains(event);
            if (!wanted && change.getNewName() != null) {
                wanted = wantedFor(request, change.getNewName(), delimiter,
                        subscribed, false).contains(event);
            }
            if (wanted) {
                observation.listed.add(change);
            }
        }
        return observation;
    }

    /** The events a request asks for about one mailbox. */
    private static Set<ImapNotifyEventType> wantedFor(ImapNotifyRequest request,
            String name, String delimiter, Set<String> subscribed,
            boolean subscriptionChange) {
        Set<ImapNotifyEventType> wanted = EnumSet.noneOf(ImapNotifyEventType.class);
        for (ImapNotifyEventGroup group : request.getEventGroups()) {
            ImapNotifyMailboxFilter filter = group.getMailboxFilter();
            if (group.isEventsNone() || filter.affectsSelectedMailbox()) {
                continue;
            }
            boolean matches = false;
            switch (filter.getKind()) {
                case PERSONAL:
                case INBOXES:
                    matches = true;
                    break;
                case SUBSCRIBED:
                    matches = subscriptionChange
                            || (subscribed != null && subscribed.contains(name));
                    break;
                case SUBTREE:
                    for (String root : filter.getMailboxNames()) {
                        matches |= name.equals(root) || name.startsWith(root + delimiter);
                    }
                    break;
                case MAILBOXES:
                    matches = filter.getMailboxNames().contains(name);
                    break;
                default:
                    break;
            }
            if (matches) {
                for (ImapNotifyEventSpec spec : group.getEvents()) {
                    wanted.add(spec.getType());
                }
            }
        }
        return wanted;
    }

    /** Sends STATUS for changed messages and LIST for changed names. */
    private void report(Observation observation) throws IOException {
        for (int i = 0; i < observation.names.size(); i++) {
            String name = observation.names.get(i);
            MailboxWatchState state = observation.states.get(i);
            if (observation.interests.get(i).messages) {
                host.sendUntagged(buildStatusLine(name, state,
                        true, host.isCondstoreEnabled()));
            } else if (host.isCondstoreEnabled()) {
                host.sendUntagged(buildStatusLine(name, state, false, true));
            }
        }
        for (MailboxChange change : observation.listed) {
            sendList(change, observation.delimiter);
        }
    }

    /** RFC 5465 sections 5.4 and 5.5: a LIST response for a changed name. */
    private void sendList(MailboxChange change, String delimiter) throws IOException {
        String name = change.getMailboxName();
        String attributes = "";
        String extended = "";
        switch (change.getType()) {
            case MAILBOX_DELETED:
                attributes = "\\NonExistent";
                break;
            case SUBSCRIBED:
                attributes = "\\Subscribed";
                break;
            case MAILBOX_RENAMED:
                extended = " (\"OLDNAME\" (" + host.quoteMailboxName(name) + "))";
                name = change.getNewName();
                break;
            default:
                break;
        }
        host.sendUntagged("LIST (" + attributes + ") \"" + delimiter + "\" "
                + host.quoteMailboxName(name) + extended);
    }

    private boolean wantsSelectedMessageEvents() {
        for (ImapNotifyEventGroup group : subscription.getEventGroups()) {
            if (!group.getMailboxFilter().affectsSelectedMailbox()
                    || group.isEventsNone()) {
                continue;
            }
            for (ImapNotifyEventSpec spec : group.getEvents()) {
                ImapNotifyEventType type = spec.getType();
                if (type == ImapNotifyEventType.MESSAGE_NEW
                        || type == ImapNotifyEventType.MESSAGE_EXPUNGE
                        || type == ImapNotifyEventType.FLAG_CHANGE) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * The mailboxes a subscription watches, apart from the selected one,
     * and what it wants to hear about each. Each filter is resolved once,
     * and the whole store is listed at most once for all of them. Runs off
     * the event loop.
     */
    private static Map<String, Interest> resolveWatched(MailboxStore store,
            String selected, ImapNotifyRequest request) throws IOException {
        Map<String, Interest> watched = new LinkedHashMap<String, Interest>();
        Map<ImapNotifyMailboxFilter.Kind, Set<String>> listed =
                new HashMap<ImapNotifyMailboxFilter.Kind, Set<String>>();
        for (ImapNotifyEventGroup group : request.getEventGroups()) {
            ImapNotifyMailboxFilter filter = group.getMailboxFilter();
            if (group.isEventsNone() || filter.affectsSelectedMailbox()) {
                continue;
            }
            ImapNotifyMailboxFilter.Kind kind = filter.getKind();
            // filters that name no mailboxes come to the same each time
            boolean whole = kind == ImapNotifyMailboxFilter.Kind.PERSONAL
                    || kind == ImapNotifyMailboxFilter.Kind.INBOXES
                    || kind == ImapNotifyMailboxFilter.Kind.SUBSCRIBED;
            Set<String> names = whole ? listed.get(kind) : null;
            if (names == null) {
                names = resolveFilter(store, filter);
                if (whole) {
                    listed.put(kind, names);
                }
            }
            for (String name : names) {
                if (selected != null && name.equalsIgnoreCase(selected)) {
                    continue;
                }
                Interest interest = watched.get(name);
                if (interest == null) {
                    interest = new Interest();
                    watched.put(name, interest);
                }
                for (ImapNotifyEventSpec spec : group.getEvents()) {
                    ImapNotifyEventType type = spec.getType();
                    interest.messages |= type.isMessageEvent();
                    interest.flags |= type == ImapNotifyEventType.FLAG_CHANGE;
                }
            }
        }
        return watched;
    }

    /**
     * Looks at each watched mailbox, up to as many as a subscription may
     * name; mailboxes created since it was made can take it past that.
     * Runs off the event loop.
     */
    private static void snapshot(MailboxStore store, String selected,
            Map<String, Interest> watched, Observation observation) {
        int looked = 0;
        for (Map.Entry<String, Interest> entry : watched.entrySet()) {
            if (looked++ >= MAX_WATCHED_MAILBOXES) {
                break;
            }
            MailboxWatchState state = snapshotMailbox(store, entry.getKey());
            if (state != null) {
                observation.names.add(entry.getKey());
                observation.states.add(state);
                observation.interests.add(entry.getValue());
            }
        }
    }

    private static Set<String> resolveFilter(MailboxStore store,
            ImapNotifyMailboxFilter filter) throws IOException {
        Set<String> names = new LinkedHashSet<String>();
        switch (filter.getKind()) {
            case PERSONAL:
                names.addAll(store.listMailboxes("", "*"));
                break;
            case INBOXES:
                names.addAll(store.listMailboxes("", "*"));
                break;
            case SUBSCRIBED:
                names.addAll(store.listSubscribed("", "*"));
                break;
            case SUBTREE:
                for (String root : filter.getMailboxNames()) {
                    names.add(root);
                    String pattern = root + store.getHierarchyDelimiter() + "%";
                    names.addAll(store.listMailboxes("", pattern));
                }
                break;
            case MAILBOXES:
                for (String name : filter.getMailboxNames()) {
                    try {
                        store.openMailbox(name, true).close(true);
                        names.add(name);
                    } catch (IOException e) {
                        // RFC 5465: ignore non-existent mailboxes.
                    }
                }
                break;
            default:
                break;
        }
        return names;
    }

    private static String normalizeMailboxName(String name) {
        if ("INBOX".equalsIgnoreCase(name)) {
            return "INBOX";
        }
        return name;
    }

    private static MailboxWatchState snapshotMailbox(MailboxStore store,
            String name) {
        try {
            Mailbox mailbox = store.openMailbox(name, true);
            try {
                MailboxWatchState state = new MailboxWatchState();
                state.messageCount = mailbox.getMessageCount();
                state.uidNext = mailbox.getUidNext();
                state.uidValidity = mailbox.getUidValidity();
                state.highestModseq = mailbox.getHighestModSeq();
                return state;
            } finally {
                mailbox.close(true);
            }
        } catch (IOException e) {
            return null;
        }
    }

    private String buildStatusLine(String mailboxName, MailboxWatchState state,
            boolean messageItems, boolean includeModseq) throws IOException {
        StringBuilder sb = new StringBuilder();
        sb.append("STATUS ");
        sb.append(host.quoteMailboxName(mailboxName));
        sb.append(" (");
        boolean first = true;
        if (messageItems) {
            first = appendStatusItem(sb, first, "MESSAGES", state.messageCount);
            first = appendStatusItem(sb, first, "UIDNEXT", state.uidNext);
            first = appendStatusItem(sb, first, "UIDVALIDITY",
                    state.uidValidity);
        }
        if (includeModseq && host.isCondstoreEnabled()) {
            first = appendStatusItem(sb, first, "HIGHESTMODSEQ",
                    state.highestModseq);
        }
        sb.append(')');
        return sb.toString();
    }

    private static boolean appendStatusItem(StringBuilder sb, boolean first,
            String name, long value) {
        if (!first) {
            sb.append(' ');
        }
        sb.append(name).append(' ').append(value);
        return false;
    }

    /** What a subscription wants to hear about one mailbox. */
    private static final class Interest {
        boolean messages;
        boolean flags;
    }

    /** What a storage thread saw: the lists run in parallel. */
    private static final class Observation {
        boolean overflow;
        String delimiter;
        final List<MailboxChange> listed = new ArrayList<MailboxChange>();
        final List<String> names = new ArrayList<String>();
        final List<MailboxWatchState> states = new ArrayList<MailboxWatchState>();
        final List<Interest> interests = new ArrayList<Interest>();
    }

    private static final class MailboxWatchState {
        int messageCount;
        long uidNext;
        long uidValidity;
        long highestModseq;
    }
}
