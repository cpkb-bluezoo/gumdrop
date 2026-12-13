/*
 * MaildirMailbox.java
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

package org.bluezoo.gumdrop.mailbox.maildir;

import org.bluezoo.gumdrop.mailbox.MailboxChange;
import org.bluezoo.gumdrop.mailbox.MailboxChangeHub;
import org.bluezoo.gumdrop.mailbox.BackgroundWarmSkippedException;
import org.bluezoo.gumdrop.mailbox.AsyncFileChannels;
import org.bluezoo.gumdrop.mailbox.AsyncMessageContent;
import org.bluezoo.gumdrop.mailbox.AsyncMessageWriter;
import org.bluezoo.gumdrop.mailbox.Flag;
import org.bluezoo.gumdrop.mailbox.Mailbox;
import org.bluezoo.gumdrop.mailbox.MailboxIdFile;
import org.bluezoo.gumdrop.mailbox.MailboxRuntime;
import org.bluezoo.gumdrop.mailbox.MessageContext;
import org.bluezoo.gumdrop.mailbox.index.MailboxIndexKey;
import org.bluezoo.gumdrop.mailbox.index.MailboxIndexer;
import org.bluezoo.gumdrop.mailbox.MessageDescriptor;
import org.bluezoo.gumdrop.mailbox.ParsedMessageContext;
import org.bluezoo.gumdrop.mailbox.SearchCriteria;
import org.bluezoo.gumdrop.mailbox.index.IndexedMessageContext;
import org.bluezoo.gumdrop.mailbox.index.MessageIndex;
import org.bluezoo.gumdrop.mailbox.index.MessageIndexBuilder;
import org.bluezoo.gumdrop.mailbox.index.MessageIndexEntry;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.AsynchronousFileChannel;
import java.nio.channels.Channels;
import java.nio.channels.CompletionHandler;
import java.nio.channels.FileChannel;
import java.nio.channels.ReadableByteChannel;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileTime;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.Collections;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.text.MessageFormat;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.ResourceBundle;
import java.util.Set;
import java.util.logging.Level;
import java.util.logging.Logger;
import org.bluezoo.gumdrop.mailbox.MailboxInUseException;

/**
 * Maildir format mailbox implementation.
 * 
 * <p>A Maildir mailbox consists of three subdirectories:
 * <ul>
 *   <li>{@code tmp/} - temporary files during delivery</li>
 *   <li>{@code new/} - newly delivered messages not yet seen by client</li>
 *   <li>{@code cur/} - messages that have been accessed</li>
 * </ul>
 * 
 * <p>Each message is stored as a separate file. Message metadata (flags,
 * size, timestamp) is encoded in the filename, so flag changes only
 * require a rename operation, not modifying file contents.
 * 
 * <p>This implementation is safe for concurrent access - multiple clients
 * can read the same mailbox simultaneously.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 * @see <a href="https://en.wikipedia.org/wiki/Maildir">Maildir on Wikipedia</a>
 */
public final class MaildirMailbox implements Mailbox {

    private static final Logger LOGGER = Logger.getLogger(MaildirMailbox.class.getName());
    private static final ResourceBundle L10N =
            ResourceBundle.getBundle("org.bluezoo.gumdrop.mailbox.L10N");

    private static final byte LF = '\n';
    private static final byte CR = '\r';

    /** Comparator for sorting message descriptors by UID. */
    private static final Comparator<MaildirMessageDescriptor> UID_COMPARATOR =
        new Comparator<MaildirMessageDescriptor>() {
            @Override
            public int compare(MaildirMessageDescriptor a, MaildirMessageDescriptor b) {
                return Long.compare(a.getUid(), b.getUid());
            }
        };

    private final Path maildirPath;
    private final Path curPath;
    private final Path newPath;
    private final Path tmpPath;
    private final String name;
    private final boolean readOnly;

    private MaildirUidList uidList;
    private MaildirKeywords keywords;

    /** RFC 8474 MAILBOXID for this mailbox; see {@link #getMailboxId()}. */
    private String mailboxId;

    /** Indexed messages, sorted by UID */
    private List<MaildirMessageDescriptor> messages;

    /** Maps UID to message descriptor */
    private Map<Long, MaildirMessageDescriptor> uidToMessage;

    /** Messages marked for deletion (by UID) */
    private Set<Long> deletedMessages;

    // uidList/keywords are assigned in the constructor from the shared
    // JvmMailboxGate for this maildir's canonical path (issue #293), not
    // constructed directly -- see the gate machinery below.

    /** Pending append data - FileChannel for direct write to temp file */
    private FileChannel appendChannel;
    private Path appendTempPath;
    private OffsetDateTime appendDate;
    private Set<Flag> appendFlags;
    private Set<String> appendKeywords;

    /** Search index for fast message searching */
    private MessageIndex searchIndex;

    /** Builder for creating index entries */
    private final MessageIndexBuilder indexBuilder;

    /** CONDSTORE: highest modification sequence */
    private long highestModSeq;

    /** CONDSTORE: per-UID modification sequence (uid -> modseq) */
    private Map<Long, Long> uidModSeq;

    /** CONDSTORE: true when modseq data needs to be persisted */
    private boolean modSeqDirty;

    /** QRESYNC: expunged UIDs with their last modseq (uid -> modseq) */
    private Map<Long, Long> expungedUids;

    /**
     * Per-canonical-path in-JVM gate tracking every concurrently-open
     * {@code MaildirMailbox} session on that maildir in this process, and
     * owning the {@link MaildirUidList}/{@link MaildirKeywords} instances
     * those sessions share (issue #293).
     *
     * <p>Unlike mbox, maildir has no OS file lock protecting a session, and
     * a naive private-per-session copy of {@code .uidlist}/{@code .keywords}
     * would let one session's save silently overwrite another's concurrent
     * UID/keyword assignment. Sharing one instance -- each internally
     * {@code synchronized}, see {@link MaildirUidList} -- removes that race
     * without needing to serialize sessions against each other for their
     * whole lifetime: the gate's own role narrows to (a) briefly
     * coordinating the one-time initial load, done once by whichever
     * session opens this path first, and (b) letting a background
     * index-warming job (issue #163) cheaply tell whether a live session
     * already has this maildir open, via {@link #refCount}, so it can skip
     * redundant work instead of blocking.
     */
    private static final Map<Path, JvmMailboxGate> JVM_GATES = new HashMap<>();

    private static final class JvmMailboxGate {
        int refCount;
        boolean loaded;
        MaildirUidList sharedUidList;
        MaildirKeywords sharedKeywords;
        /** RFC 8474 MAILBOXID, loaded/generated once alongside the UID list. */
        String sharedMailboxId;
        /** The view holding the right to remove messages, if any. */
        MaildirMailbox remover;
    }

    /** Whether a view holds the removal reservation for a maildir. */
    static synchronized boolean isRemovalReserved(Path maildir) throws IOException {
        if (!Files.exists(maildir)) {
            return false;
        }
        JvmMailboxGate g = JVM_GATES.get(maildir.toRealPath());
        return g != null && g.remover != null;
    }

    private Path gatePath;
    private JvmMailboxGate gate;

    private static synchronized JvmMailboxGate acquireGateRef(Path canonicalPath) {
        JvmMailboxGate g = JVM_GATES.get(canonicalPath);
        if (g == null) {
            g = new JvmMailboxGate();
            g.sharedUidList = new MaildirUidList(canonicalPath);
            g.sharedKeywords = new MaildirKeywords(canonicalPath);
            JVM_GATES.put(canonicalPath, g);
        }
        g.refCount++;
        return g;
    }

    private static synchronized void releaseGateRef(Path canonicalPath, JvmMailboxGate g) {
        g.refCount--;
        if (g.refCount == 0) {
            JVM_GATES.remove(canonicalPath, g);
        }
    }

