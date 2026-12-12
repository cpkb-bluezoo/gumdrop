/*
 * MaildirMailboxStore.java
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
import org.bluezoo.gumdrop.mailbox.MailboxListener;
import org.bluezoo.gumdrop.mailbox.AsyncMessageWriter;
import org.bluezoo.gumdrop.mailbox.Mailbox;
import org.bluezoo.gumdrop.mailbox.MailboxAttribute;
import org.bluezoo.gumdrop.mailbox.MailboxNameCodec;
import org.bluezoo.gumdrop.mailbox.MailboxPattern;
import org.bluezoo.gumdrop.mailbox.MailboxRuntime;
import org.bluezoo.gumdrop.mailbox.Flag;
import org.bluezoo.gumdrop.mailbox.MailboxStore;
import org.bluezoo.gumdrop.mailbox.MessageDescriptor;
import org.bluezoo.gumdrop.mailbox.index.MailboxIndexKey;
import org.bluezoo.gumdrop.mailbox.index.MailboxIndexer;
import org.bluezoo.gumdrop.mailbox.index.MailboxWatcher;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.CompletionHandler;
import java.nio.channels.ReadableByteChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.text.MessageFormat;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.ResourceBundle;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.logging.Level;
import java.util.logging.Logger;
import org.bluezoo.gumdrop.mailbox.MailboxInUseException;

/**
 * Mail store implementation using Maildir++ format.
 * 
 * <p>This implementation provides multi-folder mailbox support for IMAP
 * using the Maildir++ format. Each mailbox is a directory containing
 * {@code cur/}, {@code new/}, and {@code tmp/} subdirectories.
 * 
 * <p>Directory structure (Maildir++):
 * <pre>
 * root/
 *   username/
 *     cur/               (INBOX messages)
 *     new/               (INBOX new messages)
 *     tmp/               (INBOX temp files)
 *     .Sent/
 *       cur/ new/ tmp/   (Sent folder)
 *     .Drafts/
 *       cur/ new/ tmp/   (Drafts folder)
 *     .folder.subfolder/
 *       cur/ new/ tmp/   (nested folder)
 *     .subscriptions     (subscribed mailboxes)
 * </pre>
 * 
 * <p>The hierarchy delimiter is "/" but folder directories use "." prefix
 * and "." as separator (Maildir++ convention). Because "." separates levels,
 * a dot that is part of a mailbox name is encoded as {@code =2E}: the
 * mailbox {@code a.b} is the directory {@code .a=2Eb}, and {@code a/b} is
 * {@code .a.b}.
 * 
 * <p><b>Security:</b> All paths are sandboxed to prevent directory traversal
 * attacks. Paths containing ".." or absolute references are rejected.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 * @see MaildirMailbox
 * @see <a href="https://en.wikipedia.org/wiki/Maildir">Maildir on Wikipedia</a>
 */
public class MaildirMailboxStore implements MailboxStore {

    private static final Logger LOGGER = Logger.getLogger(MaildirMailboxStore.class.getName());

    /** Chunk size used when copying message content between mailboxes. */
    private static final int COPY_BUFFER_SIZE = 65536;
    private static final ResourceBundle L10N =
            ResourceBundle.getBundle("org.bluezoo.gumdrop.mailbox.L10N");

    /** The hierarchy delimiter for mailbox names (IMAP visible) */
    private static final char HIERARCHY_DELIMITER = '/';
    
    /** The folder prefix for Maildir++ subfolders */
    private static final char MAILDIR_FOLDER_PREFIX = '.';
    
    /** File storing subscribed mailbox list */
    private static final String SUBSCRIPTIONS_FILE = ".subscriptions";
    
    /** The inbox mailbox name (case-insensitive matching) */
    private static final String INBOX = "INBOX";

    private final Path rootDirectory;
    
    private Path userDirectory;
    private String username;
    private Set<String> subscriptions;
    private boolean open;

    private MailboxChangeHub changes = new MailboxChangeHub();
    /** The listeners added through this store, removed when it closes. */
    private final List<MailboxListener> listening = new ArrayList<MailboxListener>();

    MaildirMailboxStore(Path rootDirectory, MailboxChangeHub changes) {
        this(rootDirectory);
        this.changes = changes;
    }

