/*
 * MboxMailbox.java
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

import org.bluezoo.gumdrop.mailbox.MailboxChange;
import org.bluezoo.gumdrop.mailbox.MailboxChangeHub;
import org.bluezoo.gumdrop.mailbox.BackgroundWarmSkippedException;
import org.bluezoo.gumdrop.mailbox.MailboxInUseException;
import org.bluezoo.gumdrop.mailbox.AsyncMessageContent;
import org.bluezoo.gumdrop.mailbox.AsyncMessageWriter;
import org.bluezoo.gumdrop.mailbox.Flag;
import org.bluezoo.gumdrop.mailbox.ImapMessageDescriptor;
import org.bluezoo.gumdrop.mailbox.Mailbox;
import org.bluezoo.gumdrop.mailbox.MailboxIdFile;
import org.bluezoo.gumdrop.mailbox.MailboxRuntime;
import org.bluezoo.gumdrop.mailbox.MessageContext;
import org.bluezoo.gumdrop.mailbox.index.MailboxIndexKey;
import org.bluezoo.gumdrop.mailbox.index.MailboxIndexer;
import org.bluezoo.gumdrop.mailbox.MessageDescriptor;
import org.bluezoo.gumdrop.mailbox.AsyncFileChannels;
import org.bluezoo.gumdrop.mailbox.ParsedMessageContext;
import org.bluezoo.gumdrop.mailbox.SearchCriteria;
import org.bluezoo.gumdrop.mailbox.index.IndexedMessageContext;
import org.bluezoo.gumdrop.mailbox.index.MessageIndex;
import org.bluezoo.gumdrop.mailbox.index.MessageIndexBuilder;
import org.bluezoo.gumdrop.mailbox.index.MessageIndexEntry;
import org.bluezoo.util.ByteArrays;
import org.bluezoo.gumdrop.util.JulWarnings;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.CompletionHandler;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.ReadableByteChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.Collections;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.text.MessageFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.ResourceBundle;
import java.util.Set;
import java.util.concurrent.Semaphore;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Arrays;

/**
 * Mbox-format mailbox implementation.
 * 
 * <p>This implementation handles the standard Unix mbox format as defined
 * in RFC 4155. An mbox file contains multiple messages separated by
 * "From " envelope lines.
 * 
 * <p><b>Mbox Format:</b>
 * <pre>
 * From sender@example.com Mon Jan  1 00:00:00 2025
 * [RFC 822 message headers]
 * 
 * [message body]
 * 
 * From another@example.com Tue Jan  2 00:00:00 2025
 * [next message...]
 * </pre>
 * 
 * <p><b>From_ Escaping:</b> Lines in the message body that begin with
 * "From " are escaped by prepending "&gt;" to become "&gt;From ". When
 * reading, this escaping is reversed.
 * 
 * <p>This implementation uses file locking to prevent concurrent access.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 * @see <a href="https://www.rfc-editor.org/rfc/rfc4155">RFC 4155 - The application/mbox Media Type</a>
 */
public final class MboxMailbox implements Mailbox {

    private static final Logger LOGGER = Logger.getLogger(MboxMailbox.class.getName());
    private static final ResourceBundle L10N =
            ResourceBundle.getBundle("org.bluezoo.gumdrop.mailbox.L10N");

    /** The "From " line prefix that starts each message */
    private static final byte[] FROM_PREFIX = "From ".getBytes(StandardCharsets.US_ASCII);
    
    /** The escaped From prefix in message bodies */
    private static final byte[] ESCAPED_FROM_PREFIX = ">From ".getBytes(StandardCharsets.US_ASCII);
    
    /** LF line terminator - used as the definitive line end marker (works for both LF and CRLF) */
    private static final byte LF = '\n';
    
    /** CR character - used with LF for CRLF line endings per RFC 5322 */
    private static final byte CR = '\r';
    
    /** CRLF sequence for line endings */
    private static final byte[] CRLF = { '\r', '\n' };

    /** Date format for mbox From_ lines: "Mon Jan  1 00:00:00 2025" */
    private static final DateTimeFormatter MBOX_DATE_FORMAT = 
        DateTimeFormatter.ofPattern("EEE MMM ppd HH:mm:ss yyyy", Locale.US);

    private final Path mboxFile;

    /** RFC 8474 MAILBOXID for this mailbox; see {@link #getMailboxId()}. */
    private String mailboxId;
    private final String name;
    private final boolean readOnly;
    
    private FileChannel channel;
    private FileLock lock;
    
    /** Indexed message descriptors with file offsets */
    private List<MboxMessageDescriptor> messages;
    
    /** Messages marked for deletion */
    private Set<Integer> deletedMessages;
    
    /** Pending append data */
    private Path appendSpool;
    private FileChannel appendOut;
    private FromLineTransform appendEscaper;
    private int appendLast;
    // the append open through openAsyncAppend, if any
    private volatile MboxAsyncWriter asyncWriter;
    private OffsetDateTime appendDate;
    private Set<Flag> appendFlags;

    /** The messages' IMAP UIDs, in message number order. */
    private long[] uids = new long[0];
    private MboxUidList uidList;
    /**
     * Each message's flags as this view knows them, by UID. Changes made
     * through other views arrive through {@link #apply}.
     */
    private final Map<Long, Set<Flag>> viewFlags = new HashMap<Long, Set<Flag>>();
    /** The file's messages as last scanned, which may run ahead of the view. */
    private List<MboxMessageDescriptor> onDisk = new ArrayList<MboxMessageDescriptor>();
    private long[] onDiskUids = new long[0];
    private long seenGeneration;
    private Object seenKey;
    private long seenSize;
    private long seenModified;
    /** The search index no longer matches the view's numbering. */
    private boolean indexStale;

    /** Search index for fast message searching */
    private MessageIndex searchIndex;

    /** Builder for creating index entries */
    private final MessageIndexBuilder indexBuilder;

    /**
     * Per-canonical-path state shared by every view of an mbox file in this
     * process. Java file locks are per-JVM, so a view must hold the gate
     * before taking the file lock: two at once would be an
     * {@link java.nio.channels.OverlappingFileLockException}. It is held for
     * one operation, never for the life of a view.
     * Reference-counted so an unused entry is not leaked once every
     * view of a path has closed.
     *
     * <p>A binary {@link Semaphore}, not a {@link
     * java.util.concurrent.locks.ReentrantLock}, which has an owner thread.
     */
    private static final Map<Path, JvmMailboxGate> JVM_GATES = new HashMap<>();

    /**
     * Test-only: if non-null, invoked on a thread immediately before it
     * blocks on the per-file JVM gate semaphore.
     */
    static volatile Runnable beforeJvmGateAcquire;

    /**
     * How long a session waits for another to let go of the mailbox, which a
     * storage thread cannot be left blocked on for ever. Package-private so
     * tests can shorten it.
     */
    static volatile long gateWaitMillis = 30000L;

    private static final class JvmMailboxGate {
        /** Held only while the file is scanned or written. */
        final Semaphore permit = new Semaphore(1);
        int refCount;
        /** Counts this process's writes, so views know to look again. */
        volatile long generation;
        /** The view holding the right to remove messages, if any. */
        MboxMailbox remover;
    }

    /** Whether a view holds the removal reservation for an mbox file. */
    static synchronized boolean isRemovalReserved(Path file) throws IOException {
        if (!Files.exists(file)) {
            return false;
        }
        JvmMailboxGate g = JVM_GATES.get(file.toRealPath());
        return g != null && g.remover != null;
    }

    private Path gatePath;
    private JvmMailboxGate gate;