    /**
     * Opens a Maildir mailbox.
     *
     * @param maildirPath the path to the Maildir directory
     * @param name the mailbox name
     * @param readOnly true for read-only access
     * @throws IOException if the mailbox cannot be opened
     */
    public MaildirMailbox(Path maildirPath, String name, boolean readOnly) throws IOException {
        this.maildirPath = maildirPath;
        this.curPath = maildirPath.resolve("cur");
        this.newPath = maildirPath.resolve("new");
        this.tmpPath = maildirPath.resolve("tmp");
        this.name = name;
        this.readOnly = readOnly;
        this.messages = new ArrayList<>();
        this.uidToMessage = new HashMap<>();
        this.deletedMessages = new HashSet<>();
        this.indexBuilder = new MessageIndexBuilder();

        // Ensure directories exist
        if (!readOnly) {
            Files.createDirectories(curPath);
            Files.createDirectories(newPath);
            Files.createDirectories(tmpPath);
        }

        gatePath = maildirPath.toRealPath();
        gate = acquireGateRef(gatePath);
        MailboxIndexer indexer = MailboxRuntime.getIndexer();
        if (indexer != null && indexer.isCurrentThread() && gate.refCount > 1) {
            // Background warming job (issue #163): a live session (or
            // another warming attempt) already has this maildir open and
            // will build/refresh state as a side effect of its own
            // opening, so warming here too is redundant -- skip rather
            // than duplicate the work.
            releaseGateRef(gatePath, gate);
            gate = null;
            throw new BackgroundWarmSkippedException(
                    "Mailbox busy, skipping background warm: " + maildirPath);
        }

        boolean initialized = false;
        try {
            // The shared UID list and keywords are loaded exactly once,
            // by whichever session is first to open this maildir; a
            // concurrent second session just waits here briefly for that
            // load, not for the first session's whole lifetime.
            synchronized (gate) {
                if (!gate.loaded) {
                    gate.sharedUidList.load();
                    gate.sharedKeywords.load();
                    gate.sharedMailboxId = loadOrCreateMailboxId();
                    gate.loaded = true;
                }
            }
            uidList = gate.sharedUidList;
            keywords = gate.sharedKeywords;
            mailboxId = gate.sharedMailboxId;

            // Scan and index messages
            scanMessages();

            // Load MODSEQ data (CONDSTORE/QRESYNC)
            this.uidModSeq = new HashMap<>();
            this.expungedUids = new HashMap<>();
            loadModSeqData();
            loadExpungedData();

            // Load or build search index
            loadOrBuildSearchIndex();
            initialized = true;
        } finally {
            if (!initialized) {
                releaseGateRef(gatePath, gate);
                gate = null;
            }
        }
    }

    /**
     * Scans the maildir for messages and builds the index.
     */
    private void scanMessages() throws IOException {
        messages.clear();
        uidToMessage.clear();

        // First, move any messages from new/ to cur/ (marking as seen by client)
        moveNewToCur();

        // Scan cur/ directory using lazy iteration
        List<MaildirMessageDescriptor> scanned = new ArrayList<>();

        try (DirectoryStream<Path> stream = Files.newDirectoryStream(curPath)) {
            for (Path filePath : stream) {
                if (!Files.isRegularFile(filePath)) {
                    continue;
                }

                String filename = filePath.getFileName().toString();
            
            // Skip hidden files
            if (filename.startsWith(".")) {
                continue;
            }

            try {
                MaildirFilename parsed = new MaildirFilename(filename);
                String baseFilename = parsed.getBaseFilename();
                
                // Get or assign UID
                long uid = uidList.getUid(baseFilename);
                if (uid < 0) {
                    uid = uidList.assignUid(baseFilename);
                }

                // Body offset is left unresolved here (UNKNOWN_BODY_OFFSET)
                // rather than eagerly scanned: scanning every file in cur/
                // means an open/list/UIDL-only client (never fetching a
                // body) still pays a FileChannel.open + up to 8KB read per
                // message. ensureBodyOffset() resolves and caches it lazily
                // on first actual content access instead.
                MaildirMessageDescriptor descriptor = new MaildirMessageDescriptor(
                    0, // Message number assigned later
                    uid,
                    filePath,
                    parsed
                );
                scanned.add(descriptor);
            } catch (IllegalArgumentException e) {
                LOGGER.log(Level.WARNING, MessageFormat.format(
                        L10N.getString("warn.skipping_invalid_maildir_file"), filename), e);
            }
        }
        } catch (IOException e) {
            LOGGER.log(Level.WARNING, L10N.getString("warn.error_scanning_cur_directory"), e);
            return;
        }

        // Sort by UID and assign message numbers
        Collections.sort(scanned, UID_COMPARATOR);
        
        int msgNum = 1;
        for (MaildirMessageDescriptor desc : scanned) {
            MaildirMessageDescriptor numbered =
                    desc.withMessageNumber(msgNum++);
            messages.add(numbered);
            uidToMessage.put(numbered.getUid(), numbered);
        }

        // Save UID list if new UIDs were assigned
        if (uidList.isDirty() && !readOnly) {
            uidList.save();
        }
    }

    /**
     * Moves messages from new/ to cur/.
     * Per Maildir spec, messages move from new to cur when seen by client.
     */
    private void moveNewToCur() throws IOException {
        if (readOnly) {
            return;
        }

        try (DirectoryStream<Path> stream = Files.newDirectoryStream(newPath)) {
            for (Path filePath : stream) {
                if (!Files.isRegularFile(filePath) || filePath.getFileName().toString().startsWith(".")) {
                    continue;
                }

                String filename = filePath.getFileName().toString();

            try {
                // A new/ message typically has no info section at all
                // yet; MaildirFilename's own parsing already treats one
                // as absent gracefully (empty flags), and -- issue #287 --
                // recognises either the standard ":2," or the
                // Windows-safe ",2," form if one is present, so there is
                // nothing left for this method to detect or reconstruct
                // by hand.
                MaildirFilename parsed = new MaildirFilename(filename);

                // Move to cur/
                String newFilename = parsed.toString();
                Path destPath = curPath.resolve(newFilename);
                Files.move(filePath, destPath, StandardCopyOption.ATOMIC_MOVE);

            } catch (Exception e) {
                LOGGER.log(Level.WARNING, MessageFormat.format(
                        L10N.getString("warn.error_processing_new_message"), filename), e);
            }
        }
        } catch (IOException e) {
            LOGGER.log(Level.WARNING, L10N.getString("warn.error_listing_new_directory"), e);
        }
    }

    private MailboxChangeHub changes;
    private Object changesKey;

    /** Has this mailbox's changes told to those listening under a key. */
    void publishTo(MailboxChangeHub changes, Object key) {
        this.changes = changes;
        this.changesKey = key;
    }

    private void publish(MailboxChange.Type type, long uid, Set<Flag> flags) {
        if (changes != null) {
            MaildirMessageDescriptor msg = uidToMessage.get(uid);
            String storedAs = (msg == null) ? null
                    : msg.getFilePath().getFileName().toString();
            changes.publish(changesKey, MailboxChange.message(type, getName(),
                    String.valueOf(uid), flags, storedAs));
        }
    }

    @Override
    public boolean reserveRemoval() throws IOException {
        if (gate == null) {
            throw new IOException("Mailbox is closed");
        }
        synchronized (MaildirMailbox.class) {
            if (gate.remover == null) {
                gate.remover = this;
            }
            return gate.remover == this;
        }
    }

    @Override
    public boolean apply(MailboxChange change) throws IOException {
        if (change.getUniqueId() == null || !change.getMailboxName().equals(getName())) {
            return false;
        }
        long uid = Long.parseLong(change.getUniqueId());
        MaildirMessageDescriptor known = uidToMessage.get(uid);
        if (change.getType() == MailboxChange.Type.MESSAGE_EXPUNGED) {
            if (known == null) {
                return false;
            }
            forget(known);
            return true;
        }
        if (change.getStoredAs() == null) {
            return false;
        }
        MaildirFilename filename = new MaildirFilename(change.getStoredAs());
        Path file = curPath.resolve(change.getStoredAs());
        if (known != null) {
            if (change.getType() != MailboxChange.Type.FLAGS_CHANGED
                    || known.getFilePath().equals(file) || !Files.exists(file)) {
                return false;
            }
            MaildirMessageDescriptor updated = known.withPath(file, filename);
            messages.set(known.getMessageNumber() - 1, updated);
            uidToMessage.put(uid, updated);
            uidModSeq.put(uid, ++highestModSeq);
            if (searchIndex != null) {
                searchIndex.updateFlags(uid, change.getFlags());
            }
            return true;
        }
        if (change.getType() != MailboxChange.Type.MESSAGE_ADDED || !Files.exists(file)) {
            return false;
        }
        MaildirMessageDescriptor added = new MaildirMessageDescriptor(
                messages.size() + 1, uid, file, filename);
        messages.add(added);
        uidToMessage.put(uid, added);
        uidModSeq.put(uid, ++highestModSeq);
        if (searchIndex != null) {
            addMessageToSearchIndex(added, change.getFlags(), null);
        }
        return true;
    }