    /**
     * Creates a new Maildir mail store.
     * 
     * @param rootDirectory the root directory for all user mailboxes
     */
    public MaildirMailboxStore(Path rootDirectory) {
        if (rootDirectory == null) {
            throw new IllegalArgumentException("Root directory cannot be null");
        }
        this.rootDirectory = rootDirectory;
        this.open = false;
    }

    /**
     * Returns the on-disk home directory for the currently open user.
     *
     * @return user directory path, or null if the store is not open
     */
    public Path getUserDirectory() {
        return open ? userDirectory : null;
    }

    @Override
    public void open(String username) throws IOException {
        if (username == null || username.isEmpty()) {
            throw new IllegalArgumentException("Username cannot be null or empty");
        }
        
        // Validate username - no path separators or special characters
        if (username.contains("/") || username.contains("\\") || 
            username.contains("..") || username.startsWith(".")) {
            throw new IOException("Invalid username: " + username);
        }

        this.username = username;
        this.userDirectory = rootDirectory.resolve(username);

        // Create user directory and INBOX structure if needed
        Path inboxCur = userDirectory.resolve("cur");
        Path inboxNew = userDirectory.resolve("new");
        Path inboxTmp = userDirectory.resolve("tmp");
        
        Files.createDirectories(inboxCur);
        Files.createDirectories(inboxNew);
        Files.createDirectories(inboxTmp);

        // Load subscriptions
        loadSubscriptions();

        this.open = true;

        // Eagerly warm search indexes for this user's mailboxes in the
        // background rather than only rebuilding lazily on first SELECT
        // (issue #163). Submitted unconditionally for every mailbox: a
        // mailbox whose index is already current is cheap to confirm
        // (loadOrBuildSearchIndex()'s fast incremental path), so no
        // separate staleness pre-check is needed here.
        enqueueEagerIndexWarming();

        if (LOGGER.isLoggable(Level.FINE)) {
            LOGGER.fine(MessageFormat.format(
                    L10N.getString("fine.opened_maildir_store"), username));
        }
    }

    private void enqueueEagerIndexWarming() {
        MailboxIndexer indexer = MailboxRuntime.getIndexer();
        if (indexer == null) {
            return;
        }
        List<String> names;
        try {
            names = listMailboxes("", "*");
        } catch (IOException e) {
            LOGGER.log(Level.FINE,
                    L10N.getString("fine.could_not_enumerate_mailboxes_eager_warm"), e);
            return;
        }
        MailboxWatcher watcher = MailboxRuntime.getWatcher();
        for (String mailboxName : names) {
            try {
                final Path maildirPath = resolveMailboxPath(mailboxName);
                final Path indexPath = maildirPath.resolve(".gidx");
                final boolean isInbox = INBOX.equalsIgnoreCase(mailboxName);
                final String mbName = mailboxName;
                final MailboxIndexer.IndexWork work = new MailboxIndexer.IndexWork() {
                    @Override
                    public void run() throws Exception {
                        Mailbox mb = openMailbox(mbName, false);
                        mb.close(false);
                    }
                };
                long lastModified;
                try {
                    lastModified = Files.getLastModifiedTime(maildirPath).toMillis();
                } catch (IOException e) {
                    lastModified = 0L;
                }
                indexer.submitBackground(new MailboxIndexKey(indexPath), isInbox, lastModified, work);

                // Persistent watch on cur/ and new/ so mail delivered by
                // another process still triggers a background catch-up
                // index job even without a live session (issue #163).
                if (watcher != null) {
                    MailboxWatcher.ChangeListener onChange = new MailboxWatcher.ChangeListener() {
                        @Override
                        public void onChange(String changed) {
                            long lm;
                            try {
                                lm = Files.getLastModifiedTime(maildirPath).toMillis();
                            } catch (IOException e) {
                                lm = System.currentTimeMillis();
                            }
                            indexer.submitBackground(new MailboxIndexKey(indexPath), isInbox, lm, work);
                        }
                    };
                    watcher.register(maildirPath.resolve("cur"), null, onChange);
                    watcher.register(maildirPath.resolve("new"), null, onChange);
                }
            } catch (Exception e) {
                LOGGER.log(Level.FINE, MessageFormat.format(
                        L10N.getString("fine.skipping_eager_index_warm"), mailboxName), e);
            }
        }
    }