    private static synchronized JvmMailboxGate acquireGateRef(Path canonicalPath) {
        JvmMailboxGate g = JVM_GATES.get(canonicalPath);
        if (g == null) {
            g = new JvmMailboxGate();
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
     * Creates and opens an mbox mailbox.
     *
     * @param mboxFile the mbox file path
     * @param name the mailbox name
     * @param readOnly true to open in read-only mode
     * @throws IOException if the mailbox cannot be opened
     */
    public MboxMailbox(Path mboxFile, String name, boolean readOnly) throws IOException {
        this.mboxFile = mboxFile;
        this.name = name;
        this.readOnly = readOnly;
        this.deletedMessages = new HashSet<>();
        this.messages = new ArrayList<>();
        this.indexBuilder = new MessageIndexBuilder();

        // Create file if it doesn't exist
        if (!Files.exists(mboxFile)) {
            if (readOnly) {
                throw new IOException("Mailbox file does not exist: " + mboxFile);
            }
            Files.createFile(mboxFile);
        }

        // Wait for any other view that is scanning or writing this file
        gatePath = mboxFile.toRealPath();
        gate = acquireGateRef(gatePath);
        MailboxIndexer indexer = MailboxRuntime.getIndexer();
        if (indexer != null && indexer.isCurrentThread()) {
            // Running on the single MailboxIndexer worker thread (a
            // background warming job): never block here. A concurrent
            // live opener already holding this gate may itself be
            // waiting on THIS thread via ensureFreshBlocking() to finish
            // its own index rebuild - blocking would deadlock. Warming an
            // already-in-use mailbox is redundant anyway, so just skip.
            if (!gate.permit.tryAcquire()) {
                releaseGateRef(gatePath, gate);
                gate = null;
                throw new BackgroundWarmSkippedException(
                        "Mailbox busy, skipping background warm: " + mboxFile);
            }
        } else {
            try {
                Runnable hook = beforeJvmGateAcquire;
                if (hook != null) {
                    hook.run();
                }
                if (!gate.permit.tryAcquire(gateWaitMillis, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                    releaseGateRef(gatePath, gate);
                    gate = null;
                    throw new MailboxInUseException("Mailbox in use: " + mboxFile);
                }
            } catch (InterruptedException e) {
                releaseGateRef(gatePath, gate);
                gate = null;
                Thread.currentThread().interrupt();
                throw new IOException("Interrupted waiting for mailbox: " + mboxFile, e);
            }
        }

        boolean initialized = false;
        boolean entered = false;
        try {
            openChannel();
            lockFile(!readOnly);
            entered = true;

            uidList = new MboxUidList(mboxFile);
            uidList.load();

            // Index the messages
            indexMessages();
            onDisk = new ArrayList<MboxMessageDescriptor>(messages);
            onDiskUids = uids;
            noteFile();
            for (long uid : uids) {
                viewFlags.put(Long.valueOf(uid), uidList.getFlags(uid));
            }

            // Load or create RFC 8474 MAILBOXID
            mailboxId = loadOrCreateMailboxId();

            entered = false;
            leave();

            // Load or build search index
            loadOrBuildSearchIndex();
            initialized = true;
        } finally {
            if (entered) {
                leave();
            }
            if (!initialized) {
                if (channel != null) {
                    channel.close();
                }
                releaseGateRef(gatePath, gate);
            }
        }
    }

    @Override
    public String getName() {
        return name;
    }

    @Override
    public boolean isReadOnly() {
        return readOnly;
    }

    private MailboxChangeHub changes;
    private Object changesKey;

    /** Has this mailbox's changes told to those listening under a key. */
    void publishTo(MailboxChangeHub changes, Object key) {
        this.changes = changes;
        this.changesKey = key;
    }

    @Override
    public boolean reserveRemoval() throws IOException {
        if (gate == null) {
            throw new IOException("Mailbox is closed");
        }
        synchronized (MboxMailbox.class) {
            if (gate.remover == null) {
                gate.remover = this;
            }
            return gate.remover == this;
        }
    }

    /**
     * Applies an addition or removal another view made. The message is named
     * by its UID, which tells identical messages apart.
     */
    @Override
    public boolean apply(MailboxChange change) throws IOException {
        if (gate == null || change.getStoredAs() == null
                || !change.getMailboxName().equals(getName())) {
            return false;
        }
        long uid = Long.parseLong(change.getStoredAs());
        if (change.getType() == MailboxChange.Type.MESSAGE_EXPUNGED) {
            int at = Arrays.binarySearch(uids, uid);
            if (at < 0) {
                return false;
            }
            sync();
            drop(at);
            return true;
        }
        if (change.getType() == MailboxChange.Type.FLAGS_CHANGED) {
            if (Arrays.binarySearch(uids, uid) < 0
                    || change.getFlags().equals(viewFlags.get(Long.valueOf(uid)))) {
                return false;
            }
            viewFlags.put(Long.valueOf(uid), change.getFlags());
            return true;
        }
        if (change.getType() != MailboxChange.Type.MESSAGE_ADDED) {
            return false;
        }
        int before = messages.size();
        sync();
        takeArrivals();
        return messages.size() > before;
    }

    /**
     * Takes the file to scan or write it: the in-process gate and then the
     * file lock, which other programs honour. Both are let go by
     * {@link #leave}, so neither outlasts one operation.
     */
    private void enter(boolean write) throws IOException {
        try {
            Runnable hook = beforeJvmGateAcquire;
            if (hook != null) {
                hook.run();
            }
            if (!gate.permit.tryAcquire(gateWaitMillis, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                throw new MailboxInUseException("Mailbox in use: " + mboxFile);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted waiting for mailbox: " + mboxFile, e);
        }
        boolean locked = false;
        try {
            lockFile(write);
            locked = true;
        } finally {
            if (!locked) {
                gate.permit.release();
            }
        }
    }

    private void lockFile(boolean write) throws IOException {
        lock = write ? channel.lock() : channel.lock(0, Long.MAX_VALUE, true);
    }

    private void leave() {
        try {
            if (lock != null && lock.isValid()) {
                lock.release();
            }
        } catch (IOException e) {
            LOGGER.log(Level.FINE, e.getMessage(), e);
        } finally {
            lock = null;
            gate.permit.release();
        }
    }

    private void openChannel() throws IOException {
        channel = readOnly
                ? FileChannel.open(mboxFile, StandardOpenOption.READ)
                : FileChannel.open(mboxFile, StandardOpenOption.READ,
                        StandardOpenOption.WRITE);
    }

    /** Remembers the file as it was last scanned. */
    private void noteFile() throws IOException {
        BasicFileAttributes attributes = Files.readAttributes(mboxFile, BasicFileAttributes.class);
        seenGeneration = gate.generation;
        seenKey = attributes.fileKey();
        seenSize = attributes.size();
        seenModified = attributes.lastModifiedTime().toMillis();
    }

    private boolean fileChanged() throws IOException {
        BasicFileAttributes attributes = Files.readAttributes(mboxFile, BasicFileAttributes.class);
        return seenGeneration != gate.generation
                || (seenKey != null && !seenKey.equals(attributes.fileKey()))
                || seenSize != attributes.size()
                || seenModified != attributes.lastModifiedTime().toMillis();
    }

    /**
     * Looks at the file again if it has been written since this view last
     * did. Until then the view reads the copy it opened, which a rewrite by
     * rename leaves whole.
     */
    private void sync() throws IOException {
        if (channel != null && fileChanged()) {
            enter(false);
            try {
                rescan();
            } finally {
                leave();
            }
        }
    }

    /**
     * Scans the file as it is now, with the file entered. The view keeps its
     * own messages and numbering; each is pointed at where it now lies, and
     * what is new or gone waits for {@link #apply}.
     */
    private void rescan() throws IOException {
        boolean write = !lock.isShared();
        lock.release();
        channel.close();
        openChannel();
        lockFile(write);
        List<MboxMessageDescriptor> view = new ArrayList<MboxMessageDescriptor>(messages);
        long[] viewUids = uids;
        uidList.load();
        indexMessages();
        onDisk = new ArrayList<MboxMessageDescriptor>(messages);
        onDiskUids = uids;
        messages.clear();
        for (int i = 0; i < view.size(); i++) {
            int at = Arrays.binarySearch(onDiskUids, viewUids[i]);
            MboxMessageDescriptor old = view.get(i);
            // one no longer in the file cannot be read, and waits to be dropped
            messages.add(at < 0
                    ? new MboxMessageDescriptor(i + 1, -1, -1, old.getUniqueId(), -1, -1,
                            old.recordedDate())
                    : renumbered(onDisk.get(at), i + 1));
        }
        uids = viewUids;
        noteFile();
    }

    private static MboxMessageDescriptor renumbered(MboxMessageDescriptor msg, int number) {
        return new MboxMessageDescriptor(number, msg.getStartOffset(), msg.getEndOffset(),
                msg.getUniqueId(), msg.getFromOffset(), msg.getRegionEnd(), msg.recordedDate());
    }

    /** Takes into the view what has arrived after its last message. */
    private void takeArrivals() {
        long last = uids.length == 0 ? 0 : uids[uids.length - 1];
        for (int i = 0; i < onDisk.size(); i++) {
            if (onDiskUids[i] > last) {
                messages.add(renumbered(onDisk.get(i), messages.size() + 1));
                uids = Arrays.copyOf(uids, uids.length + 1);
                uids[uids.length - 1] = onDiskUids[i];
                viewFlags.put(Long.valueOf(onDiskUids[i]), uidList.getFlags(onDiskUids[i]));
                indexStale = true;
            }
        }
    }

    /** Drops a message from the view, moving those after it down. */
    private void drop(int index) {
        viewFlags.remove(Long.valueOf(uids[index]));
        messages.remove(index);
        for (int i = index; i < messages.size(); i++) {
            messages.set(i, renumbered(messages.get(i), i + 1));
        }
        long[] left = new long[uids.length - 1];
        System.arraycopy(uids, 0, left, 0, index);
        System.arraycopy(uids, index + 1, left, index, left.length - index);
        uids = left;
        Set<Integer> marks = new HashSet<Integer>();
        for (Integer marked : deletedMessages) {
            if (marked.intValue() != index + 1) {
                marks.add(marked.intValue() > index + 1
                        ? Integer.valueOf(marked.intValue() - 1) : marked);
            }
        }
        deletedMessages.clear();
        deletedMessages.addAll(marks);
        indexStale = true;
    }

    private void publish(MailboxChange.Type type, String uniqueId, long uid, Set<Flag> flags) {
        if (changes != null) {
            changes.publish(changesKey, MailboxChange.message(type, getName(), uniqueId,
                    flags, String.valueOf(uid)));
        }
    }

    @Override
    public void close(boolean expunge) throws IOException {
        if (gate == null) {
            return;
        }
        MboxAsyncWriter unfinished = asyncWriter;
        if (unfinished != null) {
            unfinished.abort();
        }
        discardAppend();
        try {
            if (expunge && !readOnly) {
                Set<Integer> going = deleted();
                if (!going.isEmpty()) {
                    remove(going);
                }
            }
            
            // Save search index if modified
            if (searchIndex != null && searchIndex.isDirty() && !readOnly && !indexStale) {
                enter(true);
                try {
                    searchIndex.save();
                } catch (IOException e) {
                    LOGGER.log(Level.WARNING,
                            L10N.getString("warn.failed_save_search_index"), e);
                } finally {
                    leave();
                }
            }
        } finally {
            deletedMessages.clear();
            messages.clear();
            searchIndex = null;
            synchronized (MboxMailbox.class) {
                if (gate.remover == this) {
                    gate.remover = null;
                }
            }
            releaseGateRef(gatePath, gate);
            gate = null;
            if (channel != null) {
                channel.close();
                channel = null;
            }
        }
    }

    @Override
    public int getMessageCount() throws IOException {
        int count = 0;
        for (int i = 0; i < messages.size(); i++) {
            if (!deletedMessages.contains(i + 1)) {
                count++;
            }
        }
        return count;
    }

    @Override
    public long getMailboxSize() throws IOException {
        long size = 0;
        for (int i = 0; i < messages.size(); i++) {
            if (!deletedMessages.contains(i + 1)) {
                size += messages.get(i).getSize();
            }
        }
        return size;
    }

    @Override
    public Iterator<MessageDescriptor> getMessageList() throws IOException {
        List<MessageDescriptor> visible = new ArrayList<>();
        for (int i = 0; i < messages.size(); i++) {
            if (!deletedMessages.contains(i + 1)) {
                visible.add(messages.get(i));
            }
        }
        return visible.iterator();
    }

    @Override
    public MessageDescriptor getMessage(int messageNumber) throws IOException {
        if (messageNumber < 1 || messageNumber > messages.size()) {
            return null;
        }
        if (deletedMessages.contains(messageNumber)) {
            return null;
        }
        return new Described(messages.get(messageNumber - 1));
    }

    /** A message as IMAP sees it, with its flags as they are now. */
    private final class Described extends MboxMessageDescriptor
            implements ImapMessageDescriptor {

        Described(MboxMessageDescriptor msg) {
            super(msg.getMessageNumber(), msg.getStartOffset(), msg.getEndOffset(),
                    msg.getUniqueId(), msg.getFromOffset(), msg.getRegionEnd(),
                    msg.recordedDate());
        }

        @Override
        public long getUID() {
            return uids[getMessageNumber() - 1];
        }

        @Override
        public Set<String> getFlags() {
            Set<String> atoms = new HashSet<String>();
            Set<Flag> set = viewFlags.get(Long.valueOf(getUID()));
            if (set != null) {
                for (Flag flag : set) {
                    atoms.add(flag.getImapAtom());
                }
            }
            return atoms;
        }

        @Override
        public OffsetDateTime getInternalDate() {
            return recordedDate();
        }
    }

    @Override
    @Deprecated
    public ReadableByteChannel getMessageContent(int messageNumber) throws IOException {
        sync();
        MboxMessageDescriptor msg = readableMessage(messageNumber);
        return new MboxContentChannel(channel, msg.getStartOffset(), msg.getEndOffset(),
                Long.MAX_VALUE, MboxContentChannel.CHUNK);
    }

    /**
     * Opens an asynchronous reader for the message (POP3 RETR/TOP, IMAP
     * FETCH). The file is read a chunk at a time with asynchronous positional
     * reads and unescaped as it goes (see {@link MboxAsyncContent}), so the
     * message is not held whole. The size is found first by reading the
     * message through once, here on the storage thread.
     *
     * @return the reader; where the file system has no asynchronous channels
     *         it reads on threads of its own
     */
    @Override
    public AsyncMessageContent openAsyncContent(int messageNumber) throws IOException {
        enter(false);
        try {
            if (fileChanged()) {
                rescan();
            }
            MboxMessageDescriptor msg = readableMessage(messageNumber);
            java.nio.channels.AsynchronousFileChannel async =
                    AsyncFileChannels.open(mboxFile, StandardOpenOption.READ);
            try {
                long[] measured = MboxContentChannel.measure(channel, msg.getStartOffset(),
                        msg.getEndOffset(), 0);
                return new MboxAsyncContent(async, msg.getStartOffset(), msg.getEndOffset(),
                        measured[0], measured[1], MboxContentChannel.CHUNK);
            } catch (IOException | RuntimeException e) {
                async.close();
                throw e;
            }
        } finally {
            leave();
        }
    }

    @Override
    public long getMessageTopEndOffset(int messageNumber, int bodyLines)
            throws IOException {
        sync();
        MboxMessageDescriptor msg = readableMessage(messageNumber);
        return MboxContentChannel.measure(channel, msg.getStartOffset(), msg.getEndOffset(),
                bodyLines)[2];
    }

    /** The message, which must exist and not be deleted. */
    private MboxMessageDescriptor readableMessage(int messageNumber) throws IOException {
        if (messageNumber < 1 || messageNumber > messages.size()) {
            throw new IOException("Invalid message number: " + messageNumber);
        }
        if (deletedMessages.contains(messageNumber)) {
            throw new IOException("Message is deleted: " + messageNumber);
        }
        MboxMessageDescriptor msg = messages.get(messageNumber - 1);
        if (msg.getStartOffset() < 0) {
            throw new IOException("Message has been removed: " + messageNumber);
        }
        return msg;
    }

    @Override
    @Deprecated
    public ReadableByteChannel getMessageTop(int messageNumber, int bodyLines) throws IOException {
        sync();
        MboxMessageDescriptor msg = readableMessage(messageNumber);
        long end = MboxContentChannel.measure(channel, msg.getStartOffset(), msg.getEndOffset(),
                bodyLines)[2];
        return new MboxContentChannel(channel, msg.getStartOffset(), msg.getEndOffset(), end,
                MboxContentChannel.CHUNK);
    }

    @Override
    public void deleteMessage(int messageNumber) throws IOException {
        if (readOnly) {
            throw new IOException("Mailbox is read-only");
        }
        if (messageNumber < 1 || messageNumber > messages.size()) {
            throw new IOException("Invalid message number: " + messageNumber);
        }
        deletedMessages.add(messageNumber);
    }

    @Override
    public boolean isDeleted(int messageNumber) throws IOException {
        return deletedMessages.contains(messageNumber);
    }

    @Override
    public void undeleteAll() throws IOException {
        deletedMessages.clear();
    }

    @Override
    public List<Integer> expunge() throws IOException {
        if (readOnly) {
            throw new IOException("Mailbox is read-only");
        }
        
        Set<Integer> going = deleted();
        List<Integer> expunged = new ArrayList<Integer>(going);
        Collections.sort(expunged);
        
        if (!expunged.isEmpty()) {
            remove(going);
        }
        
        return expunged;
    }

    /** The messages marked for deletion, or flagged \Deleted. */
    private Set<Integer> deleted() {
        Set<Integer> numbers = new HashSet<Integer>(deletedMessages);
        for (int i = 0; i < uids.length; i++) {
            Set<Flag> set = viewFlags.get(Long.valueOf(uids[i]));
            if (set != null && set.contains(Flag.DELETED)) {
                numbers.add(Integer.valueOf(i + 1));
            }
        }
        return numbers;
    }

    @Override
    public Set<Flag> getFlags(int messageNumber) throws IOException {
        Set<Flag> copy = EnumSet.noneOf(Flag.class);
        if (messageNumber >= 1 && messageNumber <= uids.length) {
            Set<Flag> set = viewFlags.get(Long.valueOf(uids[messageNumber - 1]));
            if (set != null) {
                copy.addAll(set);
            }
        }
        return copy;
    }

    @Override
    public void setFlags(int messageNumber, Set<Flag> flags, boolean add) throws IOException {
        storeFlags(messageNumber, flags, add, false);
    }

    @Override
    public void replaceFlags(int messageNumber, Set<Flag> flags) throws IOException {
        storeFlags(messageNumber, flags, true, true);
    }

    /**
     * Changes a message's flags, working from what is recorded now so that a
     * change made through another view is kept.
     */
    private void storeFlags(int messageNumber, Set<Flag> flags, boolean add, boolean replace)
            throws IOException {
        if (readOnly) {
            throw new IOException("Mailbox is read-only");
        }
        if (messageNumber < 1 || messageNumber > uids.length) {
            throw new IOException("Invalid message number: " + messageNumber);
        }
        long uid = uids[messageNumber - 1];
        Set<Flag> now;
        boolean changed;
        enter(true);
        try {
            uidList.load();
            if (!uidList.contains(uid)) {
                return; // removed meanwhile; apply will say so
            }
            Set<Flag> before = uidList.getFlags(uid);
            Set<Flag> wanted = uidList.getFlags(uid);
            if (replace) {
                wanted.clear();
                wanted.addAll(flags);
            } else if (add) {
                wanted.addAll(flags);
            } else {
                wanted.removeAll(flags);
            }
            uidList.setFlags(uid, wanted);
            now = uidList.getFlags(uid);
            changed = !now.equals(before);
            uidList.save();
        } finally {
            leave();
        }
        viewFlags.put(Long.valueOf(uid), now);
        if (changed) {
            publish(MailboxChange.Type.FLAGS_CHANGED,
                    messages.get(messageNumber - 1).getUniqueId(), uid, now);
        }
    }

    @Override
    public List<Integer> expungeMessages(List<Integer> messageNumbers) throws IOException {
        if (readOnly) {
            throw new IOException("Mailbox is read-only");
        }
        Set<Integer> named = new HashSet<Integer>();
        for (Integer number : messageNumbers) {
            if (number.intValue() >= 1 && number.intValue() <= messages.size()) {
                named.add(number);
            }
        }
        List<Integer> expunged = new ArrayList<Integer>(named);
        Collections.sort(expunged);
        if (!expunged.isEmpty()) {
            remove(named);
        }
        return expunged;
    }

    @Override
    public long getUid(int messageNumber) throws IOException {
        if (messageNumber < 1 || messageNumber > uids.length) {
            throw new IOException("Invalid message number: " + messageNumber);
        }
        return uids[messageNumber - 1];
    }

    @Override
    public long getUidValidity() {
        return uidList.getUidValidity();
    }

    @Override
    public long getUidNext() {
        return uidList.getUidNext();
    }

    @Override
    public String getUniqueId(int messageNumber) throws IOException {
        if (messageNumber < 1 || messageNumber > messages.size()) {
            throw new IOException("Invalid message number: " + messageNumber);
        }

        // UID is computed once at index time — never re-hash on the loop.
        return messages.get(messageNumber - 1).getUniqueId();
    }

    @Override
    public String getEmailId(int messageNumber) throws IOException {
        if (searchIndex == null) {
            return null;
        }
        ensureSearchIndex();
        MessageIndexEntry entry = searchIndex.getEntryByMessageNumber(messageNumber);
        if (entry == null) {
            return null;
        }
        String emailId = entry.getEmailId();
        return emailId.isEmpty() ? null : emailId;
    }

    @Override
    @Deprecated
    public void startAppendMessage(Set<Flag> flags, OffsetDateTime internalDate) throws IOException {
        if (readOnly) {
            throw new IOException("Mailbox is read-only");
        }
        if (appendOut != null) {
            throw new IllegalStateException("Append already in progress");
        }
        
        OffsetDateTime date = (internalDate != null) ? internalDate
                : OffsetDateTime.now(ZoneOffset.UTC);
        appendSpool = Files.createTempFile(mboxFile.getParent(), "append", ".tmp");
        boolean started = false;
        try {
            appendOut = FileChannel.open(appendSpool, StandardOpenOption.READ,
                    StandardOpenOption.WRITE);
            writeFully(appendOut, ByteBuffer.wrap(fromLine(date)));
            started = true;
        } finally {
            if (!started) {
                discardAppend();
            }
        }
        appendEscaper = FromLineTransform.escaping();
        appendLast = -1;
        appendFlags = flags;
        appendDate = date;
    }

    @Override
    @Deprecated
    public void appendMessageContent(ByteBuffer data) throws IOException {
        if (appendOut == null) {
            throw new IllegalStateException("No append in progress");
        }
        ByteBuffer escaped = ByteBuffer.allocate(8192);
        while (data.hasRemaining()) {
            appendEscaper.receive(data, escaped);
            spool(escaped);
        }
    }

    /** Writes what has been escaped to the spool and empties the buffer. */
    private void spool(ByteBuffer escaped) throws IOException {
        escaped.flip();
        if (escaped.hasRemaining()) {
            appendLast = escaped.get(escaped.limit() - 1);
            writeFully(appendOut, escaped);
        }
        escaped.clear();
    }

    private static void writeFully(FileChannel out, ByteBuffer data) throws IOException {
        while (data.hasRemaining()) {
            out.write(data);
        }
    }

    private void discardAppend() throws IOException {
        try {
            if (appendOut != null) {
                appendOut.close();
            }
        } finally {
            appendOut = null;
            appendEscaper = null;
            appendFlags = null;
            appendDate = null;
            if (appendSpool != null) {
                Files.deleteIfExists(appendSpool);
                appendSpool = null;
            }
        }
    }

    /**
     * Begins an append that takes the message a chunk at a time, writing it
     * to the end of the file as it arrives with asynchronous positional
     * writes, so the message is not held whole (see
     * {@link MboxAsyncWriter}). Only one append can be open at a time.
     *
     * @return the writer, or null if the file system has no asynchronous
     *         channels, in which case callers use {@link #startAppendMessage}
     */
    @Override
    public AsyncMessageWriter openAsyncAppend(Set<Flag> flags, OffsetDateTime internalDate)
            throws IOException {
        if (readOnly) {
            throw new IOException("Mailbox is read-only");
        }
        if (appendOut != null || asyncWriter != null) {
            throw new IllegalStateException("Append already in progress");
        }
        Path spool = Files.createTempFile(mboxFile.getParent(), "append", ".tmp");
        java.nio.channels.AsynchronousFileChannel out = null;
        try {
            out = AsyncFileChannels.open(spool, StandardOpenOption.WRITE);
            OffsetDateTime date = internalDate != null ? internalDate : OffsetDateTime.now(ZoneOffset.UTC);
            Set<Flag> copy = flags != null && !flags.isEmpty() ? EnumSet.copyOf(flags) : null;
            MboxAsyncWriter writer = new MboxAsyncWriter(out, spool, copy, date);
            asyncWriter = writer;
            writer.submit(ByteBuffer.wrap(fromLine(date)), null, 0, null, false);
            return writer;
        } catch (IOException | RuntimeException e) {
            asyncWriter = null;
            if (out != null) {
                out.close();
            }
            Files.deleteIfExists(spool);
            throw e;
        }
    }

    /**
     * Takes one message as chunks arrive. Each chunk is run through
     * {@link FromLineTransform} (so a {@code From } line is stored as
     * {@code >From }) and written to a spool file; writes may complete in any
     * order. When all have, {@link #commit} copies the message onto the
     * mailbox, which is the only time the mailbox is held, so a slow sender
     * does not keep others out. Abandoning it leaves the mailbox untouched.
     */
    private final class MboxAsyncWriter implements AsyncMessageWriter {

        private final java.nio.channels.AsynchronousFileChannel out;
        private final Path spool;
        private final Set<Flag> flags;
        private final OffsetDateTime date;
        private final FromLineTransform escaper = FromLineTransform.escaping();
        private long writePosition;
        private int lastByte = -1;
        private int pendingWrites;
        private Throwable failure;
        private boolean finishing;
        private boolean aborted;
        private boolean done;
        private CompletionHandler<Long, Void> finishWaiting;

        MboxAsyncWriter(java.nio.channels.AsynchronousFileChannel out, Path spool,
                Set<Flag> flags, OffsetDateTime date) {
            this.out = out;
            this.spool = spool;
            this.flags = flags;
            this.date = date;
        }

        @Override
        public void write(ByteBuffer src, CompletionHandler<Integer, ByteBuffer> handler) {
            int length = src.remaining();
            synchronized (this) {
                if (finishing || aborted || done || failure != null) {
                    handler.failed(failure != null ? failure
                            : new IOException("The append has ended"), src);
                    return;
                }
            }
            // room for every line that gains an angle bracket, and for what was held back
            ByteBuffer escaped = ByteBuffer.allocate(length + length / 4 + 16);
            escaper.receive(src, escaped);
            escaped.flip();
            if (!escaped.hasRemaining()) {
                handler.completed(Integer.valueOf(length), src);
                return;
            }
            submit(escaped, handler, length, src, true);
        }

        /**
         * Gives the data its place in the file, now, so that the caller need
         * not wait for one write before the next, and writes it.
         */
        void submit(ByteBuffer data, CompletionHandler<Integer, ByteBuffer> handler,
                int reported, ByteBuffer attachment, boolean content) {
            long at;
            synchronized (this) {
                at = writePosition;
                writePosition += data.remaining();
                pendingWrites++;
                if (content && data.hasRemaining()) {
                    lastByte = data.get(data.limit() - 1) & 0xff;
                }
            }
            writeFully(data, at, handler, reported, attachment);
        }

        private void writeFully(final ByteBuffer data, final long at,
                final CompletionHandler<Integer, ByteBuffer> handler,
                final int reported, final ByteBuffer attachment) {
            out.write(data, at, null, new CompletionHandler<Integer, Void>() {
                @Override
                public void completed(Integer result, Void ignored) {
                    if (data.hasRemaining()) {
                        writeFully(data, at + result.intValue(), handler, reported, attachment);
                        return;
                    }
                    if (handler != null) {
                        handler.completed(Integer.valueOf(reported), attachment);
                    }
                    writeEnded(null);
                }

                @Override
                public void failed(Throwable error, Void ignored) {
                    if (handler != null) {
                        handler.failed(error, attachment);
                    }
                    writeEnded(error);
                }
            });
        }

        // the last write to end runs what was waiting for it
        private void writeEnded(Throwable error) {
            CompletionHandler<Long, Void> waiting = null;
            boolean cleanUp = false;
            synchronized (this) {
                if (error != null && failure == null) {
                    failure = error;
                }
                pendingWrites--;
                if (pendingWrites == 0) {
                    waiting = finishWaiting;
                    finishWaiting = null;
                    cleanUp = aborted && waiting == null && !done;
                }
            }
            if (waiting != null) {
                complete(waiting);
            } else if (cleanUp) {
                cut();
            }
        }

        @Override
        public boolean wantsPause() {
            return false;
        }

        @Override
        public void finish(CompletionHandler<Long, Void> handler) {
            synchronized (this) {
                if (finishing || done || aborted) {
                    handler.failed(new IllegalStateException("The append has ended"), null);
                    return;
                }
                finishing = true;
            }
            // what was held back, then the line end the message needs, and the
            // blank line that terminates every message. It is the separator that
            // indexing strips, so writing it after each message (not before the
            // next) keeps a message's content the same whether or not another
            // message follows it.
            ByteBuffer tail = ByteBuffer.allocate(16);
            escaper.finish(tail);
            tail.flip();
            ByteBuffer ends = ByteBuffer.allocate(tail.remaining() + 4);
            ends.put(tail);
            int last;
            synchronized (this) {
                last = ends.position() > 0 ? ends.get(ends.position() - 1) & 0xff : lastByte;
            }
            if (last != LF) {
                ends.put(CR);
                ends.put(LF);
            }
            ends.put(CR);
            ends.put(LF);
            ends.flip();
            submit(ends, null, 0, null, false);
            synchronized (this) {
                if (pendingWrites > 0) {
                    finishWaiting = handler;
                    return;
                }
            }
            complete(handler);
        }

        private void complete(CompletionHandler<Long, Void> handler) {
            Throwable error;
            synchronized (this) {
                error = failure != null ? failure
                        : aborted ? new IOException("The append was aborted") : null;
            }
            if (error != null) {
                cut();
                handler.failed(error, null);
                return;
            }
            long uid;
            try {
                out.close();
                FileChannel staged = FileChannel.open(spool, StandardOpenOption.READ);
                try {
                    uid = commit(staged, flags, date);
                } finally {
                    staged.close();
                }
            } catch (IOException | RuntimeException e) {
                cut();
                handler.failed(e, null);
                return;
            }
            cut();
            handler.completed(Long.valueOf(uid), null);
        }

        @Override
        public void abort() {
            synchronized (this) {
                if (done || aborted) {
                    return;
                }
                aborted = true;
                if (pendingWrites > 0 || finishWaiting != null) {
                    return; // the last write to end cuts the file back
                }
            }
            cut();
        }

        @Override
        public void close() {
            abort();
        }

        /** Ends the append and removes the spool file. */
        private void cut() {
            synchronized (this) {
                if (done) {
                    return;
                }
                done = true;
            }
            try {
                out.close();
                Files.deleteIfExists(spool);
            } catch (IOException e) {
                LOGGER.log(Level.WARNING, L10N.getString("warn.failed_truncate_after_aborted_append"), e);
            }
            asyncWriter = null;
        }
    }

    @Override
    @Deprecated
    public long endAppendMessage() throws IOException {
        if (appendOut == null) {
            throw new IllegalStateException("No append in progress");
        }
        try {
            ByteBuffer tail = ByteBuffer.allocate(64);
            boolean finished;
            do {
                finished = appendEscaper.finish(tail);
                spool(tail);
            } while (!finished);
            if (appendLast != LF) {
                writeFully(appendOut, ByteBuffer.wrap(new byte[]{CR, LF}));
            }
            // The mbox blank line that terminates every message. It is the
            // separator that indexing strips, so writing it after each
            // message (not before the next) keeps a message's content the
            // same whether or not another message follows it.
            writeFully(appendOut, ByteBuffer.wrap(new byte[]{CR, LF}));
            return commit(appendOut, appendFlags, appendDate);
        } finally {
            discardAppend();
        }
    }

    /**
     * The "From " envelope line, with CRLF for consistency with RFC 5322
     * message content.
     */
    private static byte[] fromLine(OffsetDateTime date) {
        return ("From MAILER-DAEMON@localhost "
                + date.withOffsetSameInstant(ZoneOffset.UTC).format(MBOX_DATE_FORMAT) + "\r\n")
                .getBytes(StandardCharsets.US_ASCII);
    }

    /**
     * Adds a whole escaped message, gathered in a file, to the end of the
     * mailbox. The file is held only for this copy.
     *
     * @return the new message's UID
     */
    private long commit(FileChannel staged, Set<Flag> flags,
            OffsetDateTime date) throws IOException {
        long uid;
        String uniqueId;
        enter(true);
        try {
            if (fileChanged()) {
                rescan();
            }
            long size = channel.size();
            boolean written = false;
            try {
                channel.position(size);
                // A message must start at the beginning of a line: complete
                // the last line of a file that does not end with one
                if (size > 0 && !endsWithLineFeed(size)) {
                    channel.position(size);
                    channel.write(ByteBuffer.wrap(new byte[]{CR, LF}));
                }
                long length = staged.size();
                for (long done = 0; done < length; ) {
                    done += staged.transferTo(done, length - done, channel);
                }
                written = true;
            } finally {
                if (!written) {
                    channel.truncate(size);
                }
                gate.generation++;
            }
            rescan();
            // the date as given, which the From_ line holds only to a second in UTC
            long added = onDiskUids[onDiskUids.length - 1];
            uidList.setInternalDate(added, date);
            uidList.save();
            onDisk.set(onDisk.size() - 1, dated(onDisk.get(onDisk.size() - 1), date));
            takeArrivals();
            uid = uids[uids.length - 1];
            if (flags != null) {
                uidList.setFlags(uid, flags);
                uidList.save();
                viewFlags.put(Long.valueOf(uid), uidList.getFlags(uid));
            }
            uniqueId = messages.get(messages.size() - 1).getUniqueId();
        } finally {
            leave();
        }
        if (searchIndex != null && !indexStale) {
            addMessageToSearchIndex(messages.get(messages.size() - 1), uid, flags, date);
        } else if (searchIndex != null) {
            ensureSearchIndex();
        }
        publish(MailboxChange.Type.MESSAGE_ADDED, uniqueId, uid, flags);
        return uid;
    }

    /** Rebuilds the search index if the view has moved on from it. */
    private void ensureSearchIndex() {
        if (indexStale) {
            rebuildSearchIndex();
            indexStale = false;
        }
    }

    // ========================================================================
    // Private Implementation
    // ========================================================================

    /**
     * Indexes all messages in the mbox file.
     * Accepts both LF and CRLF line endings - LF is used as the definitive
     * line terminator, which works for both formats.
     */
    private void indexMessages() throws IOException {
        messages.clear();
        uids = new long[0];
        
        long fileSize = channel.size();
        if (fileSize == 0) {
            assignUids();
            return;
        }
        
        // First pass: scan entire file to find all "From " boundaries
        // LF marks end of line (works for both LF and CRLF line endings)
        // We collect just the offsets here, then add messages after
        List<Long> fromOffsets = new ArrayList<>();
        
        channel.position(0);
        ByteBuffer buffer = ByteBuffer.allocate(8192);
        long filePos = 0;
        boolean atLineStart = true;
        int matchPos = 0;
        
        while (channel.read(buffer) > 0) {
            buffer.flip();
            
            while (buffer.hasRemaining()) {
                byte b = buffer.get();
                long currentPos = filePos++;
                
                if (atLineStart) {
                    if (matchPos < FROM_PREFIX.length && b == FROM_PREFIX[matchPos]) {
                        matchPos++;
                        if (matchPos == FROM_PREFIX.length) {
                            // Found "From " at line start - this is a message boundary
                            long messageStart = currentPos - FROM_PREFIX.length + 1;
                            fromOffsets.add(messageStart);
                            matchPos = 0;
                            atLineStart = false;
                        }
                    } else {
                        matchPos = 0;
                        atLineStart = false;
                    }
                }
                
                if (b == LF) {
                    atLineStart = true;
                    matchPos = 0;
                }
            }
            
            buffer.clear();
        }
        
        // Second pass: add messages based on found boundaries
        for (int i = 0; i < fromOffsets.size(); i++) {
            long start = fromOffsets.get(i);
            long end = (i + 1 < fromOffsets.size()) ? fromOffsets.get(i + 1) : fileSize;
            addMessage(start, end);
        }
        assignUids();
        
        if (LOGGER.isLoggable(Level.FINE)) {
            LOGGER.fine(MessageFormat.format(
                    L10N.getString("fine.indexed_mbox_messages"), messages.size(), mboxFile));
        }
    }

    /**
     * Adds a message to the index.
     */
    private void assignUids() {
        List<String> content = new ArrayList<String>(messages.size());
        for (MboxMessageDescriptor msg : messages) {
            content.add(msg.getUniqueId());
        }
        uids = uidList.assign(content);
        for (int i = 0; i < uids.length; i++) {
            MboxMessageDescriptor msg = messages.get(i);
            OffsetDateTime date = uidList.getInternalDate(uids[i]);
            if (date == null) {
                date = fromLineDate(msg);
                if (date != null) {
                    uidList.setInternalDate(uids[i], date);
                }
            }
            messages.set(i, dated(msg, date));
        }
        try {
            uidList.save();
        } catch (IOException e) {
            LOGGER.log(Level.WARNING, L10N.getString("warn.failed_save_uid_list"), e);
        }
    }

    private void addMessage(long start, long end) throws IOException {
        // Validate range
        if (start >= end) {
            return; // Invalid range, skip this message
        }
        
        // Skip the From_ line to find where the actual RFC822 message starts
        channel.position(start);
        ByteBuffer lineBuffer = ByteBuffer.allocate(1024);
        int bytesRead = channel.read(lineBuffer);
        if (bytesRead <= 0) {
            return; // Nothing to read
        }
        lineBuffer.flip();
        
        long rfc822Start = start;
        while (lineBuffer.hasRemaining()) {
            byte b = lineBuffer.get();
            rfc822Start++;
            if (b == LF) {
                break;
            }
        }
        
        // Trim trailing whitespace from end
        long rfc822End = end;
        if (rfc822End > rfc822Start) {
            channel.position(rfc822End - 1);
            ByteBuffer endBuf = ByteBuffer.allocate(1);
            if (channel.read(endBuf) > 0) {
                endBuf.flip();
                if (endBuf.hasRemaining() && endBuf.get() == LF) {
                    rfc822End--;
                    if (rfc822End > rfc822Start) {
                        channel.position(rfc822End - 1);
                        endBuf.clear();
                        if (channel.read(endBuf) > 0) {
                            endBuf.flip();
                            if (endBuf.hasRemaining() && endBuf.get() == CR) {
                                rfc822End--;
                            }
                        }
                    }
                }
            }
        }
        
        // Final validation - ensure we have actual content
        if (rfc822End <= rfc822Start) {
            return; // Empty message, skip
        }
        
        int msgNum = messages.size() + 1;

        // Stable UID at index time (mailbox open runs on StorageExecutor) so
        // UIDL / IDLE / NOOP never hash the full message on the SelectorLoop.
        String uniqueId = computeContentUniqueId(rfc822Start, rfc822End, start);

        messages.add(new MboxMessageDescriptor(msgNum, rfc822Start, rfc822End, uniqueId,
                start, end, null));
    }

    /**
     * SHA-256 of the raw RFC822 bytes between {@code start} and {@code end}, or
     * {@code String.valueOf(fallback)} if the digest is unavailable.
     */
    private String computeContentUniqueId(long start, long end, long fallback)
            throws IOException {
        MessageDigest md;
        try {
            md = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            return String.valueOf(fallback);
        }
        // a chunk at a time, not the whole message
        ByteBuffer buf = ByteBuffer.allocate(MboxContentChannel.CHUNK);
        long at = start;
        while (at < end) {
            buf.clear();
            buf.limit((int) Math.min(buf.capacity(), end - at));
            int n = channel.read(buf, at);
            if (n <= 0) {
                break;
            }
            md.update(buf.array(), 0, n);
            at += n;
        }
        return ByteArrays.toHexString(md.digest());
    }

    /**
     * Reads message content from the file.
     */
    private byte[] readMessageContent(long start, long end) throws IOException {
        int length = (int) (end - start);
        if (length <= 0) {
            return new byte[0];
        }
        
        byte[] content = new byte[length];
        channel.position(start);
        ByteBuffer buffer = ByteBuffer.wrap(content);
        
        int totalRead = 0;
        while (totalRead < length) {
            int read = channel.read(buffer);
            if (read < 0) {
                break;
            }
            totalRead += read;
        }
        
        return content;
    }

    /**
     * Expunges deleted messages by rewriting the mbox file.
     */
    /** Returns whether the last byte of the file (of the given size) is a line feed. */
    private boolean endsWithLineFeed(long fileSize) throws IOException {
        ByteBuffer last = ByteBuffer.allocate(1);
        channel.position(fileSize - 1);
        int n = channel.read(last);
        if (n <= 0) {
            return false;
        }
        return last.get(0) == LF;
    }

    /**
     * Rewrites the file without the given messages of this view, keeping the
     * marks of any marked for deletion but not among them.
     */
    private void remove(Set<Integer> numbers) throws IOException {        
        synchronized (MboxMailbox.class) {
            if (gate.remover != null && gate.remover != this) {
                throw new MailboxInUseException("Removal is reserved: " + name);
            }
        }
        List<String> removed = new ArrayList<String>(numbers.size());
        List<Long> removedUids = new ArrayList<Long>(numbers.size());
        enter(true);
        try {
            // rewrite the file as it is now, so that nothing delivered since
            // this view last looked is lost, nor any flag set since
            uidList.load();
            if (fileChanged()) {
                rescan();
            }
            Set<Long> going = new HashSet<Long>();
            for (int i = 0; i < messages.size(); i++) {
                if (numbers.contains(i + 1)) {
                    going.add(Long.valueOf(uids[i]));
                    removed.add(messages.get(i).getUniqueId());
                    removedUids.add(Long.valueOf(uids[i]));
                }
            }

            // Create temporary file
            Path tempFile = Files.createTempFile(mboxFile.getParent(), "mbox", ".tmp");

            try (FileChannel tempChannel = FileChannel.open(tempFile,
                    StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {

                // Copy the messages that are staying
                for (int i = 0; i < onDisk.size(); i++) {
                    if (!going.contains(Long.valueOf(onDiskUids[i]))) {
                        MboxMessageDescriptor msg = onDisk.get(i);

                        long at = msg.getFromOffset();
                        while (at < msg.getRegionEnd()) {
                            long moved = channel.transferTo(at, msg.getRegionEnd() - at,
                                    tempChannel);
                            if (moved <= 0) {
                                throw new IOException("Short read of mbox file: " + mboxFile);
                            }
                            at += moved;
                        }
                    }
                }
            }

            for (Long uid : removedUids) {
                uidList.remove(uid.longValue());
            }
            uidList.save();

            // The channel is bound to the file being replaced
            lock.release();
            channel.close();
            try {
                // Replace original file
                Files.move(tempFile, mboxFile, StandardCopyOption.REPLACE_EXISTING);
                gate.generation++;
            } finally {
                // Re-open on whatever file is now there
                openChannel();
                lockFile(true);
            }

            for (int i = messages.size() - 1; i >= 0; i--) {
                if (going.contains(Long.valueOf(uids[i]))) {
                    drop(i);
                }
            }
            rescan();
        } finally {
            leave();
        }

        // Rebuild search index after expunge
        rebuildSearchIndex();
        indexStale = false;

        for (int i = 0; i < removed.size(); i++) {
            publish(MailboxChange.Type.MESSAGE_EXPUNGED, removed.get(i),
                    removedUids.get(i).longValue(), null);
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
        sync();
        ensureSearchIndex();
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
        Set<Integer> candidateMessageNumbers = null;
        for (long uid : uids) {
            MessageIndexEntry entry = searchIndex.getEntryByUid(uid);
            Set<Flag> current = viewFlags.get(Long.valueOf(uid));
            if (entry != null && current != null && !current.equals(entry.getFlags())) {
                searchIndex.updateFlags(uid, current);
            }
        }
        BitSet candidateIndices = searchIndex.computeCandidateIndices(criteria);
        if (candidateIndices != null) {
            candidateMessageNumbers = new HashSet<>();
            for (int i = candidateIndices.nextSetBit(0); i >= 0;
                    i = candidateIndices.nextSetBit(i + 1)) {
                MessageIndexEntry candidateEntry = searchIndex.getEntry(i);
                if (candidateEntry != null) {
                    candidateMessageNumbers.add(candidateEntry.getMessageNumber());
                }
            }
        }

        // Check if criteria requires body/text parsing
        // For now, use index for all searches - TEXT/BODY will return empty
        // matches since body is not indexed. A more sophisticated approach
        // would detect TEXT/BODY criteria and fall back to parsing.
        List<Integer> results = new ArrayList<>();

        for (int i = 0; i < messages.size(); i++) {
            int msgNum = i + 1;

            // Skip deleted messages
            if (deletedMessages.contains(msgNum)) {
                continue;
            }
            if (candidateMessageNumbers != null && !candidateMessageNumbers.contains(msgNum)) {
                continue;
            }

            MboxMessageDescriptor msg = messages.get(i);
            long uid = getMessageUid(msgNum);
            
            // Try to use indexed context first
            MessageIndexEntry indexEntry = searchIndex.getEntryByUid(uid);
            MessageContext context;
            
            if (indexEntry != null) {
                final IndexedMessageContext indexed =
                        new IndexedMessageContext(indexEntry);
                final int ctxNumber = msgNum;
                final long ctxUid = uid;
                final long ctxSize = msg.getSize();
                context = new MessageContext() {
                    private MessageContext parsedContext;

                    /**
                     * The index holds neither the body nor every header, so
                     * those searches parse the message on demand.
                     */
                    private MessageContext parsed() {
                        if (parsedContext == null) {
                            parsedContext = new ParsedMessageContext(
                                    MboxMailbox.this, ctxNumber, ctxUid,
                                    ctxSize, indexed.getFlags(),
                                    msg.recordedDate());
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
                    public String getHeader(String name) throws IOException {
                        if (IndexedMessageContext.isIndexedHeader(name)) {
                            return indexed.getHeader(name);
                        }
                        return parsed().getHeader(name);
                    }
                    @Override
                    public List<String> getHeaders(String name) throws IOException {
                        if (IndexedMessageContext.isIndexedHeader(name)) {
                            return indexed.getHeaders(name);
                        }
                        return parsed().getHeaders(name);
                    }
                    @Override
                    public OffsetDateTime getSentDate() throws IOException {
                        return indexed.getSentDate();
                    }
                    @Override
                    public String getEmailId() {
                        return indexed.getEmailId();
                    }
                    @Override
                    public CharSequence getHeadersText() throws IOException {
                        return parsed().getHeadersText();
                    }
                    @Override
                    public CharSequence getBodyText() throws IOException {
                        return parsed().getBodyText();
                    }
                };
            } else {
                // Fall back to parsing if not in index
                context = new ParsedMessageContext(
                    this,
                    msgNum,
                    uid,
                    msg.getSize(),
                    getFlags(msgNum),
                    msg.recordedDate()
                );
            }
            
            if (criteria.matches(context)) {
                results.add(msgNum);
            }
        }
        
        return results;
    }

    /**
     * Gets the path to the search index file.
     */
    private Path getSearchIndexPath() {
        String indexName = mboxFile.getFileName().toString() + ".gidx";
        return mboxFile.resolveSibling(indexName);
    }

    @Override
    public String getMailboxId() {
        return mailboxId;
    }

    /**
     * Gets the path to this mailbox's MAILBOXID sidecar file. Mirrors
     * {@link #getSearchIndexPath()}'s {@code <mboxfile>.gidx} naming,
     * since mbox mailboxes are single files that may share a directory
     * with sibling mailboxes rather than each having their own.
     */
    private Path getMailboxIdPath() {
        return mailboxIdPathFor(mboxFile);
    }

    /** Where the MAILBOXID for an mbox file is kept. */
    static Path mailboxIdPathFor(Path file) {
        return file.resolveSibling(file.getFileName() + ".mailboxid");
    }

    /**
     * Loads this mailbox's MAILBOXID, generating and persisting a new one
     * if none exists yet.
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
     * Loads the search index from disk, or builds it if not present/corrupt.
     *
     * <p>The cheap incremental path (an existing, valid index that just
     * needs {@link #indexNewMessages()} to catch up a handful of new
     * messages) stays inline - it is already fast (issue #124). A full
     * {@link #rebuildSearchIndex()} - parsing every message from scratch -
     * is routed through the shared {@link MailboxIndexer} instead of
     * running inline, so it is prioritized against other mailboxes'
     * indexing work rather than unconditionally blocking whichever client
     * happened to trigger this open (issue #163). This call still blocks
     * until the rebuild completes either way: a SELECT/APPEND/SEARCH must
     * never proceed against a stale or partial index.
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
                lastModified = Files.getLastModifiedTime(mboxFile).toMillis();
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
        
        // For mbox, UID validity is based on file identity
        // Check that entry count is reasonable
        int indexedCount = searchIndex.getEntryCount();
        int messageCount = messages.size();
        
        // Index should not have more entries than messages
        if (indexedCount > messageCount
                || searchIndex.getUidValidity() != uidList.getUidValidity()) {
            return false;
        }
        // Each entry must still be where its UID now is
        for (int i = 0; i < indexedCount; i++) {
            MessageIndexEntry entry = searchIndex.getEntry(i);
            int number = entry.getMessageNumber();
            if (number < 1 || number > messageCount || uids[number - 1] != entry.getUid()) {
                return false;
            }
        }
        return true;
    }

    /**
     * Indexes any new messages not yet in the search index.
     *
     * <p>UID equals message number for mbox, and {@link MessageIndex#addEntry}
     * already keeps {@code uidNext} advanced to one past the highest indexed
     * UID, so it tells us exactly where the already-indexed prefix ends.
     * That means we can jump straight to the new tail instead of walking
     * every message in the mailbox with a per-message lookup on every open
     * — the common case being that nothing changed since the index was
     * last saved and there are zero new messages, but the full scan cost
     * previously scaled with total mailbox size regardless (issue #124).
     */
    private void indexNewMessages() {
        if (searchIndex == null) {
            return;
        }

        int firstNewIndex = java.util.Arrays.binarySearch(uids, searchIndex.getUidNext());
        if (firstNewIndex < 0) {
            firstNewIndex = -firstNewIndex - 1;
        }
        for (int i = firstNewIndex; i < messages.size(); i++) {
            MboxMessageDescriptor msg = messages.get(i);
            long uid = uids[i];

            try {
                addMessageToSearchIndex(msg, uid, EnumSet.noneOf(Flag.class), null);
            } catch (IOException e) {
                logIndexMessageFailure(i + 1, e);
            }
        }
    }

    /**
     * Rebuilds the search index from scratch.
     */
    private void rebuildSearchIndex() {
        Path indexPath = getSearchIndexPath();
        
        long uidValidity = uidList.getUidValidity();
        long uidNext = uidList.getUidNext();
        
        searchIndex = new MessageIndex(indexPath, uidValidity, uidNext);
        
        // Index all messages
        for (int i = 0; i < messages.size(); i++) {
            MboxMessageDescriptor msg = messages.get(i);
            long uid = uids[i];
            
            try {
                addMessageToSearchIndex(msg, uid, EnumSet.noneOf(Flag.class), null);
            } catch (IOException e) {
                logIndexMessageFailure(i + 1, e);
            }
        }

        LOGGER.info(MessageFormat.format(
                L10N.getString("info.search_index_built"), searchIndex.getEntryCount(), name));
    }

    private void logIndexMessageFailure(int messageNumber, IOException e) {
        String msg = MessageFormat.format(
                L10N.getString("warn.index_message_failed"), messageNumber);
        if (JulWarnings.isBenignTransportFailure(e)) {
            if (LOGGER.isLoggable(Level.FINE)) {
                LOGGER.log(Level.FINE, msg, e);
            }
        } else {
            LOGGER.log(Level.WARNING, msg, e);
        }
    }

    private static MboxMessageDescriptor dated(MboxMessageDescriptor msg, OffsetDateTime date) {
        return new MboxMessageDescriptor(msg.getMessageNumber(), msg.getStartOffset(),
                msg.getEndOffset(), msg.getUniqueId(), msg.getFromOffset(), msg.getRegionEnd(),
                date);
    }

    /**
     * Returns the date of the "From " line that precedes a message, which is
     * the mbox's record of when it was delivered, or null if the line has no
     * parseable date.
     */
    private OffsetDateTime fromLineDate(MboxMessageDescriptor msg) {
        try {
            long lineEnd = msg.getStartOffset() - 1;
            if (lineEnd <= 0) {
                return null;
            }
            int span = (int) Math.min(lineEnd, 1024L);
            long from = lineEnd - span;
            byte[] buf = readMessageContent(from, lineEnd);
            int lineStart = 0;
            for (int i = buf.length - 2; i >= 0; i--) {
                if (buf[i] == LF) {
                    lineStart = i + 1;
                    break;
                }
            }
            String line = new String(buf, lineStart, buf.length - lineStart,
                    StandardCharsets.ISO_8859_1).trim();
            if (!line.startsWith("From ")) {
                return null;
            }
            int sender = line.indexOf(' ', 5);
            if (sender < 0) {
                return null;
            }
            String stamp = line.substring(sender + 1).trim();
            LocalDateTime parsed = LocalDateTime.parse(stamp, MBOX_DATE_FORMAT);
            return parsed.atOffset(ZoneOffset.UTC);
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    /**
     * Adds a single message to the search index.
     */
    private void addMessageToSearchIndex(MboxMessageDescriptor msg, long uid,
            Set<Flag> flags, OffsetDateTime internalDate) throws IOException {
        if (searchIndex == null) {
            return;
        }
        
        // Location is the offset range in the mbox file
        String location = msg.getStartOffset() + ":" + msg.getEndOffset();
        
        // Get internal date millis: as given, else the date of the
        // message's "From " line, else 0 (the index builder then falls back
        // to the Date header)
        long internalDateMillis = 0;
        OffsetDateTime effectiveDate = internalDate;
        if (effectiveDate == null) {
            effectiveDate = msg.recordedDate();
        }
        if (effectiveDate != null) {
            internalDateMillis = effectiveDate.toInstant().toEpochMilli();
        }
        
        // Build index entry by parsing message headers, computing the
        // RFC 8474 EMAILID (content hash) in the same pass. getMessageContent
        // already returns From_-unescaped canonical bytes, so this hashes
        // the same content an APPEND-time hash would have seen.
        try (ReadableByteChannel channel = getMessageContent(msg.getMessageNumber())) {
            MessageIndexEntry entry = indexBuilder.buildEntry(
                uid,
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
    private static MessageDigest newEmailIdDigest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            LOGGER.log(Level.WARNING,
                    L10N.getString("warn.emailid_digest_unavailable"), e);
            return null;
        }
    }

    /**
     * Gets the UID for a message number.
     * For mbox, UID is simply the message number.
     */
    private long getMessageUid(int messageNumber) {
        return uids[messageNumber - 1];
    }

}