    /** Drops a message another view has already removed, and renumbers. */
    private void forget(MaildirMessageDescriptor gone) throws IOException {
        messages.remove(gone.getMessageNumber() - 1);
        uidToMessage.remove(gone.getUid());
        deletedMessages.remove(gone.getUid());
        for (int i = gone.getMessageNumber() - 1; i < messages.size(); i++) {
            MaildirMessageDescriptor renumbered = messages.get(i).withMessageNumber(i + 1);
            messages.set(i, renumbered);
            uidToMessage.put(renumbered.getUid(), renumbered);
        }
        if (searchIndex != null) {
            searchIndex.removeEntry(gone.getUid());
            searchIndex.compact();
        }
    }

    @Override
    public void close(boolean expunge) throws IOException {
        try {
            if (expunge) {
                doExpunge(null);
            } else {
                // Clear deletion marks
                deletedMessages.clear();
            }

            // Save metadata
            if (!readOnly) {
                if (uidList.isDirty()) {
                    uidList.save();
                }
                if (keywords.isDirty()) {
                    keywords.save();
                }
                if (modSeqDirty) {
                    saveModSeqData();
                    modSeqDirty = false;
                }

                // Save search index if modified
                if (searchIndex != null && searchIndex.isDirty()) {
                    try {
                        searchIndex.save();
                    } catch (IOException e) {
                        LOGGER.log(Level.WARNING,
                                L10N.getString("warn.failed_save_search_index"), e);
                    }
                }
            }

            searchIndex = null;
        } finally {
            abortAppendInProgress();
            if (gate != null) {
                synchronized (MaildirMailbox.class) {
                    if (gate.remover == this) {
                        gate.remover = null;
                    }
                }
                releaseGateRef(gatePath, gate);
                gate = null;
            }
        }
    }

    /**
     * Discards a partially written append (one that was started but never
     * completed with {@link #endAppendMessage()}), closing its channel and
     * removing the temporary file.
     */
    private void abortAppendInProgress() {
        if (appendChannel != null) {
            try {
                appendChannel.close();
            } catch (IOException e) {
                LOGGER.log(Level.WARNING,
                        L10N.getString("warn.error_closing_append_channel"), e);
            }
            appendChannel = null;
        }
        if (appendTempPath != null) {
            try {
                Files.deleteIfExists(appendTempPath);
            } catch (IOException e) {
                LOGGER.log(Level.WARNING,
                        L10N.getString("warn.error_cleaning_up_temp_file"), e);
            }
            appendTempPath = null;
        }
        appendFlags = null;
        appendDate = null;
        appendKeywords = null;
    }

    @Override
    public String getName() {
        return name;
    }

    @Override
    public boolean isReadOnly() {
        return readOnly;
    }

    @Override
    public int getMessageCount() throws IOException {
        int count = 0;
        for (MaildirMessageDescriptor msg : messages) {
            if (!deletedMessages.contains(msg.getUid())) {
                count++;
            }
        }
        return count;
    }

    @Override
    public long getMailboxSize() throws IOException {
        long size = 0;
        for (MaildirMessageDescriptor msg : messages) {
            if (!deletedMessages.contains(msg.getUid())) {
                size += msg.getSize();
            }
        }
        return size;
    }

    @Override
    public Iterator<MessageDescriptor> getMessageList() throws IOException {
        List<MessageDescriptor> result = new ArrayList<>();
        for (MaildirMessageDescriptor msg : messages) {
            if (!deletedMessages.contains(msg.getUid())) {
                result.add(msg);
            }
        }
        return result.iterator();
    }

    @Override
    public MessageDescriptor getMessage(int messageNumber) throws IOException {
        if (messageNumber < 1 || messageNumber > messages.size()) {
            return null;
        }
        MaildirMessageDescriptor msg = messages.get(messageNumber - 1);
        if (deletedMessages.contains(msg.getUid())) {
            return null;
        }
        return msg;
    }

    @Override
    public Path getMessagePath(int messageNumber) throws IOException {
        MaildirMessageDescriptor msg = (MaildirMessageDescriptor) getMessage(messageNumber);
        if (msg == null) {
            throw new IOException("Message not found: " + messageNumber);
        }
        return msg.getFilePath();
    }

    @Override
    @Deprecated
    public ReadableByteChannel getMessageContent(int messageNumber) throws IOException {
        MaildirMessageDescriptor msg = (MaildirMessageDescriptor) getMessage(messageNumber);
        if (msg == null) {
            throw new IOException("Message not found: " + messageNumber);
        }
        msg = locate(msg);
        
        return FileChannel.open(msg.getFilePath(), StandardOpenOption.READ);
    }

    @Override
    public long getMessageTopEndOffset(int messageNumber, int bodyLines)
            throws IOException {
        MaildirMessageDescriptor msg = (MaildirMessageDescriptor) getMessage(messageNumber);
        if (msg == null) {
            throw new IOException("Message not found: " + messageNumber);
        }
        msg = locate(msg);
        try (FileChannel fc = FileChannel.open(msg.getFilePath(), StandardOpenOption.READ)) {
            return scanTopEnd(fc, bodyLines);
        }
    }

    @Override
    @Deprecated
    public ReadableByteChannel getMessageTop(int messageNumber, int bodyLines) throws IOException {
        MaildirMessageDescriptor msg = (MaildirMessageDescriptor) getMessage(messageNumber);
        if (msg == null) {
            throw new IOException("Message not found: " + messageNumber);
        }
        msg = locate(msg);

        try (FileChannel fc = FileChannel.open(msg.getFilePath(), StandardOpenOption.READ)) {
            long endPos = scanTopEnd(fc, bodyLines);

            ByteBuffer result = ByteBuffer.allocate((int) endPos);
            fc.position(0);
            while (result.hasRemaining()) {
                if (fc.read(result) == -1) {
                    break;
                }
            }
            result.flip();
            return Channels.newChannel(
                    new ByteArrayInputStream(result.array(), 0, result.limit()));
        }
    }

    /**
     * Scans a message file to find the byte offset after the headers plus
     * the requested number of body lines. Returns the file size if the
     * message has fewer body lines than requested.
     */
    private static long scanTopEnd(FileChannel fc, int bodyLines) throws IOException {
        ByteBuffer buf = ByteBuffer.allocate(8192);
        boolean inHeaders = true;
        boolean lastWasNewline = false;
        int lineCount = 0;
        long pos = 0;

        while (true) {
            buf.clear();
            int n = fc.read(buf);
            if (n == -1) {
                break;
            }
            buf.flip();
            for (int i = 0; i < n; i++) {
                byte b = buf.get(i);
                if (b == LF) {
                    if (inHeaders) {
                        if (lastWasNewline) {
                            inHeaders = false;
                            if (bodyLines <= 0) {
                                return pos + i + 1;
                            }
                        }
                        lastWasNewline = true;
                    } else {
                        lineCount++;
                        if (lineCount >= bodyLines) {
                            return pos + i + 1;
                        }
                    }
                } else if (b != CR) {
                    lastWasNewline = false;
                }
            }
            pos += n;
        }
        return pos;
    }

    @Override
    public Set<Flag> getFlags(int messageNumber) throws IOException {
        MaildirMessageDescriptor msg = (MaildirMessageDescriptor) getMessage(messageNumber);
        if (msg == null) {
            return EnumSet.noneOf(Flag.class);
        }
        return msg.getFlags();
    }