    @Override
    public void close() throws IOException {
        if (open) {
            saveSubscriptions();
            for (MailboxListener listener : new ArrayList<MailboxListener>(listening)) {
                removeListener(listener);
            }
            open = false;
            username = null;
            userDirectory = null;
            subscriptions = null;
        }
    }

    /**
     * Ensures the store is open.
     */
    private void ensureOpen() throws IOException {
        if (!open) {
            throw new IOException("Mail store is not open");
        }
    }

    @Override
    public char getHierarchyDelimiter() {
        return HIERARCHY_DELIMITER;
    }

    /**
     * Encodes one component of a mailbox name for use in a directory name.
     *
     * <p>{@link MailboxNameCodec} makes a name safe for a file system, but
     * leaves dots alone, and Maildir++ uses a dot to separate the levels of
     * the hierarchy. Left as they were, the mailboxes {@code a.b} and
     * {@code a/b} would both be the directory {@code .a.b}, and listing it
     * would report {@code a/b}. So a dot is encoded here in the same
     * {@code =XX} form the codec uses for other characters, and
     * {@link MailboxNameCodec#decode} reverses it. The mbox store, whose file
     * names can safely hold dots, does not do this.
     *
     * <p>Directories made before dots were encoded keep the meaning they
     * always had when listed: {@code .a.b} is {@code a/b}.
     */
    private static String encodeComponent(String component) {
        return MailboxNameCodec.encode(component).replace(".", "=2E");
    }

    /**
     * Converts an IMAP mailbox name to a Maildir++ directory name.
     * INBOX -> (root)
     * Sent -> .Sent
     * folder/subfolder -> .folder.subfolder
     * 
     * <p>Mailbox name components are encoded for filesystem safety using
     * {@link MailboxNameCodec} before being combined into the directory name.
     * A dot inside a component is encoded as well (see
     * {@link #encodeComponent}), so that {@code a.b} and {@code a/b} are
     * different mailboxes.
     */
    private String mailboxToDirectoryName(String mailboxName) {
        if (mailboxName.equalsIgnoreCase(INBOX)) {
            return ""; // INBOX is the root Maildir
        }
        
        // Parse hierarchy delimiter-separated components, encode each, then join with Maildir++ separator
        StringBuilder result = new StringBuilder();
        result.append(MAILDIR_FOLDER_PREFIX);
        
        int partStart = 0;
        int nameLen = mailboxName.length();
        boolean first = true;
        while (partStart <= nameLen) {
            int partEnd = mailboxName.indexOf(HIERARCHY_DELIMITER, partStart);
            if (partEnd < 0) {
                partEnd = nameLen;
            }
            String part = mailboxName.substring(partStart, partEnd);
            if (!first) {
                result.append(MAILDIR_FOLDER_PREFIX);
            }
            first = false;
            // Encode each component for filesystem safety
            result.append(encodeComponent(part));
            partStart = partEnd + 1;
        }
        
        return result.toString();
    }

    /**
     * Converts a Maildir++ directory name to an IMAP mailbox name.
     * (root) -> INBOX
     * .Sent -> Sent
     * .folder.subfolder -> folder/subfolder
     * 
     * <p>Directory name components are decoded from filesystem-safe encoding
     * using {@link MailboxNameCodec}.
     */
    private String directoryToMailboxName(String dirName) {
        if (dirName.isEmpty()) {
            return INBOX;
        }
        
        // Remove leading dot
        if (dirName.startsWith(".")) {
            dirName = dirName.substring(1);
        }
        
        // Parse dot-separated components, decode each, then join with hierarchy delimiter
        StringBuilder result = new StringBuilder();
        int partStart = 0;
        int nameLen = dirName.length();
        boolean first = true;
        while (partStart <= nameLen) {
            int partEnd = dirName.indexOf('.', partStart);
            if (partEnd < 0) {
                partEnd = nameLen;
            }
            String part = dirName.substring(partStart, partEnd);
            if (!first) {
                result.append(HIERARCHY_DELIMITER);
            }
            first = false;
            // Decode each component from filesystem encoding
            result.append(MailboxNameCodec.decode(part));
            partStart = partEnd + 1;
        }
        
        return result.toString();
    }

