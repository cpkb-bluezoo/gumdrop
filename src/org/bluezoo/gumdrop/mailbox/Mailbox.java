/*
 * Mailbox.java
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

package org.bluezoo.gumdrop.mailbox;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.ReadableByteChannel;
import java.nio.file.Path;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.Set;

/**
 * Interface for accessing mailbox contents.
 * Implementations of this interface provide access to a single mailbox
 * (folder) from various backend storage systems.
 * 
 * <p>This interface is designed to be shared across multiple mail access
 * protocols including POP3 and IMAP.
 * 
 * <p>All implementations must be thread-safe as a single mailbox may
 * be accessed by multiple concurrent sessions.
 *
 * <p>This interface uses NIO {@link ReadableByteChannel} for message content
 * access, consistent with Gumdrop's NIO architecture.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public interface Mailbox {

    // ========================================================================
    // Lifecycle Methods
    // ========================================================================

    /**
     * Closes the mailbox and releases any locks.
     * This should commit any pending deletions.
     * 
     * @param expunge if true, permanently remove messages marked for deletion;
     *                if false, unmark all deletion marks
     * @throws IOException if the mailbox cannot be closed properly
     */
    void close(boolean expunge) throws IOException;

    /**
     * Reserves the right to remove messages from this mailbox, as RFC 1939
     * section 4 requires for a POP3 session. Until this view is closed, no
     * other view of the mailbox can expunge it, and nothing can delete it or
     * move its messages away. Delivery and reading are unaffected.
     *
     * @return false if another view holds the reservation
     * @throws IOException if the mailbox is not open
     */
    boolean reserveRemoval() throws IOException;

    /**
     * Brings this open mailbox's view up to date with a change made through
     * another one, as told to a {@link MailboxListener}, without looking for
     * anything else. A change already in the view, or one to another
     * mailbox, does nothing. Removing a message renumbers those after it, so
     * a protocol calls this only when it may tell its client.
     *
     * <p>May do blocking work: call it on a storage thread.
     *
     * @param change a change published by the same kind of store
     * @return whether the view changed
     * @throws IOException if the message cannot be read
     */
    boolean apply(MailboxChange change) throws IOException;

    /**
     * Returns the name of this mailbox.
     * For POP3, this is typically "INBOX".
     * 
     * @return the mailbox name
     */
    default String getName() {
        return "INBOX";
    }

    /**
     * Returns whether this mailbox is open in read-only mode.
     * 
     * @return true if read-only
     */
    default boolean isReadOnly() {
        return false;
    }

    // ========================================================================
    // Message Enumeration
    // ========================================================================

    /**
     * Returns the number of messages in the mailbox.
     * This does not include messages marked for deletion.
     * 
     * @return the number of accessible messages
     * @throws IOException if the count cannot be determined
     */
    int getMessageCount() throws IOException;

    /**
     * Returns the total size of all messages in octets.
     * This does not include messages marked for deletion.
     * 
     * @return the total size in octets
     * @throws IOException if the size cannot be determined
     */
    long getMailboxSize() throws IOException;

    /**
     * Returns an iterator over all message descriptors in the mailbox.
     * Messages are returned in order by message number (1-based).
     * Messages marked for deletion are not included.
     * 
     * <p>Using an iterator rather than a list allows implementations to
     * lazily load descriptors, reducing memory usage for large mailboxes.
     * Use {@link #getMessageCount()} to get the total count.
     * 
     * @return iterator over message descriptors
     * @throws IOException if the messages cannot be enumerated
     */
    Iterator<MessageDescriptor> getMessageList() throws IOException;

    /**
     * Returns the message descriptor for the specified message number.
     * 
     * @param messageNumber the message sequence number (1-based)
     * @return the message descriptor, or null if the message doesn't exist
     * @throws IOException if the descriptor cannot be retrieved
     */
    MessageDescriptor getMessage(int messageNumber) throws IOException;

    // ========================================================================
    // Async Message I/O
    // ========================================================================

    /**
     * Opens an asynchronous content reader for the given message. Message
     * content is read only through this reader, a chunk at a time, so that no
     * message is ever held whole in memory.
     *
     * <p>Every mailbox implements this, whatever it is stored on. One that
     * keeps its messages in files can use {@link AsyncFileChannels}, which
     * gives a file system without asynchronous channels one that works.
     *
     * @param messageNumber the message sequence number (1-based)
     * @return an async content reader; never null
     * @throws IOException if the reader cannot be opened
     * @see AsyncMessageContent
     */
    AsyncMessageContent openAsyncContent(int messageNumber)
            throws IOException;

    /**
     * Begins an asynchronous append operation. The returned writer
     * accepts successive {@link java.nio.ByteBuffer} chunks of message
     * data, then is finished to finalize the message. A message is added to
     * a mailbox only through this writer, a chunk at a time, so that no
     * message is ever held whole in memory.
     *
     * <p>Every mailbox implements this, whatever it is stored on (see
     * {@link AsyncFileChannels}).
     *
     * @param flags initial flags for the message, or null for no flags
     * @param internalDate the internal date, or null for current time
     * @return an async writer; never null
     * @throws IOException if the writer cannot be opened, for instance
     *         because the mailbox is read-only or another append is open
     * @see AsyncMessageWriter
     */
    AsyncMessageWriter openAsyncAppend(Set<Flag> flags,
            OffsetDateTime internalDate) throws IOException;

    // ========================================================================
    // Message Content Access
    // ========================================================================

    /**
     * Returns the file path for a message, when the mailbox stores
     * each message in a separate file. Used for opening
     * {@link java.nio.channels.AsynchronousFileChannel} for non-blocking
     * reads. Returns null for implementations that do not support this
     * (e.g. mbox format).
     *
     * @param messageNumber the message sequence number (1-based)
     * @return the path to the message file, or null
     * @throws IOException if the path cannot be determined
     */
    default Path getMessagePath(int messageNumber) throws IOException {
        return null;
    }

    /**
     * Opens a channel to read the entire message content.
     * The content includes headers and body, with proper RFC 822 formatting.
     * 
     * <p>The caller is responsible for closing the returned channel.
     * 
     * <p>The default reads through {@link #openAsyncContent(int)}, so an
     * implementation need not provide this.
     * 
     * @param messageNumber the message sequence number (1-based)
     * @return a readable channel for the message content
     * @throws IOException if the message cannot be opened
     * @deprecated blocks the caller for each read, and so is for a storage
     *             thread at most; read through {@link #openAsyncContent(int)},
     *             or wrap it with {@link AsyncMessageContent#asChannel()} for a
     *             reader that pulls
     */
    @Deprecated
    default ReadableByteChannel getMessageContent(int messageNumber)
            throws IOException {
        return openAsyncContent(messageNumber).asChannel();
    }

    /**
     * Returns the byte offset (exclusive) for the end of the message "top"
     * (headers plus first {@code bodyLines} body lines). Used with
     * {@link #getMessagePath(int)} to allow async reads of the top section.
     * 
     * <p>Implementations that do not support this (e.g. non-file backends)
     * should throw {@link UnsupportedOperationException}.
     * 
     * @param messageNumber the message sequence number (1-based)
     * @param bodyLines the number of body lines after headers
     * @return the byte offset of the end of the top section
     * @throws IOException if the message cannot be scanned
     */
    default long getMessageTopEndOffset(int messageNumber, int bodyLines)
            throws IOException {
        throw new UnsupportedOperationException(
                "getMessageTopEndOffset not supported by this mailbox");
    }

    /**
     * Opens a channel to read the message headers and optionally a portion of
     * the body, as required by the POP3 TOP command (RFC 1939 Section 7).
     * 
     * <p>The content returned includes:
     * <ol>
     *   <li>All message headers (RFC 822 format)</li>
     *   <li>A blank line (CRLF) separating headers from body</li>
     *   <li>The first {@code bodyLines} lines of the message body</li>
     * </ol>
     * 
     * <p>The caller is responsible for closing the returned channel.
     * 
     * @param messageNumber the message sequence number (1-based)
     * @param bodyLines the number of body lines to retrieve after headers
     *                  (0 means headers only, with trailing blank line)
     * @return a readable channel for the headers and body lines
     * @throws IOException if the content cannot be retrieved
     * @deprecated blocks the caller for each read; read through
     *             {@link #openAsyncContent(int)} as far as
     *             {@link #getMessageTopEndOffset(int, int)}
     */
    @Deprecated
    default ReadableByteChannel getMessageTop(int messageNumber, int bodyLines)
            throws IOException {
        AsyncMessageContent content = openAsyncContent(messageNumber);
        try {
            return new AsyncContentChannel(content,
                    getMessageTopEndOffset(messageNumber, bodyLines));
        } catch (IOException | RuntimeException e) {
            content.close();
            throw e;
        }
    }

    // ========================================================================
    // Message Flags (IMAP)
    // ========================================================================

    /**
     * Returns the flags for the specified message.
     * 
     * @param messageNumber the message sequence number (1-based)
     * @return set of flags for the message
     * @throws IOException if flags cannot be retrieved
     */
    default Set<Flag> getFlags(int messageNumber) throws IOException {
        return Collections.emptySet();
    }

    /**
     * Sets flags on the specified message.
     * 
     * @param messageNumber the message sequence number (1-based)
     * @param flags the flags to set
     * @param add true to add flags, false to remove them
     * @throws IOException if flags cannot be modified
     */
    default void setFlags(int messageNumber, Set<Flag> flags, boolean add) throws IOException {
        throw new UnsupportedOperationException("Flags not supported");
    }

    /**
     * Replaces all flags on the specified message.
     * 
     * @param messageNumber the message sequence number (1-based)
     * @param flags the new set of flags
     * @throws IOException if flags cannot be modified
     */
    default void replaceFlags(int messageNumber, Set<Flag> flags) throws IOException {
        throw new UnsupportedOperationException("Flags not supported");
    }

    /**
     * Returns the set of permanent flags supported by this mailbox.
     * Permanent flags are preserved across sessions.
     * 
     * @return set of supported permanent flags
     */
    default Set<Flag> getPermanentFlags() {
        return Flag.permanentFlags();
    }

    // ========================================================================
    // Message Deletion
    // ========================================================================

    /**
     * Marks a message for deletion.
     * The message is not actually deleted until close() is called with expunge=true,
     * or expunge() is called explicitly.
     * 
     * @param messageNumber the message sequence number (1-based)
     * @throws IOException if the message cannot be marked for deletion
     */
    void deleteMessage(int messageNumber) throws IOException;

    /**
     * Checks if a message is marked for deletion.
     * 
     * @param messageNumber the message sequence number (1-based)
     * @return true if the message is marked for deletion
     * @throws IOException if the status cannot be determined
     */
    boolean isDeleted(int messageNumber) throws IOException;

    /**
     * Unmarks all messages marked for deletion.
     * This is used by the POP3 RSET command.
     * 
     * @throws IOException if the messages cannot be unmarked
     */
    void undeleteAll() throws IOException;

    /**
     * Permanently removes all messages marked for deletion.
     * This is the IMAP EXPUNGE command.
     * 
     * @return list of expunged message numbers (in ascending order)
     * @throws IOException if messages cannot be expunged
     */
    default List<Integer> expunge() throws IOException {
        throw new UnsupportedOperationException("Expunge not supported");
    }

    /**
     * Permanently removes exactly the given messages, regardless of their
     * deleted flag or mark, and leaves all other messages (including ones
     * flagged deleted) in place. Used to implement IMAP MOVE.
     *
     * @param messageNumbers the message sequence numbers to remove
     * @return the sequence numbers removed, in ascending order
     * @throws IOException if the messages cannot be removed
     * @throws UnsupportedOperationException if the mailbox does not support
     *         targeted removal
     */
    default List<Integer> expungeMessages(List<Integer> messageNumbers)
            throws IOException {
        throw new UnsupportedOperationException("Expunge not supported");
    }

    // ========================================================================
    // Unique Identifiers
    // ========================================================================

    /**
     * Returns the RFC 8474 MAILBOXID: a stable identifier for this
     * mailbox that, unlike UIDVALIDITY, does not change across a
     * search-index rebuild or (backend permitting) most other mailbox
     * maintenance.
     *
     * @return the MAILBOXID, or null if this backend does not support one
     * @throws IOException if the value cannot be determined
     */
    default String getMailboxId() throws IOException {
        return null;
    }

    /**
     * Returns the unique identifier for a message.
     * This must be unique and persistent across sessions.
     * Typically derived from Message-ID or a content hash.
     * 
     * @param messageNumber the message sequence number (1-based)
     * @return the unique identifier string
     * @throws IOException if the UID cannot be retrieved
     */
    String getUniqueId(int messageNumber) throws IOException;

    /**
     * Returns the IMAP UID of a message: a number that stays with it for as
     * long as {@link #getUidValidity()} is unchanged, ascends with message
     * numbers and is never given to another message (RFC 9051 section 2.3.1.1).
     * It need not be the string {@link #getUniqueId} returns.
     *
     * @param messageNumber the message number
     * @return the UID
     * @throws IOException if there is no such message
     */
    long getUid(int messageNumber) throws IOException;

    /**
     * Returns the RFC 8474 EMAILID for a message: a content-hash-derived
     * identifier that stays the same for this message across UID/
     * UIDVALIDITY changes and across an in-store COPY, unlike {@link
     * #getUniqueId} (the IMAP UID, which is mailbox-scoped and reassigned
     * on UIDVALIDITY changes).
     *
     * @param messageNumber the message sequence number (1-based)
     * @return the EMAILID, or null if this backend does not support one
     *         or it has not yet been computed for this message (e.g. an
     *         index entry from before this field existed, not yet
     *         reindexed)
     * @throws IOException if the value cannot be determined
     */
    default String getEmailId(int messageNumber) throws IOException {
        return null;
    }

    /**
     * Returns the UIDVALIDITY value for this mailbox.
     * This value must change if UIDs are reassigned.
     * 
     * @return the UIDVALIDITY value
     * @throws IOException if the value cannot be determined
     */
    default long getUidValidity() throws IOException {
        return 1L;
    }

    /**
     * Returns the next UID value that will be assigned.
     * 
     * @return the next UID value
     * @throws IOException if the value cannot be determined
     */
    default long getUidNext() throws IOException {
        return getMessageCount() + 1;
    }

    // ========================================================================
    // CONDSTORE / QRESYNC (RFC 7162)
    // ========================================================================

    /**
     * Returns the highest modification sequence number in this mailbox.
     * A zero return value indicates that MODSEQ tracking is not supported.
     *
     * @return the highest mod-sequence value, or 0 if unsupported
     * @throws IOException if the value cannot be determined
     */
    default long getHighestModSeq() throws IOException {
        return 0;
    }

    /**
     * Returns the modification sequence number for the given message.
     *
     * @param messageNumber the message sequence number (1-based)
     * @return the mod-sequence value, or 0 if unsupported
     * @throws IOException if the value cannot be determined
     */
    default long getModSeq(int messageNumber) throws IOException {
        return 0;
    }

    /**
     * Returns UIDs of messages that have been modified (flag change or
     * delivery) since the given mod-sequence value.
     *
     * @param modSeq the mod-sequence threshold (exclusive)
     * @return list of UIDs with modseq greater than the given value
     * @throws IOException if the list cannot be determined
     */
    default List<Long> getChangedSince(long modSeq) throws IOException {
        return Collections.emptyList();
    }

    /**
     * Returns UIDs of messages that have been expunged since the given
     * mod-sequence value. Used by QRESYNC's VANISHED (EARLIER) response.
     *
     * @param modSeq the mod-sequence threshold (exclusive)
     * @return list of expunged UIDs since the given modseq
     * @throws IOException if the list cannot be determined
     */
    default List<Long> getExpungedSince(long modSeq) throws IOException {
        return Collections.emptyList();
    }

    // ========================================================================
    // Message Append (IMAP)
    // ========================================================================

    /**
     * Begins appending a new message to this mailbox.
     * 
     * <p>This is the first of three methods used for streaming message append
     * in an event-driven architecture. After calling this method, call
     * {@link #appendMessageContent(ByteBuffer)} zero or more times as data
     * arrives, then call {@link #endAppendMessage()} to complete the operation.
     * 
     * <p>Only one append operation may be in progress at a time per mailbox
     * instance. Implementations should throw an exception if this method is
     * called while an append is already in progress.
     * 
     * @param flags initial flags for the message, or null for no flags
     * @param internalDate the internal date, or null for current time
     * @throws IOException if the append cannot be started
     * @deprecated the whole message passes through the caller's thread
     *             and, in most implementations, memory; append through
     *             {@link #openAsyncAppend(Set, OffsetDateTime)}
     */
    @Deprecated
    default void startAppendMessage(Set<Flag> flags, OffsetDateTime internalDate) 
            throws IOException {
        throw new UnsupportedOperationException("Append not supported");
    }

    /**
     * Appends content data to the message currently being appended.
     * 
     * <p>This method may be called multiple times as data arrives from the
     * client. The data should be in RFC 822 format. The buffer should be
     * ready for reading (flipped).
     * 
     * <p>This method must only be called after {@link #startAppendMessage}
     * and before {@link #endAppendMessage}.
     * 
     * @param data buffer containing message content data, ready for reading
     * @throws IOException if the content cannot be written
     * @throws IllegalStateException if no append is in progress
     * @deprecated see {@link #startAppendMessage}
     */
    @Deprecated
    default void appendMessageContent(ByteBuffer data) throws IOException {
        throw new UnsupportedOperationException("Append not supported");
    }

    /**
     * Completes the message append operation.
     * 
     * <p>This method finalizes the append, assigns a UID to the new message,
     * and makes it visible in the mailbox. After this method returns, the
     * server can send the response to the client.
     * 
     * <p>If an error occurs, implementations should clean up any partial
     * data and throw an exception. The mailbox should remain in a consistent
     * state.
     * 
     * @return the UID of the newly appended message
     * @throws IOException if the append cannot be completed
     * @throws IllegalStateException if no append is in progress
     * @deprecated see {@link #startAppendMessage}
     */
    @Deprecated
    default long endAppendMessage() throws IOException {
        throw new UnsupportedOperationException("Append not supported");
    }

    // ========================================================================
    // Search (IMAP)
    // ========================================================================

    /**
     * Returns a {@link MessageContext} for SORT, THREAD, and search evaluation.
     *
     * <p>The default builds a {@link ParsedMessageContext}. Mailstore
     * implementations may override to use an index when headers are indexed.
     *
     * @param messageNumber message sequence number (1-based)
     * @return context, or null if the message does not exist or is deleted
     * @throws IOException if message data cannot be read
     */
    default MessageContext getMessageContext(int messageNumber)
            throws IOException {
        if (isDeleted(messageNumber)) {
            return null;
        }
        MessageDescriptor msg = getMessage(messageNumber);
        if (msg == null) {
            return null;
        }
        long uid = getUid(messageNumber);
        return new ParsedMessageContext(
                this,
                messageNumber,
                uid,
                msg.getSize(),
                getFlags(messageNumber),
                null);
    }

    /**
     * Searches for messages matching the given criteria.
     * 
     * <p>The default implementation iterates through all messages, parses
     * each one using {@link org.bluezoo.gumdrop.mime.rfc5322.MessageParser},
     * and evaluates against the criteria. This is slow for large mailboxes.
     * Implementations may override to use indexed search for better performance.
     * 
     * @param criteria the search criteria
     * @return list of matching message sequence numbers
     * @throws IOException if the search fails
     * @see SearchCriteria
     * @see MessageContext
     * @see ParsedMessageContext
     */
    default List<Integer> search(SearchCriteria criteria) throws IOException {
        List<Integer> results = new ArrayList<>();
        
        Iterator<MessageDescriptor> messages = getMessageList();
        while (messages.hasNext()) {
            MessageDescriptor msg = messages.next();
            int msgNum = msg.getMessageNumber();
            
            // Skip deleted messages
            if (isDeleted(msgNum)) {
                continue;
            }
            
            // Create a context for evaluating this message
            long uid = getUid(msgNum);
            
            MessageContext context = new ParsedMessageContext(
                this,
                msgNum,
                uid,
                msg.getSize(),
                getFlags(msgNum),
                null // Internal date not tracked in base implementation
            );
            
            // Evaluate criteria
            if (criteria.matches(context)) {
                results.add(msgNum);
            }
        }
        
        return results;
    }

}