    @Override
    public void setFlags(int messageNumber, Set<Flag> flags, boolean add) throws IOException {
        if (readOnly) {
            throw new IOException("Mailbox is read-only");
        }

        MaildirMessageDescriptor msg = (MaildirMessageDescriptor) getMessage(messageNumber);
        if (msg == null) {
            return;
        }

        Set<Flag> currentFlags = msg.getFlags();
        Set<Flag> newFlags = EnumSet.copyOf(currentFlags);
        
        if (add) {
            newFlags.addAll(flags);
        } else {
            newFlags.removeAll(flags);
        }

        if (!newFlags.equals(currentFlags)) {
            renameWithFlags(msg, newFlags, msg.getKeywordIndices());
            incrementModSeq(msg.getUid());

            // Update search index
            if (searchIndex != null) {
                searchIndex.updateFlags(msg.getUid(), newFlags);
            }
            publish(MailboxChange.Type.FLAGS_CHANGED, msg.getUid(), newFlags);
        }
    }

    @Override
    public void replaceFlags(int messageNumber, Set<Flag> flags) throws IOException {
        if (readOnly) {
            throw new IOException("Mailbox is read-only");
        }

        MaildirMessageDescriptor msg = (MaildirMessageDescriptor) getMessage(messageNumber);
        if (msg == null) {
            return;
        }

        boolean changed = !msg.getFlags().equals(flags);
        renameWithFlags(msg, flags, msg.getKeywordIndices());
        incrementModSeq(msg.getUid());

        // Update search index
        if (searchIndex != null) {
            searchIndex.updateFlags(msg.getUid(), flags);
        }
        if (changed) {
            publish(MailboxChange.Type.FLAGS_CHANGED, msg.getUid(), flags);
        }
    }

    /**
     * Renames a message file to update its flags.
     */
    private void renameWithFlags(MaildirMessageDescriptor msg, Set<Flag> newFlags, 
            Set<Integer> keywordIndices) throws IOException {
        MaildirFilename newFilename = msg.getParsedFilename().withFlags(newFlags, keywordIndices);
        String newName = newFilename.toString();
        
        msg = locate(msg);
        Path oldPath = msg.getFilePath();
        Path newPath = oldPath.getParent().resolve(newName);
        
        if (!oldPath.equals(newPath)) {
            Files.move(oldPath, newPath, StandardCopyOption.ATOMIC_MOVE);
            
            // Update the message descriptor (preserve cached body offset)
            int idx = msg.getMessageNumber() - 1;
            MaildirMessageDescriptor updated =
                    msg.withPath(newPath, newFilename);
            messages.set(idx, updated);
            uidToMessage.put(updated.getUid(), updated);
        }
    }

    @Override
    public void deleteMessage(int messageNumber) throws IOException {
        // Mark in-memory only - no Files.move on the SelectorLoop (POP3 DELE).
        // The file is removed at close(true) / expunge. IMAP STORE \Deleted
        // still renames via setFlags when a client sets the flag explicitly.
        if (messageNumber < 1 || messageNumber > messages.size()) {
            return;
        }
        MaildirMessageDescriptor msg = messages.get(messageNumber - 1);
        deletedMessages.add(msg.getUid());
    }

    @Override
    public boolean isDeleted(int messageNumber) throws IOException {
        if (messageNumber < 1 || messageNumber > messages.size()) {
            return false;
        }
        return deletedMessages.contains(messages.get(messageNumber - 1).getUid());
    }

    @Override
    public void undeleteAll() throws IOException {
        // Deletion marks are in-memory until expunge; clearing is enough.
        deletedMessages.clear();
    }

    @Override
    public List<Integer> expunge() throws IOException {
        if (readOnly) {
            throw new IOException("Mailbox is read-only");
        }
        return doExpunge(null);
    }

    @Override
    public List<Integer> expungeMessages(List<Integer> messageNumbers)
            throws IOException {
        if (readOnly) {
            throw new IOException("Mailbox is read-only");
        }
        return doExpunge(new HashSet<Integer>(messageNumbers));
    }

    /**
     * The message where its file is now. Another view changing flags renames
     * the file, keeping the part of the name that identifies the message.
     */
    private MaildirMessageDescriptor locate(MaildirMessageDescriptor msg) throws IOException {
        if (Files.exists(msg.getFilePath())) {
            return msg;
        }
        try (DirectoryStream<Path> files = Files.newDirectoryStream(curPath)) {
            for (Path file : files) {
                String filename = file.getFileName().toString();
                if (!filename.startsWith(msg.getBaseFilename())) {
                    continue;
                }
                MaildirFilename parsed = new MaildirFilename(filename);
                if (!parsed.getBaseFilename().equals(msg.getBaseFilename())) {
                    continue;
                }
                MaildirMessageDescriptor moved = msg.withPath(file, parsed);
                int index = msg.getMessageNumber() - 1;
                if (index >= 0 && index < messages.size()
                        && messages.get(index).getUid() == msg.getUid()) {
                    messages.set(index, moved);
                    uidToMessage.put(moved.getUid(), moved);
                }
                return moved;
            }
        }
        return msg; // gone: whoever uses it finds that out
    }

    /** Throws if another view holds the removal reservation. */
    void checkRemovable() throws MailboxInUseException {
        synchronized (MaildirMailbox.class) {
            if (gate != null && gate.remover != null && gate.remover != this) {
                throw new MailboxInUseException("Removal is reserved: " + getName());
            }
        }
    }