    /**
     * Resolves the path to a mailbox directory.
     */
    private Path resolveMailboxPath(String mailboxName) throws IOException {
        String dirName = mailboxToDirectoryName(mailboxName);
        Path mailboxPath;
        
        if (dirName.isEmpty()) {
            mailboxPath = userDirectory;
        } else {
            mailboxPath = userDirectory.resolve(dirName);
        }
        
        // Security check - ensure path is within user directory,
        // resolving symlinks to prevent mailbox escape via planted links.
        Path normalized = mailboxPath.normalize();
        if (!normalized.startsWith(userDirectory)) {
            throw new IOException("Invalid mailbox path: " + mailboxName);
        }
        Path canonicalUser = userDirectory.toRealPath();
        if (Files.exists(normalized)) {
            if (!normalized.toRealPath().startsWith(canonicalUser)) {
                throw new IOException("Invalid mailbox path: " + mailboxName);
            }
        } else {
            Path parent = normalized.getParent();
            if (parent != null && Files.exists(parent)
                    && !parent.toRealPath().startsWith(canonicalUser)) {
                throw new IOException("Invalid mailbox path: " + mailboxName);
            }
        }

        return normalized;
    }

    @Override
    public List<String> listMailboxes(String reference, String pattern) throws IOException {
        ensureOpen();

        MailboxPattern compiled = MailboxPattern.compile(reference + pattern, HIERARCHY_DELIMITER);
        List<String> result = new ArrayList<>();

        if (MaildirLayout.isMaildir(userDirectory) && compiled.matches(INBOX)) {
            result.add(INBOX);
        }
        List<Path> subfolders = MaildirLayout.listSubfolders(userDirectory);
        for (Path folder : subfolders) {
            String mailboxName = directoryToMailboxName(folder.getFileName().toString());
            if (compiled.matches(mailboxName)) {
                result.add(mailboxName);
            }
        }

        Collections.sort(result, String.CASE_INSENSITIVE_ORDER);
        return result;
    }

    // -- Subscriptions --

    private void loadSubscriptions() throws IOException {
        subscriptions = new HashSet<>();
        Path subscriptionsPath = userDirectory.resolve(SUBSCRIPTIONS_FILE);
        
        if (!Files.exists(subscriptionsPath)) {
            // Auto-subscribe to INBOX
            subscriptions.add(INBOX);
            return;
        }

        BufferedReader reader = Files.newBufferedReader(subscriptionsPath, StandardCharsets.UTF_8);
        try {
            String line;
            while ((line = reader.readLine()) != null) {
                line = line.trim();
                if (!line.isEmpty() && !line.startsWith("#")) {
                    subscriptions.add(line);
                }
            }
        } finally {
            reader.close();
        }
    }

    private void saveSubscriptions() throws IOException {
        if (subscriptions == null) {
            return;
        }
        
        Path subscriptionsPath = userDirectory.resolve(SUBSCRIPTIONS_FILE);
        Path tempPath = userDirectory.resolve(SUBSCRIPTIONS_FILE + ".tmp");

        BufferedWriter writer = Files.newBufferedWriter(tempPath, StandardCharsets.UTF_8,
            StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
        try {
            List<String> sorted = new ArrayList<>(subscriptions);
            Collections.sort(sorted, String.CASE_INSENSITIVE_ORDER);
            for (String mailbox : sorted) {
                writer.write(mailbox);
                writer.newLine();
            }
        } finally {
            writer.close();
        }
        Files.move(tempPath, subscriptionsPath, StandardCopyOption.REPLACE_EXISTING);
    }

    @Override
    public List<String> listSubscribed(String reference, String pattern) throws IOException {
        ensureOpen();
        
        MailboxPattern compiled = MailboxPattern.compile(reference + pattern, HIERARCHY_DELIMITER);
        List<String> result = new ArrayList<>();
        
        for (String mailbox : subscriptions) {
            if (compiled.matches(mailbox)) {
                result.add(mailbox);
            }
        }
        
        Collections.sort(result, String.CASE_INSENSITIVE_ORDER);
        return result;
    }

    @Override
    public void addListener(MailboxListener listener) throws IOException {
        ensureOpen();
        changes.add(userDirectory, listener);
        listening.add(listener);
    }

    @Override
    public void removeListener(MailboxListener listener) {
        if (listening.remove(listener)) {
            changes.remove(userDirectory, listener);
        }
    }

    private void publish(MailboxChange.Type type, String mailboxName) {
        changes.publish(userDirectory, MailboxChange.mailbox(type, mailboxName));
    }

    @Override
    public void subscribe(String mailboxName) throws IOException {
        ensureOpen();
        String normalized = normalizeMailboxName(mailboxName);
        subscriptions.add(normalized);
        saveSubscriptions();
        publish(MailboxChange.Type.SUBSCRIBED, normalized);
    }

    @Override
    public void unsubscribe(String mailboxName) throws IOException {
        ensureOpen();
        String normalized = normalizeMailboxName(mailboxName);
        subscriptions.remove(normalized);
        saveSubscriptions();
        publish(MailboxChange.Type.UNSUBSCRIBED, normalized);
    }

    /**
     * Normalizes a mailbox name (INBOX is case-insensitive).
     */
    private String normalizeMailboxName(String name) {
        if (name.equalsIgnoreCase(INBOX)) {
            return INBOX;
        }
        return name;
    }

    @Override
    public Mailbox openMailbox(String mailboxName, boolean readOnly) throws IOException {
        ensureOpen();
        
        String normalized = normalizeMailboxName(mailboxName);
        Path mailboxPath = resolveMailboxPath(normalized);
        
        if (!MaildirLayout.isMaildir(mailboxPath)) {
            throw new IOException("Mailbox does not exist: " + mailboxName);
        }
        
        MaildirMailbox mailbox = new MaildirMailbox(mailboxPath, normalized, readOnly);
        mailbox.publishTo(changes, userDirectory);
        return mailbox;
    }

    /**
     * Copies messages between mailboxes by appending each source message to
     * the destination. When the destination is the source mailbox itself the
     * already-open instance is used, so its UID list stays authoritative.
     */
    @Override
    public Map<Integer, Long> copyMessages(Mailbox source,
            List<Integer> messageNumbers, String destinationMailbox)
            throws IOException {
        boolean sameMailbox = normalizeMailboxName(destinationMailbox)
                .equals(normalizeMailboxName(source.getName()));
        Mailbox destination = sameMailbox
                ? source : openMailbox(destinationMailbox, false);
        try {
            Map<Integer, Long> uids = new LinkedHashMap<Integer, Long>();
            for (int i = 0; i < messageNumbers.size(); i++) {
                Integer number = messageNumbers.get(i);
                long uid = copyMessage(source, number.intValue(),
                        destination);
                uids.put(number, Long.valueOf(uid));
            }
            return uids;
        } finally {
            if (!sameMailbox) {
                destination.close(false);
            }
        }
    }

    /**
     * Moves messages: a copy followed by removal of exactly the moved
     * source messages. If the copy fails the source is left untouched.
     */
    @Override
    public Map<Integer, Long> moveMessages(Mailbox source,
            List<Integer> messageNumbers, String destinationMailbox)
            throws IOException {
        // ask before copying, so a refused removal leaves no duplicate
        if (source instanceof MaildirMailbox) {
            ((MaildirMailbox) source).checkRemovable();
        }
        Map<Integer, Long> uids = copyMessages(source, messageNumbers,
                destinationMailbox);
        source.expungeMessages(messageNumbers);
        return uids;
    }

    private long copyMessage(Mailbox source, int messageNumber,
            Mailbox destination) throws IOException {
        Set<Flag> flags = EnumSet.noneOf(Flag.class);
        flags.addAll(source.getFlags(messageNumber));
        flags.remove(Flag.RECENT);
        OffsetDateTime date = null;
        MessageDescriptor descriptor = source.getMessage(messageNumber);
        if (descriptor instanceof MaildirMessageDescriptor) {
            date = ((MaildirMessageDescriptor) descriptor).getInternalDate();
        }

        AsyncMessageWriter writer = destination.openAsyncAppend(flags, date);
        ReadableByteChannel in = null;
        try {
            in = source.openAsyncContent(messageNumber).asChannel();
            ByteBuffer buf = ByteBuffer.allocate(COPY_BUFFER_SIZE);
            while (in.read(buf) >= 0) {
                buf.flip();
                while (buf.hasRemaining()) {
                    awaitWrite(writer, buf);
                }
                buf.clear();
            }
            return awaitFinish(writer);
        } catch (IOException | RuntimeException e) {
            writer.abort();
            throw e;
        } finally {
            if (in != null) {
                in.close();
            }
        }
    }

    /** Writes some of a buffer and waits for it; this runs on a storage thread. */
    private static void awaitWrite(AsyncMessageWriter writer, ByteBuffer buf)
            throws IOException {
        final CountDownLatch done = new CountDownLatch(1);
        final Throwable[] failure = new Throwable[1];
        writer.write(buf, new CompletionHandler<Integer, ByteBuffer>() {
            @Override
            public void completed(Integer result, ByteBuffer attachment) {
                done.countDown();
            }

            @Override
            public void failed(Throwable t, ByteBuffer attachment) {
                failure[0] = t;
                done.countDown();
            }
        });
        await(done);
        rethrow(failure[0]);
    }

    /** Completes a message and waits for its UID. */
    private static long awaitFinish(AsyncMessageWriter writer) throws IOException {
        final CountDownLatch done = new CountDownLatch(1);
        final Throwable[] failure = new Throwable[1];
        final long[] uid = new long[1];
        writer.finish(new CompletionHandler<Long, Void>() {
            @Override
            public void completed(Long result, Void attachment) {
                uid[0] = result.longValue();
                done.countDown();
            }

            @Override
            public void failed(Throwable t, Void attachment) {
                failure[0] = t;
                done.countDown();
            }
        });
        await(done);
        rethrow(failure[0]);
        return uid[0];
    }

    private static void await(CountDownLatch done) throws IOException {
        try {
            done.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("interrupted copying a message");
        }
    }

    private static void rethrow(Throwable failure) throws IOException {
        if (failure == null) {
            return;
        }
        if (failure instanceof IOException) {
            throw (IOException) failure;
        }
        throw new IOException(failure);
    }

    @Override
    public void createMailbox(String mailboxName) throws IOException {
        ensureOpen();
        
        String normalized = normalizeMailboxName(mailboxName);
        if (normalized.equals(INBOX)) {
            throw new IOException("Cannot create INBOX");
        }
        
        Path mailboxPath = resolveMailboxPath(normalized);
        
        if (Files.exists(mailboxPath)) {
            throw new IOException("Mailbox already exists: " + mailboxName);
        }
        
        // Create Maildir structure
        Files.createDirectories(mailboxPath.resolve("cur"));
        Files.createDirectories(mailboxPath.resolve("new"));
        Files.createDirectories(mailboxPath.resolve("tmp"));
        publish(MailboxChange.Type.MAILBOX_CREATED, normalized);
        
        if (LOGGER.isLoggable(Level.FINE)) {
            LOGGER.fine(MessageFormat.format(
                    L10N.getString("info.mailbox_created"), mailboxName));
        }
    }

    @Override
    public void deleteMailbox(String mailboxName) throws IOException {
        ensureOpen();
        
        String normalized = normalizeMailboxName(mailboxName);
        if (normalized.equals(INBOX)) {
            throw new IOException("Cannot delete INBOX");
        }
        
        Path mailboxPath = resolveMailboxPath(normalized);
        if (MaildirMailbox.isRemovalReserved(mailboxPath)) {
            throw new MailboxInUseException("Removal is reserved: " + mailboxName);
        }
        
        // Only a real Maildir may be deleted: anything else under the user
        // directory is not ours to remove.
        if (!MaildirLayout.isMaildir(mailboxPath)) {
            throw new IOException("Mailbox does not exist: " + mailboxName);
        }
        
        // Check if mailbox is empty
        if (MaildirLayout.hasMessages(mailboxPath)) {
            throw new IOException("Mailbox is not empty: " + mailboxName);
        }

        // Delete Maildir structure
        MaildirLayout.deleteTree(mailboxPath);

        // Remove from subscriptions
        subscriptions.remove(normalized);
        saveSubscriptions();
        publish(MailboxChange.Type.MAILBOX_DELETED, normalized);
        
        if (LOGGER.isLoggable(Level.FINE)) {
            LOGGER.fine(MessageFormat.format(
                    L10N.getString("info.mailbox_deleted"), mailboxName));
        }
    }

    @Override
    public void renameMailbox(String oldName, String newName) throws IOException {
        ensureOpen();
        
        String normalizedOld = normalizeMailboxName(oldName);
        String normalizedNew = normalizeMailboxName(newName);
        
        if (normalizedOld.equals(INBOX)) {
            throw new IOException("Cannot rename INBOX");
        }
        if (normalizedNew.equals(INBOX)) {
            throw new IOException("Cannot rename to INBOX");
        }
        
        Path oldPath = resolveMailboxPath(normalizedOld);
        if (MaildirMailbox.isRemovalReserved(oldPath)) {
            throw new MailboxInUseException("Removal is reserved: " + oldName);
        }
        resolveMailboxPath(normalizedNew);
        
        if (!Files.exists(oldPath)) {
            throw new IOException("Mailbox does not exist: " + oldName);
        }

        // RFC 3501 section 6.3.5: the inferior names must be renamed too
        // (foo/bar becomes zap/bar when foo becomes zap). Work out every
        // move, and check that none of the targets is taken, before
        // touching anything.
        List<String[]> renames = new ArrayList<String[]>();
        renames.add(new String[] { normalizedOld, normalizedNew });
        String inferiorPrefix = normalizedOld + HIERARCHY_DELIMITER;
        for (String name : listMailboxes("", "*")) {
            if (name.startsWith(inferiorPrefix)) {
                renames.add(new String[] { name,
                        normalizedNew + name.substring(normalizedOld.length()) });
            }
        }
        List<Path[]> moves = new ArrayList<Path[]>();
        for (String[] rename : renames) {
            Path target = resolveMailboxPath(rename[1]);
            if (Files.exists(target)) {
                throw new IOException("Mailbox already exists: " + rename[1]);
            }
            moves.add(new Path[] { resolveMailboxPath(rename[0]), target });
        }

        // All or nothing: a move that fails undoes those already made.
        List<Path[]> done = new ArrayList<Path[]>();
        boolean complete = false;
        try {
            for (Path[] move : moves) {
                Files.move(move[0], move[1]);
                done.add(move);
            }
            complete = true;
        } finally {
            if (!complete) {
                undoMoves(done);
            }
        }
        // Update subscriptions
        for (String[] rename : renames) {
            if (subscriptions.remove(rename[0])) {
                subscriptions.add(rename[1]);
            }
        }
        saveSubscriptions();

        for (String[] rename : renames) {
            changes.publish(userDirectory, MailboxChange.renamed(rename[0], rename[1]));
        }
        
        if (LOGGER.isLoggable(Level.FINE)) {
            LOGGER.fine(MessageFormat.format(
                    L10N.getString("info.mailbox_renamed"), normalizedOld, normalizedNew));
        }
    }

    /**
     * Moves back, most recent first, the moves of a rename that failed part
     * way. A move that cannot be undone is logged and the rest carry on, so
     * as much as possible is restored.
     */
    private void undoMoves(List<Path[]> done) {
        for (int i = done.size() - 1; i >= 0; i--) {
            Path[] move = done.get(i);
            try {
                Files.move(move[1], move[0]);
            } catch (IOException e) {
                LOGGER.log(Level.WARNING, MessageFormat.format(
                        L10N.getString("warn.rename_rollback_failed"),
                        move[1], move[0]), e);
            }
        }
    }

    @Override
    public Set<MailboxAttribute> getMailboxAttributes(String mailboxName) throws IOException {
        ensureOpen();
        
        Set<MailboxAttribute> attributes = EnumSet.noneOf(MailboxAttribute.class);
        String normalized = normalizeMailboxName(mailboxName);
        Path mailboxPath = resolveMailboxPath(normalized);
        
        if (!MaildirLayout.isMaildir(mailboxPath)) {
            attributes.add(MailboxAttribute.NOSELECT);
            return attributes;
        }
        
        // Check for children (other .folder* directories)
        boolean hasChildren = false;
        String dirName = mailboxToDirectoryName(normalized);
        String prefix = dirName.isEmpty() ? "." : dirName + ".";
        
        for (Path folder : MaildirLayout.listSubfolders(userDirectory)) {
            if (folder.getFileName().toString().startsWith(prefix)) {
                hasChildren = true;
                break;
            }
        }

        if (hasChildren) {
            attributes.add(MailboxAttribute.HASCHILDREN);
        } else {
            attributes.add(MailboxAttribute.HASNOCHILDREN);
        }
        
        return attributes;
    }

}