    private boolean hasDeletedFlag() {
        for (MaildirMessageDescriptor msg : messages) {
            if (msg.getParsedFilename().getFlags().contains(Flag.DELETED)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Performs the actual expunge operation.
     *
     * @param only the message numbers to remove, or null to remove every
     *        message marked or flagged as deleted
     */
    private List<Integer> doExpunge(Set<Integer> only) throws IOException {
        synchronized (MaildirMailbox.class) {
            if (gate != null && gate.remover != null && gate.remover != this
                    && (only != null || !deletedMessages.isEmpty() || hasDeletedFlag())) {
                throw new MailboxInUseException("Removal is reserved: " + getName());
            }
        }
        List<Integer> expunged = new ArrayList<>();
        List<Long> removedUids = new ArrayList<>();
        List<MaildirMessageDescriptor> toKeep = new ArrayList<>();

        for (MaildirMessageDescriptor msg : messages) {
            // Removed either by an in-memory mark (POP3 DELE) or by the
            // \Deleted flag persisted in the filename (IMAP STORE).
            boolean remove;
            if (only != null) {
                remove = only.contains(Integer.valueOf(msg.getMessageNumber()));
            } else {
                remove = deletedMessages.contains(msg.getUid())
                        || msg.getFlags().contains(Flag.DELETED);
            }
            if (remove) {
                Files.deleteIfExists(locate(msg).getFilePath());
                deletedMessages.remove(msg.getUid());
                uidList.removeUid(msg.getBaseFilename());
                expunged.add(msg.getMessageNumber());
                removedUids.add(msg.getUid());
                uidToMessage.remove(msg.getUid());

                // Record for QRESYNC VANISHED
                long ms = uidModSeq.containsKey(msg.getUid())
                        ? uidModSeq.get(msg.getUid()).longValue()
                        : highestModSeq;
                expungedUids.put(msg.getUid(), ms);
                uidModSeq.remove(msg.getUid());
                modSeqDirty = true;
            } else {
                toKeep.add(msg);
            }
        }

        messages = toKeep;
        if (only == null) {
            deletedMessages.clear();
        }

        // Renumber remaining messages (preserve cached body offsets)
        for (int i = 0; i < messages.size(); i++) {
            MaildirMessageDescriptor old = messages.get(i);
            if (old.getMessageNumber() != i + 1) {
                MaildirMessageDescriptor renumbered =
                        old.withMessageNumber(i + 1);
                messages.set(i, renumbered);
                uidToMessage.put(renumbered.getUid(), renumbered);
            }
        }

        // Update search index - remove expunged entries and compact
        if (searchIndex != null && !removedUids.isEmpty()) {
            for (Long uid : removedUids) {
                searchIndex.removeEntry(uid);
            }
            searchIndex.compact();
        }

        // Persist expunged UIDs
        if (!removedUids.isEmpty()) {
            saveExpungedData();
        }

        // Sort expunged list in ascending order
        Collections.sort(expunged);

        for (Long uid : removedUids) {
            publish(MailboxChange.Type.MESSAGE_EXPUNGED, uid.longValue(), null);
        }
        return expunged;
    }

    @Override
    public long getUid(int messageNumber) throws IOException {
        return Long.parseLong(getUniqueId(messageNumber));
    }

    @Override
    public String getUniqueId(int messageNumber) throws IOException {
        MaildirMessageDescriptor msg = (MaildirMessageDescriptor) getMessage(messageNumber);
        if (msg == null) {
            throw new IOException("Message not found: " + messageNumber);
        }
        return String.valueOf(msg.getUid());
    }

    @Override
    public String getEmailId(int messageNumber) throws IOException {
        if (searchIndex == null) {
            return null;
        }
        MessageIndexEntry entry = searchIndex.getEntryByMessageNumber(messageNumber);
        if (entry == null) {
            return null;
        }
        String emailId = entry.getEmailId();
        return emailId.isEmpty() ? null : emailId;
    }

    @Override
    public long getUidValidity() throws IOException {
        return uidList.getUidValidity();
    }

    @Override
    public long getUidNext() throws IOException {
        return uidList.getUidNext();
    }

    /** Gives a new message its internal date, before it is delivered. */
    private static void recordDate(Path file, OffsetDateTime date) throws IOException {
        if (date != null) {
            Files.setLastModifiedTime(file, FileTime.from(date.toInstant()));
        }
    }

    @Override
    @Deprecated
    public void startAppendMessage(Set<Flag> flags, OffsetDateTime internalDate) throws IOException {
        if (readOnly) {
            throw new IOException("Mailbox is read-only");
        }
        if (appendChannel != null) {
            throw new IllegalStateException("Append already in progress");
        }

        appendTempPath = Files.createTempFile(tmpPath, "mail", ".tmp");
        appendChannel = FileChannel.open(appendTempPath,
            StandardOpenOption.WRITE);
        appendFlags = MaildirFilename.copyOfFlags(flags);
        appendDate = internalDate;
        appendKeywords = new HashSet<>();
    }

    @Override
    @Deprecated
    public void appendMessageContent(ByteBuffer data) throws IOException {
        if (appendChannel == null) {
            throw new IllegalStateException("No append in progress");
        }

        while (data.hasRemaining()) {
            appendChannel.write(data);
        }
    }

    @Override
    @Deprecated
    public long endAppendMessage() throws IOException {
        if (appendChannel == null) {
            throw new IllegalStateException("No append in progress");
        }

        Set<Flag> flagsToUse = appendFlags;
        OffsetDateTime dateToUse = appendDate;

        try {
            appendChannel.close();
            appendChannel = null;

            long size = Files.size(appendTempPath);

            // Convert keywords to indices
            Set<Integer> keywordIndices = keywords.keywordsToIndices(appendKeywords);

            // Generate unique filename
            MaildirFilename filename = MaildirFilename.generate(size, flagsToUse, keywordIndices);

            // Move from tmp to cur/ (atomic)
            Path curFile = curPath.resolve(filename.toString());
            recordDate(appendTempPath, dateToUse);
            Files.move(appendTempPath, curFile, StandardCopyOption.ATOMIC_MOVE);
            appendTempPath = null;

            // Assign UID
            long uid = uidList.assignUid(filename.getBaseFilename());

            // Add to message list (body offset from the just-written file)
            int msgNum = messages.size() + 1;
            long bodyOffset = detectBodyOffset(curFile);
            MaildirMessageDescriptor descriptor = new MaildirMessageDescriptor(
                msgNum, uid, curFile, filename, bodyOffset);
            messages.add(descriptor);
            uidToMessage.put(uid, descriptor);

            // Assign MODSEQ
            incrementModSeq(uid);

            // Save UID list
            uidList.save();

            // Add to search index
            if (searchIndex != null) {
                addMessageToSearchIndex(descriptor, flagsToUse, dateToUse);
            }

            publish(MailboxChange.Type.MESSAGE_ADDED, uid, flagsToUse);
            return uid;

        } finally {
            if (appendChannel != null) {
                try {
                    appendChannel.close();
                } catch (IOException e) {
                    LOGGER.log(Level.WARNING,
                            L10N.getString("warn.error_closing_append_channel"), e);
                }
                appendChannel = null;
            }
            if (appendTempPath != null) {
                try {
                    Files.deleteIfExists(appendTempPath);
                } catch (IOException e) {
                    LOGGER.log(Level.WARNING,
                            L10N.getString("warn.error_cleaning_up_temp_file"), e);
                }
                appendTempPath = null;
            }
            appendFlags = null;
            appendDate = null;
            appendKeywords = null;
        }
    }

    @Override
    public Set<Flag> getPermanentFlags() {
        return Flag.permanentFlags();
    }

    /**
     * Returns the path to this Maildir.
     *
     * @return the Maildir path
     */
    public Path getMaildirPath() {
        return maildirPath;
    }

    /**
     * Returns the keywords manager.
     *
     * @return the keywords manager
     */
    public MaildirKeywords getKeywords() {
        return keywords;
    }

    // ========================================================================
    // CONDSTORE / QRESYNC
    // ========================================================================

    @Override
    public long getHighestModSeq() throws IOException {
        return highestModSeq;
    }

    @Override
    public long getModSeq(int messageNumber) throws IOException {
        MaildirMessageDescriptor msg =
                (MaildirMessageDescriptor) getMessage(messageNumber);
        if (msg == null) {
            return 0;
        }
        Long ms = uidModSeq.get(msg.getUid());
        return ms != null ? ms.longValue() : 0;
    }

    @Override
    public List<Long> getChangedSince(long modSeq) throws IOException {
        List<Long> result = new ArrayList<>();
        for (Map.Entry<Long, Long> entry : uidModSeq.entrySet()) {
            if (entry.getValue().longValue() > modSeq) {
                result.add(entry.getKey());
            }
        }
        return result;
    }

    @Override
    public List<Long> getExpungedSince(long modSeq) throws IOException {
        List<Long> result = new ArrayList<>();
        for (Map.Entry<Long, Long> entry : expungedUids.entrySet()) {
            if (entry.getValue().longValue() > modSeq) {
                result.add(entry.getKey());
            }
        }
        return result;
    }

    private void incrementModSeq(long uid) {
        highestModSeq++;
        uidModSeq.put(uid, highestModSeq);
        modSeqDirty = true;
    }

    /**
     * Loads MODSEQ data from the .modseq sidecar file.
     * Format: first line is "HIGHEST modseq", subsequent lines
     * are "uid modseq" pairs.
     */
    private void loadModSeqData() {
        Path modSeqPath = maildirPath.resolve(".modseq");
        if (!Files.exists(modSeqPath)) {
            highestModSeq = 0;
            return;
        }
        try {
            List<String> lines = Files.readAllLines(modSeqPath);
            for (String line : lines) {
                line = line.trim();
                if (line.isEmpty()) {
                    continue;
                }
                int space = line.indexOf(' ');
                if (space < 0) {
                    continue;
                }
                String key = line.substring(0, space);
                long value = Long.parseLong(line.substring(space + 1));
                if ("HIGHEST".equals(key)) {
                    highestModSeq = value;
                } else {
                    long uid = Long.parseLong(key);
                    uidModSeq.put(uid, value);
                }
            }
        } catch (Exception e) {
            LOGGER.log(Level.WARNING, L10N.getString("warn.failed_load_modseq_file"), e);
            highestModSeq = 0;
            uidModSeq.clear();
        }
    }

    /**
     * Saves MODSEQ data to the .modseq sidecar file.
     */
    private void saveModSeqData() {
        Path modSeqPath = maildirPath.resolve(".modseq");
        try {
            List<String> lines = new ArrayList<>();
            lines.add("HIGHEST " + highestModSeq);
            for (Map.Entry<Long, Long> entry : uidModSeq.entrySet()) {
                lines.add(entry.getKey() + " " + entry.getValue());
            }
            Files.write(modSeqPath, lines);
        } catch (IOException e) {
            LOGGER.log(Level.WARNING, L10N.getString("warn.failed_save_modseq_file"), e);
        }
    }

    /**
     * Loads expunged UID data from the .expunged sidecar file.
     * Format: "uid modseq" per line.
     */
    private void loadExpungedData() {
        Path expungedPath = maildirPath.resolve(".expunged");
        if (!Files.exists(expungedPath)) {
            return;
        }
        try {
            List<String> lines = Files.readAllLines(expungedPath);
            for (String line : lines) {
                line = line.trim();
                if (line.isEmpty()) {
                    continue;
                }
                int space = line.indexOf(' ');
                if (space < 0) {
                    continue;
                }
                long uid = Long.parseLong(line.substring(0, space));
                long ms = Long.parseLong(line.substring(space + 1));
                expungedUids.put(uid, ms);
            }
        } catch (Exception e) {
            LOGGER.log(Level.WARNING, L10N.getString("warn.failed_load_expunged_file"), e);
            expungedUids.clear();
        }
    }

    /**
     * Saves expunged UID data to the .expunged sidecar file.
     */
    private void saveExpungedData() {
        Path expungedPath = maildirPath.resolve(".expunged");
        try {
            List<String> lines = new ArrayList<>();
            for (Map.Entry<Long, Long> entry
                    : expungedUids.entrySet()) {
                lines.add(entry.getKey() + " " + entry.getValue());
            }
            Files.write(expungedPath, lines);
        } catch (IOException e) {
            LOGGER.log(Level.WARNING, L10N.getString("warn.failed_save_expunged_file"), e);
        }
    }

    // ========================================================================
    // Async Message I/O
    // ========================================================================

    @Override
    public AsyncMessageContent openAsyncContent(int messageNumber)
            throws IOException {
        MaildirMessageDescriptor msg =
                (MaildirMessageDescriptor) getMessage(messageNumber);
        if (msg == null) {
            throw new IOException("Message not found: " + messageNumber);
        }
        msg = locate(msg);
        // Resolve body offset on this StorageExecutor/open path if an
        // older descriptor never had it scanned - never by waiting on async-file I/O.
        msg = ensureBodyOffset(msg);
        AsynchronousFileChannel channel = AsyncFileChannels.open(
                msg.getFilePath(), StandardOpenOption.READ);
        return new MaildirAsyncMessageContent(channel, msg.getSize(),
                msg.getBodyOffset());
    }

    /**
     * Ensures the descriptor has a resolved body offset, computing it with
     * a blocking {@link FileChannel} if needed and replacing the in-memory
     * descriptor so subsequent opens reuse the cache.
     */
    private MaildirMessageDescriptor ensureBodyOffset(
            MaildirMessageDescriptor msg) {
        if (msg.hasResolvedBodyOffset()) {
            return msg;
        }
        long bodyOffset = detectBodyOffset(msg.getFilePath());
        MaildirMessageDescriptor updated = msg.withBodyOffset(bodyOffset);
        int idx = msg.getMessageNumber() - 1;
        if (idx >= 0 && idx < messages.size()
                && messages.get(idx).getUid() == msg.getUid()) {
            messages.set(idx, updated);
            uidToMessage.put(updated.getUid(), updated);
        }
        return updated;
    }

    /**
     * Scans a message file for the blank-line header/body boundary
     * (CRLFCRLF or LFLF). Uses a blocking {@link FileChannel} - call only
     * from mailbox scan, append, or StorageExecutor open paths, never from
     * the SelectorLoop via blocking JDK async-file APIs.
     *
     * @param filePath the message file
     * @return body start offset, or {@code -1} if not found within the
     *         scan window
     */
    static long detectBodyOffset(Path filePath) {
        try (FileChannel fc = FileChannel.open(filePath,
                StandardOpenOption.READ)) {
            long size = fc.size();
            int scanLen = (int) Math.min(size, 8192L);
            if (scanLen <= 0) {
                return -1;
            }
            ByteBuffer buf = ByteBuffer.allocate(scanLen);
            while (buf.hasRemaining()) {
                if (fc.read(buf) == -1) {
                    break;
                }
            }
            buf.flip();
            boolean lastWasLF = false;
            for (int i = 0; i < buf.limit(); i++) {
                byte b = buf.get(i);
                if (b == LF) {
                    if (lastWasLF) {
                        return (long) i + 1;
                    }
                    lastWasLF = true;
                } else if (b != CR) {
                    lastWasLF = false;
                }
            }
            return -1;
        } catch (IOException e) {
            LOGGER.log(Level.WARNING, MessageFormat.format(
                    L10N.getString("warn.error_detecting_body_offset"), filePath), e);
            return -1;
        }
    }

    @Override
    public AsyncMessageWriter openAsyncAppend(Set<Flag> flags,
            OffsetDateTime internalDate) throws IOException {
        if (readOnly) {
            throw new IOException("Mailbox is read-only");
        }
        Path tempFile = Files.createTempFile(tmpPath, "mail", ".tmp");
        AsynchronousFileChannel channel;
        try {
            channel = AsyncFileChannels.open(
                    tempFile,
                    StandardOpenOption.WRITE,
                    StandardOpenOption.CREATE);
        } catch (IOException | RuntimeException e) {
            Files.deleteIfExists(tempFile);
            throw e;
        }
        Set<Flag> flagsCopy = MaildirFilename.copyOfFlags(flags);
        return new MaildirAsyncMessageWriter(channel, tempFile,
                flagsCopy, internalDate);
    }

    /**
     * Async positional reader backed by an AsynchronousFileChannel.
     *
     * <p>The body offset is supplied from the message descriptor (scanned
     * at mailbox open/append time). {@link #bodyOffset()} is a pure
     * memory read - it never blocks on disk or waits on async-file completions.
     */
    private static final class MaildirAsyncMessageContent
            implements AsyncMessageContent {

        private final AsynchronousFileChannel channel;
        private final long contentSize;
        /** Resolved body offset ({@code >= 0} or {@code -1}). */
        private final long bodyOffset;

        MaildirAsyncMessageContent(AsynchronousFileChannel channel,
                long contentSize, long bodyOffset) {
            this.channel = channel;
            this.contentSize = contentSize;
            // Normalize unknown sentinel to API -1 (should already be resolved)
            this.bodyOffset = bodyOffset == MaildirMessageDescriptor.UNKNOWN_BODY_OFFSET
                    ? -1
                    : bodyOffset;
        }

        @Override
        public long size() {
            return contentSize;
        }

        @Override
        public long bodyOffset() {
            return bodyOffset;
        }

        @Override
        public void read(ByteBuffer dst, long position,
                CompletionHandler<Integer, ByteBuffer> handler) {
            channel.read(dst, position, dst, handler);
        }

        @Override
        public void close() throws IOException {
            channel.close();
        }
    }

    /**
     * Async writer that streams to a temp file then finalizes into cur/.
     */
    private final class MaildirAsyncMessageWriter
            implements AsyncMessageWriter {

        private final AsynchronousFileChannel channel;
        private final Path tempFile;
        private final Set<Flag> flags;
        private final OffsetDateTime internalDate;
        private long writePosition;
        private boolean finished;
        private int pendingWrites;
        private Throwable writeFailure;
        private CompletionHandler<Long, Void> finishWaiting;

        MaildirAsyncMessageWriter(AsynchronousFileChannel channel,
                Path tempFile, Set<Flag> flags,
                OffsetDateTime internalDate) {
            this.channel = channel;
            this.tempFile = tempFile;
            this.flags = flags;
            this.internalDate = internalDate;
        }

        @Override
        public void write(ByteBuffer src,
                CompletionHandler<Integer, ByteBuffer> handler) {
            // The chunk's place is taken now, not when it has been written:
            // the caller need not wait for one write before the next.
            long pos;
            synchronized (this) {
                pos = writePosition;
                writePosition += src.remaining();
                pendingWrites++;
            }
            writeFully(src, pos, 0, handler);
        }

        private void writeFully(ByteBuffer src, final long pos,
                final int written,
                final CompletionHandler<Integer, ByteBuffer> handler) {
            channel.write(src, pos, src,
                    new CompletionHandler<Integer, ByteBuffer>() {
                @Override
                public void completed(Integer result, ByteBuffer attachment) {
                    int total = written + result.intValue();
                    if (attachment.hasRemaining()) {
                        writeFully(attachment, pos + result.intValue(), total, handler);
                        return;
                    }
                    handler.completed(Integer.valueOf(total), attachment);
                    writeDone(null);
                }

                @Override
                public void failed(Throwable exc, ByteBuffer attachment) {
                    handler.failed(exc, attachment);
                    writeDone(exc);
                }
            });
        }

        // the last write to end runs a finish that was waiting for it
        private void writeDone(Throwable failure) {
            CompletionHandler<Long, Void> waiting = null;
            synchronized (this) {
                if (failure != null && writeFailure == null) {
                    writeFailure = failure;
                }
                pendingWrites--;
                if (pendingWrites == 0) {
                    waiting = finishWaiting;
                    finishWaiting = null;
                }
            }
            if (waiting != null) {
                complete(waiting);
            }
        }

        @Override
        public boolean wantsPause() {
            return false;
        }

        @Override
        public void finish(CompletionHandler<Long, Void> handler) {
            if (finished) {
                handler.failed(
                        new IllegalStateException("Already finished"), null);
                return;
            }
            finished = true;
            synchronized (this) {
                if (pendingWrites > 0) {
                    finishWaiting = handler;
                    return;
                }
            }
            complete(handler);
        }

        private void complete(CompletionHandler<Long, Void> handler) {
            try {
                channel.close();
                if (writeFailure != null) {
                    // part of the message is missing: it is not delivered
                    Files.deleteIfExists(tempFile);
                    handler.failed(writeFailure, null);
                    return;
                }

                long size = Files.size(tempFile);
                Set<Integer> keywordIndices = Collections.emptySet();
                MaildirFilename filename =
                        MaildirFilename.generate(size, flags, keywordIndices);

                Path curFile = curPath.resolve(filename.toString());
                recordDate(tempFile, internalDate);
                Files.move(tempFile, curFile, StandardCopyOption.ATOMIC_MOVE);

                long uid = uidList.assignUid(filename.getBaseFilename());

                int msgNum = messages.size() + 1;
                long bodyOffset = detectBodyOffset(curFile);
                MaildirMessageDescriptor descriptor =
                        new MaildirMessageDescriptor(
                                msgNum, uid, curFile, filename, bodyOffset);
                messages.add(descriptor);
                uidToMessage.put(uid, descriptor);
                uidList.save();

                if (searchIndex != null) {
                    addMessageToSearchIndex(descriptor, flags, internalDate);
                }

                publish(MailboxChange.Type.MESSAGE_ADDED, uid, flags);
                handler.completed(uid, null);
            } catch (IOException e) {
                try {
                    Files.deleteIfExists(tempFile);
                } catch (IOException cleanup) {
                    LOGGER.log(Level.WARNING,
                            L10N.getString("warn.error_cleaning_up_temp_file"), cleanup);
                }
                handler.failed(e, null);
            }
        }

        @Override
        public void abort() {
            finished = true;
            try {
                channel.close();
            } catch (IOException e) {
                LOGGER.log(Level.WARNING,
                        L10N.getString("warn.error_closing_async_append_channel"), e);
            }
            try {
                Files.deleteIfExists(tempFile);
            } catch (IOException e) {
                LOGGER.log(Level.WARNING,
                        L10N.getString("warn.error_cleaning_up_temp_file"), e);
            }
        }

        @Override
        public void close() throws IOException {
            if (!finished) {
                abort();
            }
        }
    }

    // ========================================================================
    // Search Index Methods
    // ========================================================================

    /**
     * Searches for messages matching the given criteria using the search index.
     * Falls back to parsing messages for TEXT/BODY searches.
     */
    @Override
    public List<Integer> search(SearchCriteria criteria) throws IOException {
        // If no search index, fall back to default implementation
        if (searchIndex == null) {
            return Mailbox.super.search(criteria);
        }

        // Narrow which messages are even worth building a context for
        // (issue #304): a FLAGGED/SINCE/LARGER-shaped criteria (or an AND
        // of several) is answered from the flag/date/size sub-indexes,
        // in O(log n) or O(1), instead of every message paying for
        // context construction -- and, for one not yet in the index,
        // disk parsing -- only to be rejected by criteria.matches()
        // immediately after. null means the criteria (e.g. OR, TEXT/
        // BODY) cannot be narrowed this way; every message is still a
        // candidate then, exactly as before this narrowing existed.
        Set<Long> candidateUids = null;
        BitSet candidateIndices = searchIndex.computeCandidateIndices(criteria);
        if (candidateIndices != null) {
            candidateUids = new HashSet<>();
            for (int i = candidateIndices.nextSetBit(0); i >= 0;
                    i = candidateIndices.nextSetBit(i + 1)) {
                MessageIndexEntry candidateEntry = searchIndex.getEntry(i);
                if (candidateEntry != null) {
                    candidateUids.add(candidateEntry.getUid());
                }
            }
        }

        List<Integer> results = new ArrayList<>();

        for (MaildirMessageDescriptor msg : messages) {
            // Skip deleted messages
            if (deletedMessages.contains(msg.getUid())) {
                continue;
            }
            if (candidateUids != null && !candidateUids.contains(msg.getUid())) {
                continue;
            }

            // Try to use indexed context first
            MessageIndexEntry indexEntry = searchIndex.getEntryByUid(msg.getUid());
            MessageContext context;
            
            if (indexEntry != null) {
                IndexedMessageContext indexed =
                        new IndexedMessageContext(indexEntry);
                long uid = msg.getUid();
                Long ms = uidModSeq.get(uid);
                long modSeqVal = ms != null ? ms : 0;
                final int msgNumber = msg.getMessageNumber();
                final long msgSize = msg.getSize();
                context = new MessageContext() {
                    private MessageContext parsedContext;

                    /**
                     * The index holds neither the body nor every header, so
                     * those searches parse the message on demand.
                     */
                    private MessageContext parsed() {
                        if (parsedContext == null) {
                            parsedContext = new ParsedMessageContext(
                                    MaildirMailbox.this,
                                    msgNumber, uid, msgSize,
                                    indexed.getFlags(), null);
                        }
                        return parsedContext;
                    }

                    @Override
                    public int getMessageNumber() {
                        return indexed.getMessageNumber();
                    }
                    @Override
                    public long getUID() {
                        return indexed.getUID();
                    }
                    @Override
                    public long getSize() {
                        return indexed.getSize();
                    }
                    @Override
                    public Set<Flag> getFlags() {
                        return indexed.getFlags();
                    }
                    @Override
                    public Set<String> getKeywords() {
                        return indexed.getKeywords();
                    }
                    @Override
                    public OffsetDateTime getInternalDate() {
                        return indexed.getInternalDate();
                    }
                    @Override
                    public String getHeader(String name)
                            throws IOException {
                        if (IndexedMessageContext.isIndexedHeader(name)) {
                            return indexed.getHeader(name);
                        }
                        return parsed().getHeader(name);
                    }
                    @Override
                    public List<String> getHeaders(String name)
                            throws IOException {
                        if (IndexedMessageContext.isIndexedHeader(name)) {
                            return indexed.getHeaders(name);
                        }
                        return parsed().getHeaders(name);
                    }
                    @Override
                    public OffsetDateTime getSentDate()
                            throws IOException {
                        return indexed.getSentDate();
                    }
                    @Deprecated
                    @Override
                    public CharSequence getHeadersText()
                            throws IOException {
                        return parsed().getHeadersText();
                    }
                    @Override
                    public boolean headersContain(String text) throws IOException {
                        return parsed().headersContain(text);
                    }
                    @Override
                    public boolean bodyContains(String text) throws IOException {
                        return parsed().bodyContains(text);
                    }
                    @Deprecated
                    @Override
                    public CharSequence getBodyText()
                            throws IOException {
                        return parsed().getBodyText();
                    }
                    @Override
                    public String getEmailId() {
                        return indexed.getEmailId();
                    }
                    @Override
                    public long getModSeq() {
                        return modSeqVal;
                    }
                };
            } else {
                // Fall back to parsing if not in index
                context = new ParsedMessageContext(
                    this,
                    msg.getMessageNumber(),
                    msg.getUid(),
                    msg.getSize(),
                    getFlags(msg.getMessageNumber()),
                    null
                );
            }
            
            if (criteria.matches(context)) {
                results.add(msg.getMessageNumber());
            }
        }
        
        return results;
    }

    @Override
    public String getMailboxId() {
        return mailboxId;
    }

    /**
     * Gets the path to this maildir's MAILBOXID sidecar file.
     */
    private Path getMailboxIdPath() {
        return maildirPath.resolve(".mailboxid");
    }

    /**
     * Loads this maildir's MAILBOXID, generating and persisting a new one
     * if none exists yet. Called once per maildir path (from within the
     * {@code JvmMailboxGate}'s load-once block), not once per session.
     */
    private String loadOrCreateMailboxId() throws IOException {
        Path idPath = getMailboxIdPath();
        String id = MailboxIdFile.load(idPath);
        if (id == null) {
            id = MailboxIdFile.generate();
            if (!readOnly) {
                MailboxIdFile.save(idPath, id);
            }
        }
        return id;
    }

    /**
     * Gets the path to the search index file.
     */
    private Path getSearchIndexPath() {
        return maildirPath.resolve(".gidx");
    }

    /**
     * Loads the search index from disk, or builds it if not present/corrupt.
     *
     * <p>The cheap incremental path (an existing, valid index that just
     * needs {@link #indexNewMessages()} to catch up a handful of new
     * messages) stays inline. A full {@link #rebuildSearchIndex()} -
     * parsing every message from scratch - is routed through the shared
     * {@link MailboxIndexer} instead of running inline, so it is
     * prioritized against other mailboxes' indexing work rather than
     * unconditionally blocking whichever client happened to trigger this
     * open (issue #163). This call still blocks until the rebuild
     * completes either way: a SELECT/APPEND/SEARCH must never proceed
     * against a stale or partial index.
     */
    private void loadOrBuildSearchIndex() {
        Path indexPath = getSearchIndexPath();

        // Try to load existing index
        if (Files.exists(indexPath)) {
            try {
                searchIndex = MessageIndex.load(indexPath);

                // Validate index is consistent with mailbox
                if (validateSearchIndex()) {
                    // Index any new messages that aren't in the index
                    indexNewMessages();
                    LOGGER.fine(MessageFormat.format(
                            L10N.getString("fine.loaded_search_index_for"), name));
                    return;
                } else {
                    LOGGER.info(L10N.getString("info.search_index_inconsistent"));
                }
            } catch (MessageIndex.CorruptIndexException e) {
                LOGGER.log(Level.WARNING, L10N.getString("warn.corrupt_search_index"), e);
            } catch (IOException e) {
                LOGGER.log(Level.WARNING, L10N.getString("warn.search_index_load_failed"), e);
            }
        }

        // Build new index, via the shared background indexer when available.
        // If we're already running ON the indexer's own worker thread (a
        // background warming job opened this mailbox and its index also
        // turns out to need a rebuild), do it inline instead of submitting
        // a second job that thread would have to wait on itself to run.
        MailboxIndexer indexer = MailboxRuntime.getIndexer();
        if (indexer == null || indexer.isCurrentThread()) {
            rebuildSearchIndex();
            return;
        }
        try {
            long lastModified;
            try {
                lastModified = Files.getLastModifiedTime(maildirPath).toMillis();
            } catch (IOException e) {
                lastModified = 0L;
            }
            indexer.ensureFreshBlocking(new MailboxIndexKey(indexPath),
                    "INBOX".equalsIgnoreCase(name), lastModified,
                    new MailboxIndexer.IndexWork() {
                        @Override
                        public void run() throws Exception {
                            rebuildSearchIndex();
                        }
                    });
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            rebuildSearchIndex();
        } catch (IOException e) {
            LOGGER.log(Level.WARNING,
                    L10N.getString("warn.background_index_rebuild_failed"), e);
            rebuildSearchIndex();
        }
    }

    /**
     * Validates that the search index is consistent with the mailbox.
     */
    private boolean validateSearchIndex() {
        if (searchIndex == null) {
            return false;
        }
        
        // Check UID validity matches
        if (searchIndex.getUidValidity() != uidList.getUidValidity()) {
            return false;
        }
        
        // Check that entry count is reasonable
        int indexedCount = searchIndex.getEntryCount();
        int messageCount = messages.size();
        
        // Index should not have more entries than messages
        if (indexedCount > messageCount) {
            return false;
        }
        
        return true;
    }

    /**
     * Indexes any new messages not yet in the search index.
     *
     * <p>{@link MessageIndex#getUidNext()} already tracks one past the
     * highest indexed UID. Messages are sorted by UID, so jump straight
     * to the tail instead of walking every descriptor with a per-message
     * lookup on every open when nothing changed since the index was saved
     * (issue #317).
     */
    private void indexNewMessages() {
        if (searchIndex == null) {
            return;
        }

        long uidNext = searchIndex.getUidNext();
        int firstNewIndex = indexOfFirstUidAtLeast(uidNext);
        for (int i = firstNewIndex; i < messages.size(); i++) {
            MaildirMessageDescriptor msg = messages.get(i);
            try {
                addMessageToSearchIndex(msg, msg.getFlags(), null);
            } catch (IOException e) {
                LOGGER.log(Level.WARNING, MessageFormat.format(
                        L10N.getString("warn.index_message_failed"),
                        msg.getMessageNumber()), e);
            }
        }
    }

    /**
     * Returns the index of the first message whose UID is at least
     * {@code uid}, or {@code messages.size()} if every message is below it.
     */
    private int indexOfFirstUidAtLeast(long uid) {
        int lo = 0;
        int hi = messages.size();
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (messages.get(mid).getUid() < uid) {
                lo = mid + 1;
            } else {
                hi = mid;
            }
        }
        return lo;
    }

    /**
     * Rebuilds the search index from scratch.
     */
    private void rebuildSearchIndex() {
        Path indexPath = getSearchIndexPath();
        
        // Create new index with UID validity from the UID list
        long uidValidity = uidList.getUidValidity();
        long uidNext = uidList.getUidNext();
        
        searchIndex = new MessageIndex(indexPath, uidValidity, uidNext);
        
        // Index all messages
        for (MaildirMessageDescriptor msg : messages) {
            try {
                addMessageToSearchIndex(msg, msg.getFlags(), null);
            } catch (IOException e) {
                LOGGER.log(Level.WARNING, MessageFormat.format(
                        L10N.getString("warn.index_message_failed"), msg.getMessageNumber()), e);
            }
        }

        LOGGER.info(MessageFormat.format(
                L10N.getString("info.search_index_built"), searchIndex.getEntryCount(), name));
    }

    /**
     * Adds a single message to the search index.
     */
    private void addMessageToSearchIndex(MaildirMessageDescriptor msg, 
            Set<Flag> flags, OffsetDateTime internalDate) throws IOException {
        if (searchIndex == null) {
            return;
        }
        
        // Location is the filename in cur/
        String location = msg.getFilePath().getFileName().toString();
        
        long internalDateMillis = (internalDate != null ? internalDate : msg.getInternalDate())
                .toInstant().toEpochMilli();
        
        // Build index entry by parsing message headers, computing the
        // RFC 8474 EMAILID (content hash) in the same pass.
        try (ReadableByteChannel channel = getMessageContent(msg.getMessageNumber())) {
            MessageIndexEntry entry = indexBuilder.buildEntry(
                msg.getUid(),
                msg.getMessageNumber(),
                msg.getSize(),
                internalDateMillis,
                flags != null ? flags : EnumSet.noneOf(Flag.class),
                location,
                channel,
                newEmailIdDigest()
            );
            searchIndex.addEntry(entry);
        }
    }

    /**
     * Returns a fresh digest instance for computing RFC 8474 EMAILID, or
     * null if the algorithm is somehow unavailable (in which case entries
     * are indexed with an empty EMAILID rather than failing indexing
     * entirely -- SHA-256 is a JDK-mandatory algorithm so this is not
     * expected to happen in practice).
     */
    private static java.security.MessageDigest newEmailIdDigest() {
        try {
            return java.security.MessageDigest.getInstance("SHA-256");
        } catch (java.security.NoSuchAlgorithmException e) {
            LOGGER.log(Level.WARNING,
                    L10N.getString("warn.emailid_digest_unavailable"), e);
            return null;
        }
    }

}

