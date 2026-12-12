/*
 * DkimMessageParser.java
 * Copyright (C) 2025, 2026 Chris Burdess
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

package org.bluezoo.gumdrop.smtp.auth;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.text.MessageFormat;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.ResourceBundle;

import org.bluezoo.gumdrop.mime.HeaderLineTooLongException;
import org.bluezoo.gumdrop.mime.HeaderValueTooLongException;
import org.bluezoo.gumdrop.mime.MimeParseException;
import org.bluezoo.gumdrop.mime.rfc5322.MessageParser;

/**
 * A message parser that captures raw header bytes for DKIM verification.
 * RFC 6376 section 3.4 - header/body canonicalization.
 *
 * <p>This parser extends {@link MessageParser} and intercepts header lines
 * to capture their raw bytes before decoding. DKIM signature verification
 * requires the original, unmodified header bytes for canonicalization.
 *
 * <p>Headers are captured in order of appearance. The parser tracks multiple
 * occurrences of headers with the same name (e.g., multiple Received headers),
 * which is important because DKIM signs headers in a specific order.
 *
 * <h4>Captured Headers</h4>
 *
 * <p>Only a few headers are captured: those DKIM signatures cover in
 * practice, and the ones DKIM and ARC verification read themselves.
 * <ul>
 *   <li>From (required), Sender, Reply-To, To, Cc</li>
 *   <li>Subject, Date</li>
 *   <li>Message-ID, In-Reply-To, References</li>
 *   <li>MIME-Version, Content-Type, Content-Transfer-Encoding</li>
 *   <li>DKIM-Signature (itself, with b= removed)</li>
 *   <li>ARC-Seal, ARC-Message-Signature, ARC-Authentication-Results</li>
 * </ul>
 * A header that a signature's h= tag names but that is not on the list is
 * seen as absent, so the signature does not verify. What is captured is also
 * capped in total, at {@link #MAX_CAPTURED_HEADERS} headers and
 * {@link #MAX_CAPTURED_BYTES} bytes; a header that would pass either cap is
 * not captured (see {@link #isCaptureTruncated()}), which again can only make
 * a signature fail. Nothing else of the headers is held.
 *
 * <h4>Usage</h4>
 *
 * <pre><code>
 * DkimMessageParser parser = new DkimMessageParser();
 * parser.setMessageHandler(handler);
 *
 * // Feed message data
 * parser.receive(buffer);
 *
 * // After headers are complete, get raw header bytes
 * byte[] fromBytes = parser.getHeaderBytes("from");
 * List&lt;byte[]&gt; allReceivedHeaders = parser.getAllHeaderBytes("received");
 * </code></pre>
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 * @see DkimValidator
 * @see <a href="https://www.rfc-editor.org/rfc/rfc6376">RFC 6376 - DKIM</a>
 */
@SuppressWarnings("removal") // uses value classes that are deprecated for removal
public class DkimMessageParser extends MessageParser {

    /**
     * Stores a raw header with name and bytes.
     *
     * <p>For DKIM canonicalization:
     * <ul>
     *   <li><strong>Simple mode</strong>: Use {@link #getBytes()} - preserves
     *       CRLF at fold points exactly as received</li>
     *   <li><strong>Relaxed mode</strong>: Use {@link #getBytesUnfolded()} -
     *       removes CRLF at fold points (keeps the continuation whitespace)</li>
     * </ul>
     *
     * <p>Note: The final line-ending CRLF is preserved in both modes.
     */
    public static class RawHeader {
        private final String name;
        private final byte[] bytes;

        RawHeader(String name, byte[] bytes) {
            this.name = name;
            this.bytes = bytes;
        }

        /**
         * Returns the header name.
         *
         * @return the header name (original case preserved)
         */
        public String getName() {
            return name;
        }

        /**
         * Returns the raw header bytes for simple canonicalization.
         *
         * <p>Includes CRLF at fold points exactly as received.
         * This is the format needed for DKIM "simple" header canonicalization.
         *
         * @return the raw bytes with fold CRLFs preserved
         */
        public byte[] getBytes() {
            return bytes;
        }

        /**
         * Returns the header bytes with fold CRLFs removed.
         *
         * <p>Removes CRLF (or LF) at fold points but keeps the continuation
         * whitespace (space or tab). The final line-ending is preserved.
         * This is the format needed for DKIM "relaxed" header canonicalization
         * (before further whitespace processing).
         *
         * <p>A fold is detected as CRLF (or LF) followed by a space or tab.
         *
         * @return the bytes with fold line-endings stripped
         */
        public byte[] getBytesUnfolded() {
            // Count how many fold CRLFs we need to remove
            int foldBytes = 0;
            for (int i = 0; i < bytes.length - 1; i++) {
                if (bytes[i] == '\r' && bytes[i + 1] == '\n') {
                    // Check if followed by whitespace (fold)
                    if (i + 2 < bytes.length) {
                        byte next = bytes[i + 2];
                        if (next == ' ' || next == '\t') {
                            foldBytes += 2; // CRLF to remove
                            i++; // skip the LF in loop
                        }
                    }
                } else if (bytes[i] == '\n') {
                    // Bare LF fold (non-conformant but handle it)
                    if (i + 1 < bytes.length) {
                        byte next = bytes[i + 1];
                        if (next == ' ' || next == '\t') {
                            foldBytes += 1; // LF to remove
                        }
                    }
                }
            }

            if (foldBytes == 0) {
                return bytes;
            }

            // Build result without fold line-endings
            byte[] result = new byte[bytes.length - foldBytes];
            int destPos = 0;
            int i = 0;
            while (i < bytes.length) {
                if (bytes[i] == '\r' && i + 1 < bytes.length && bytes[i + 1] == '\n') {
                    // Check if this is a fold (followed by whitespace)
                    if (i + 2 < bytes.length) {
                        byte next = bytes[i + 2];
                        if (next == ' ' || next == '\t') {
                            // Skip the CRLF, keep the whitespace
                            i += 2;
                            continue;
                        }
                    }
                    // Not a fold, copy the CRLF
                    result[destPos++] = bytes[i++];
                    result[destPos++] = bytes[i++];
                } else if (bytes[i] == '\n') {
                    // Check if this is a bare LF fold
                    if (i + 1 < bytes.length) {
                        byte next = bytes[i + 1];
                        if (next == ' ' || next == '\t') {
                            // Skip the LF, keep the whitespace
                            i++;
                            continue;
                        }
                    }
                    // Not a fold, copy the LF
                    result[destPos++] = bytes[i++];
                } else {
                    result[destPos++] = bytes[i++];
                }
            }

            return result;
        }

        /**
         * Returns the raw header as a string using ISO-8859-1 encoding.
         * This preserves the byte values exactly (simple mode).
         *
         * @return the header as string with fold CRLFs preserved
         */
        public String asString() {
            return new String(bytes, StandardCharsets.ISO_8859_1);
        }

        /**
         * Returns the unfolded header as a string using ISO-8859-1 encoding.
         *
         * @return the header as string with fold CRLFs removed
         */
        public String asStringUnfolded() {
            return new String(getBytesUnfolded(), StandardCharsets.ISO_8859_1);
        }
    }

    /**
     * The most headers that are captured. ARC allows 50 sets of three.
     */
    public static final int MAX_CAPTURED_HEADERS = 256;

    /**
     * The most bytes of header that are captured in all.
     */
    public static final int MAX_CAPTURED_BYTES = 1048576;

    /** The lower-case names of the headers that are captured. */
    private static final Set<String> CAPTURED = new HashSet<String>(Arrays.asList(
        "from", "sender", "reply-to", "to", "cc", "subject", "date",
        "message-id", "in-reply-to", "references",
        "mime-version", "content-type", "content-transfer-encoding",
        "dkim-signature", "arc-seal", "arc-message-signature",
        "arc-authentication-results"));

    /** Bytes of header captured so far. */
    private int capturedBytes;

    /** Whether a header that was to be captured was left out because of a cap. */
    private boolean captureTruncated;

    /** All headers in order of appearance */
    private List<RawHeader> rawHeaders;

    /** Headers indexed by lowercase name for fast lookup */
    private Map<String, List<RawHeader>> rawHeaderMap;

    /** Accumulator for folded header lines */
    private ByteArrayOutputStream currentHeaderBytes;

    /** Current header name being accumulated */
    private String currentHeaderName;

    /** Whether we have finished processing headers */
    private boolean headersComplete;

    // -- Body hash computation --

    /** No more signatures than this are looked at: each costs a DNS lookup. */
    static final int MAX_SIGNATURES = 10;

    /**
     * The body hash as one signature wants it computed. Signatures with the
     * same canonicalisation and length limit share one.
     */
    private static final class BodyHash {
        final MessageDigest digest;
        final boolean relaxed;
        /** Body length limit from the l= tag, or -1 for no limit */
        final long limit;
        /** Sink for potential trailing empty lines */
        final ByteArrayOutputStream trailingSink = new ByteArrayOutputStream();
        long processed;
        /** There was body content that the limit left out. */
        boolean beyond;
        byte[] value;

        BodyHash(MessageDigest digest, boolean relaxed, long limit) {
            this.digest = digest;
            this.relaxed = relaxed;
            this.limit = limit;
        }
    }

    // the first is the one getBodyHash() reports
    private final List<BodyHash> bodyHashes = new ArrayList<BodyHash>();

    /** The start of the body line being read, until its line ending arrives. */
    private final ByteArrayOutputStream bodyLineCarry = new ByteArrayOutputStream();

    /** Optional push-parser for ARC headers (RFC 8617). */
    private ArcHeaderParser arcHeaderParser;

    /**
     * Creates a new DKIM message parser.
     */
    public DkimMessageParser() {
        super();
        this.rawHeaders = new ArrayList<RawHeader>();
        this.rawHeaderMap = new HashMap<String, List<RawHeader>>();
        this.currentHeaderBytes = new ByteArrayOutputStream();
        this.headersComplete = false;
    }

    /**
     * Intercepts header lines to capture raw bytes.
     *
     * <p>This method captures the raw bytes before calling the parent
     * implementation. Folded headers (continuation lines) are accumulated
     * together with their preceding header line.
     */
    @Override
    protected void headerLine(ByteBuffer buffer) throws MimeParseException {
        if (headersComplete) {
            // Already processed headers, just delegate
            super.headerLine(buffer);
            return;
        }

        // Capture the raw bytes before parent processes them
        int start = buffer.position();
        int end = buffer.limit();

        // Check if this is an empty line (end of headers)
        int length = end - start;
        if (length > 998) {
            throw new HeaderLineTooLongException(
                ResourceBundle.getBundle("org.bluezoo.gumdrop.mime.L10N",
                org.bluezoo.gumdrop.mime.ContentDisposition.class.getModule())
                    .getString("err.header_line_too_long"),
                locator);
        }
        boolean isEmpty = isEmptyLine(buffer, start, length);
        
        if (isEmpty) {
            // Flush any pending header before ending
            flushCurrentHeader();
            headersComplete = true;
            if (arcHeaderParser != null) {
                arcHeaderParser.endHeaders();
            }
            super.headerLine(buffer);
            return;
        }

        // Check if this is a continuation line (starts with whitespace)
        byte firstByte = buffer.get(start);
        boolean isContinuation = (firstByte == ' ' || firstByte == '\t');

        if (isContinuation) {
            // Continuation - append to current header (CRLF before this is preserved)
            if (currentHeaderName != null) {
                appendRawBytes(buffer, start, end);
            }
        } else {
            // New header - flush previous and start new
            flushCurrentHeader();

            // Extract header name from this line
            currentHeaderName = extractHeaderName(buffer, start, end);
            if (currentHeaderName != null
                    && !CAPTURED.contains(currentHeaderName.toLowerCase(Locale.ROOT))) {
                currentHeaderName = null; // not one that is captured: nothing of it is held
            }
            if (currentHeaderName != null) {
                appendRawBytes(buffer, start, end);
            }
        }

        // Call parent to do normal processing
        super.headerLine(buffer);
    }

    /**
     * Extracts the header name from a header line.
     */
    private String extractHeaderName(ByteBuffer buffer, int start, int end) {
        // Find the colon
        for (int i = start; i < end; i++) {
            byte c = buffer.get(i);
            if (c == ':') {
                // Extract name
                int nameLen = i - start;
                byte[] nameBytes = new byte[nameLen];
                for (int j = 0; j < nameLen; j++) {
                    nameBytes[j] = buffer.get(start + j);
                }
                return new String(nameBytes, StandardCharsets.ISO_8859_1).trim();
            }
            // Stop if we hit illegal characters for field-name
            if (c < 33 || c > 126 || c == ':') {
                break;
            }
        }
        return null;
    }

    /**
     * Appends raw bytes from the buffer to the current header accumulator.
     * @throws HeaderValueTooLongException if adding these bytes would exceed maxHeaderValueSize
     */
    private void appendRawBytes(ByteBuffer buffer, int start, int end) throws MimeParseException {
        int length = end - start;
        int currentSize = currentHeaderBytes.size();
        if (currentSize + length > getMaxHeaderValueSize()) {
            throw new HeaderValueTooLongException(
                MessageFormat.format(
                    ResourceBundle.getBundle("org.bluezoo.gumdrop.mime.L10N",
                org.bluezoo.gumdrop.mime.ContentDisposition.class.getModule())
                        .getString("err.header_value_too_long"),
                    Integer.valueOf(getMaxHeaderValueSize())),
                locator);
        }
        byte[] bytes = new byte[length];
        int savedPos = buffer.position();
        buffer.position(start);
        buffer.get(bytes);
        buffer.position(savedPos);
        currentHeaderBytes.write(bytes, 0, length);
    }

    /**
     * Flushes the current accumulated header to storage.
     */
    private void flushCurrentHeader() {
        if (currentHeaderName == null || currentHeaderBytes.size() == 0) {
            return;
        }

        if (rawHeaders.size() >= MAX_CAPTURED_HEADERS
                || capturedBytes + currentHeaderBytes.size() > MAX_CAPTURED_BYTES) {
            captureTruncated = true;
            currentHeaderName = null;
            currentHeaderBytes.reset();
            return;
        }
        byte[] bytes = currentHeaderBytes.toByteArray();
        capturedBytes += bytes.length;
        RawHeader header = new RawHeader(currentHeaderName, bytes);

        // Add to ordered list
        rawHeaders.add(header);

        // Add to map by lowercase name
        String lowerName = currentHeaderName.toLowerCase();
        List<RawHeader> list = rawHeaderMap.get(lowerName);
        if (list == null) {
            list = new ArrayList<RawHeader>();
            rawHeaderMap.put(lowerName, list);
        }
        list.add(header);

        if (arcHeaderParser != null) {
            arcHeaderParser.header(header);
        }

        // Reset for next header
        currentHeaderName = null;
        currentHeaderBytes.reset();
    }

    /**
     * Registers a push-parser that receives ARC headers as they are captured.
     *
     * @param arcHeaderParser the ARC parser, or null to disable
     */
    public void setArcHeaderParser(ArcHeaderParser arcHeaderParser) {
        this.arcHeaderParser = arcHeaderParser;
    }

    // -------------------------------------------------------------------------
    // Public API for accessing captured headers
    // -------------------------------------------------------------------------

    /**
     * Returns all captured headers in order of appearance.
     *
     * @return list of raw headers
     */
    public List<RawHeader> getRawHeaders() {
        return rawHeaders;
    }

    /**
     * Returns the first raw header with the given name (case-insensitive).
     *
     * @param name the header name
     * @return the raw header, or null if not found
     */
    public RawHeader getRawHeader(String name) {
        List<RawHeader> list = rawHeaderMap.get(name.toLowerCase());
        if (list != null && !list.isEmpty()) {
            return list.get(0);
        }
        return null;
    }

    /**
     * Returns the raw bytes of the first header with the given name.
     *
     * @param name the header name (case-insensitive)
     * @return the raw bytes, or null if not found
     */
    public byte[] getHeaderBytes(String name) {
        RawHeader header = getRawHeader(name);
        return header != null ? header.getBytes() : null;
    }

    /**
     * Returns all raw headers with the given name (case-insensitive).
     * Headers are returned in order of appearance (first to last).
     *
     * @param name the header name
     * @return list of raw headers (may be empty)
     */
    public List<RawHeader> getAllRawHeaders(String name) {
        List<RawHeader> list = rawHeaderMap.get(name.toLowerCase());
        if (list != null) {
            return list;
        }
        return new ArrayList<RawHeader>();
    }

    /**
     * Returns the raw bytes of all headers with the given name.
     *
     * @param name the header name (case-insensitive)
     * @return list of raw byte arrays
     */
    public List<byte[]> getAllHeaderBytes(String name) {
        List<byte[]> result = new ArrayList<byte[]>();
        List<RawHeader> list = rawHeaderMap.get(name.toLowerCase());
        if (list != null) {
            for (int i = 0; i < list.size(); i++) {
                result.add(list.get(i).getBytes());
            }
        }
        return result;
    }

    /**
     * Returns whether a header that is captured was left out because the
     * total captured would have passed {@link #MAX_CAPTURED_HEADERS} or
     * {@link #MAX_CAPTURED_BYTES}.
     *
     * @return true if a header was left out
     */
    public boolean isCaptureTruncated() {
        return captureTruncated;
    }

    /**
     * Returns whether headers have been completely processed.
     *
     * @return true if the empty line terminating headers has been seen
     */
    public boolean isHeadersComplete() {
        return headersComplete;
    }

    /**
     * Returns the parsed DKIM-Signature header if present.
     *
     * @return the DKIM signature, or null if not found
     */
    public DkimSignature getDKIMSignature() {
        RawHeader sigHeader = getRawHeader("dkim-signature");
        if (sigHeader == null) {
            return null;
        }

        // Extract just the value part (after "DKIM-Signature:")
        String full = sigHeader.asString();
        int colonPos = full.indexOf(':');
        if (colonPos < 0) {
            return null;
        }
        String value = full.substring(colonPos + 1);
        return DkimSignature.parse(value);
    }

    /**
     * Returns the first {@code ARC-Message-Signature} header if present.
     * RFC 8617 - used for body-hash initialization when no DKIM signature
     * exists on the message.
     *
     * @return parsed AMS tags, or null
     */
    public DkimSignature getArcMessageSignature() {
        RawHeader sigHeader = getRawHeader("arc-message-signature");
        if (sigHeader == null) {
            return null;
        }
        String full = sigHeader.asString();
        int colonPos = full.indexOf(':');
        if (colonPos < 0) {
            return null;
        }
        String value = full.substring(colonPos + 1);
        return DkimSignature.parseArc(value, false);
    }

    @Override
    public void reset() {
        super.reset();
        rawHeaders.clear();
        rawHeaderMap.clear();
        capturedBytes = 0;
        captureTruncated = false;
        currentHeaderBytes.reset();
        currentHeaderName = null;
        headersComplete = false;
        if (arcHeaderParser != null) {
            arcHeaderParser.reset();
        }
        bodyHashes.clear();
        bodyLineCarry.reset();
    }

    // -------------------------------------------------------------------------
    // Body hash computation for DKIM
    // -------------------------------------------------------------------------

    /**
     * Initializes body hash computation.
     *
     * <p>Call this after headers are complete and the DKIM-Signature has been
     * parsed. The algorithm and canonicalization are determined from the signature.
     *
     * @param algorithm the hash algorithm (normally "SHA-256")
     * @param relaxed true for relaxed body canonicalization
     * @param lengthLimit body length limit from l= tag, or -1 for no limit
     * @throws NoSuchAlgorithmException if algorithm not supported
     */
    public void initBodyHash(String algorithm, boolean relaxed, long lengthLimit) 
            throws NoSuchAlgorithmException {
        MessageDigest digest = MessageDigest.getInstance(algorithm);
        bodyHashes.clear();
        bodyHashes.add(new BodyHash(digest, relaxed, lengthLimit));
    }

    /**
     * Whether the body had content that the signature's l= tag left out of
     * the hash. Known once {@link #getBodyHash} has been called.
     */
    boolean isBodyBeyondSignedLength() {
        return !bodyHashes.isEmpty() && bodyHashes.get(0).beyond;
    }

    /**
     * Returns the computed body hash.
     *
     * <p>Call this after parsing is complete. Trailing empty lines in the
     * sink are intentionally not included in the hash (per RFC 6376).
     *
     * @return the body hash bytes, or null if not initialized
     */
    public byte[] getBodyHash() {
        finishBodyHashes();
        return bodyHashes.isEmpty() ? null : bodyHashes.get(0).value;
    }

    /**
     * The body hash canonicalised and limited as {@code sig} asks, or null.
     */
    byte[] bodyHashFor(DkimSignature sig) {
        BodyHash hash = findBodyHash(sig);
        return hash == null ? null : hash.value;
    }

    /** As {@link #isBodyBeyondSignedLength}, for {@code sig}. */
    boolean isBodyBeyondSignedLength(DkimSignature sig) {
        BodyHash hash = findBodyHash(sig);
        return hash != null && hash.beyond;
    }

    private BodyHash findBodyHash(DkimSignature sig) {
        finishBodyHashes();
        boolean relaxed = "relaxed".equals(sig.getBodyCanonicalization());
        for (int i = 0; i < bodyHashes.size(); i++) {
            BodyHash hash = bodyHashes.get(i);
            if (hash.relaxed == relaxed && hash.limit == sig.getBodyLength()) {
                return hash;
            }
        }
        return null;
    }

    private void finishBodyHashes() {
        // A message with no body gave nothing to start the hashes with
        if (bodyHashes.isEmpty() && headersComplete) {
            autoInitBodyHash();
        }
        if (bodyHashes.isEmpty() || bodyHashes.get(0).value != null) {
            return;
        }
        // RFC 6376 section 3.4.3: a last line with no line ending is given one
        if (bodyLineCarry.size() > 0) {
            bodyLineCarry.write('\r');
            bodyLineCarry.write('\n');
            byte[] line = bodyLineCarry.toByteArray();
            bodyLineCarry.reset();
            hashBodyLine(ByteBuffer.wrap(line));
        }
        for (int i = 0; i < bodyHashes.size(); i++) {
            BodyHash hash = bodyHashes.get(i);
            // the simple form of an empty body is one line ending
            if (!hash.relaxed && hash.processed == 0) {
                hashByte(hash, (byte) '\r');
                hashByte(hash, (byte) '\n');
            }
            // Trailing content in sink is discarded (trailing empty lines)
            hash.value = hash.digest.digest();
        }
    }

    /**
     * Returns the DKIM-Signature header fields, in message order, up to
     * {@link #MAX_SIGNATURES} that can be parsed.
     */
    List<RawHeader> getSignatureHeaders() {
        List<RawHeader> signatures = new ArrayList<RawHeader>();
        List<RawHeader> headers = getAllRawHeaders("dkim-signature");
        for (int i = 0; i < headers.size() && signatures.size() < MAX_SIGNATURES; i++) {
            if (parseSignature(headers.get(i)) != null) {
                signatures.add(headers.get(i));
            }
        }
        return signatures;
    }

    static DkimSignature parseSignature(RawHeader header) {
        String full = header.asString();
        int colonPos = full.indexOf(':');
        return colonPos < 0 ? null : DkimSignature.parse(full.substring(colonPos + 1));
    }

    /**
     * Intercepts the raw body to compute the DKIM body hash.
     *
     * <p>The body arrives in runs of any size. The canonicalisation works a
     * line at a time, so a line is completed in {@code bodyLineCarry} before
     * it is hashed; a final line with no line ending is hashed by {@link #getBodyHash}. (A line
     * is therefore held whole while it is read. A streaming canonicaliser
     * would remove that.)
     *
     * <p>Uses a sink to defer hashing of potential trailing empty lines.
     * Lines with content cause the sink to be flushed to the digest first.
     *
     * <p>If body hash hasn't been initialized yet, auto-initializes it
     * from the DKIM-Signature header (if present).
     */
    @Override
    protected void rawBodyContent(ByteBuffer data) throws MimeParseException {
        // Auto-initialize body hash if not yet done
        if (bodyHashes.isEmpty() && headersComplete) {
            autoInitBodyHash();
        }
        if (bodyHashes.isEmpty()) {
            return;
        }
        int start = data.position();
        int end = data.limit();
        int lineStart = start;
        for (int i = start; i < end; i++) {
            if (data.get(i) != '\n') {
                continue;
            }
            ByteBuffer line;
            if (bodyLineCarry.size() > 0) {
                byte[] tail = new byte[i + 1 - lineStart];
                data.get(lineStart, tail);
                bodyLineCarry.write(tail, 0, tail.length);
                line = ByteBuffer.wrap(bodyLineCarry.toByteArray());
                bodyLineCarry.reset();
            } else {
                line = data.duplicate();
                line.limit(i + 1);
                line.position(lineStart);
            }
            hashBodyLine(line);
            lineStart = i + 1;
        }
        if (lineStart < end) {
            byte[] tail = new byte[end - lineStart];
            data.get(lineStart, tail);
            bodyLineCarry.write(tail, 0, tail.length);
        }
    }

    /**
     * Auto-initializes a body hash for each way the signatures want the body
     * canonicalised, DKIM first.
     */
    private void autoInitBodyHash() {
        List<RawHeader> headers = getSignatureHeaders();
        for (int i = 0; i < headers.size(); i++) {
            addBodyHash(parseSignature(headers.get(i)));
        }
        // the newest ARC instance need not be the first of these
        List<RawHeader> seals = getAllRawHeaders("arc-message-signature");
        for (int i = 0; i < seals.size() && i < MAX_SIGNATURES; i++) {
            String full = seals.get(i).asString();
            DkimSignature ams = DkimSignature.parseArc(
                    full.substring(full.indexOf(':') + 1), false);
            if (ams != null) {
                addBodyHash(ams);
            }
        }
    }

    private void addBodyHash(DkimSignature sig) {
        // rsa-sha1 is not acceptable (RFC 8301), so no body hash is made
        String algorithm = sig.getAlgorithm();
        if (algorithm == null || !algorithm.contains("sha256")) {
            return;
        }
        boolean relaxed = "relaxed".equals(sig.getBodyCanonicalization());
        for (int i = 0; i < bodyHashes.size(); i++) {
            BodyHash hash = bodyHashes.get(i);
            if (hash.relaxed == relaxed && hash.limit == sig.getBodyLength()) {
                return;
            }
        }
        try {
            bodyHashes.add(new BodyHash(MessageDigest.getInstance("SHA-256"),
                    relaxed, sig.getBodyLength()));
        } catch (NoSuchAlgorithmException e) {
            // Can't compute body hash - signature verification will fail
        }
    }

    /**
     * Processes a body line for DKIM hash computation.
     */
    private void hashBodyLine(ByteBuffer buffer) {
        int start = buffer.position();
        int end = buffer.limit();
        int length = end - start;

        for (int i = 0; i < bodyHashes.size(); i++) {
            BodyHash hash = bodyHashes.get(i);
            if (hash.relaxed) {
                hashBodyLineRelaxed(hash, buffer, start, end);
            } else {
                hashBodyLineSimple(hash, buffer, start, length);
            }
        }
    }

    /**
     * Simple body canonicalization.
     *
     * <p>Hash lines as-is, but defer empty lines (CRLF only) to the sink.
     * When a non-empty line is seen, flush sink first.
     */
    private void hashBodyLineSimple(BodyHash hash, ByteBuffer buffer, int start, int length) {
        // Check if this is an empty line (just CRLF or LF)
        boolean isEmpty = isEmptyLine(buffer, start, length);

        if (isEmpty) {
            // Add CRLF to sink - might be trailing
            hash.trailingSink.write('\r');
            hash.trailingSink.write('\n');
        } else {
            // Non-empty line - flush sink then hash this line
            flushSinkToDigest(hash);
            hashBytes(hash, buffer, start, length);
        }
    }

    /**
     * Relaxed body canonicalization.
     *
     * <p>Reduces WSP sequences to single SP, removes trailing WSP on each line.
     * Lines that become empty after WSP removal are deferred to sink.
     */
    private void hashBodyLineRelaxed(BodyHash hash, ByteBuffer buffer, int start, int end) {
        // Process line: compress WSP, strip trailing WSP
        ByteArrayOutputStream lineOut = new ByteArrayOutputStream();
        boolean prevWasWSP = false;
        boolean hasContent = false;

        for (int i = start; i < end; i++) {
            byte b = buffer.get(i);

            // Skip line terminators - we'll add CRLF at the end
            if (b == '\r' || b == '\n') {
                continue;
            }

            if (b == ' ' || b == '\t') {
                // Whitespace - mark it but don't write yet. Leading
                // whitespace counts too: RFC 6376 section 3.4.4 reduces
                // every WSP sequence within a line to one SP and only
                // removes whitespace at the end of the line.
                prevWasWSP = true;
            } else {
                // Non-whitespace content
                if (prevWasWSP) {
                    lineOut.write(' ');  // Emit single SP for WSP sequence
                    prevWasWSP = false;
                }
                lineOut.write(b);
                hasContent = true;
            }
        }

        // Now we have the canonicalized line content (without trailing WSP)
        byte[] lineBytes = lineOut.toByteArray();

        if (lineBytes.length == 0) {
            // Line is empty after canonicalization - add to sink
            hash.trailingSink.write('\r');
            hash.trailingSink.write('\n');
        } else {
            // Line has content - flush sink then hash this line + CRLF
            flushSinkToDigest(hash);
            hashBytesArray(hash, lineBytes);
            hashByte(hash, (byte) '\r');
            hashByte(hash, (byte) '\n');
        }
    }

    /**
     * Checks if a line is empty (only contains CRLF or LF).
     */
    private boolean isEmptyLine(ByteBuffer buffer, int start, int length) {
        if (length == 0) {
            return true;
        }
        if (length == 1) {
            byte b = buffer.get(start);
            return b == '\n' || b == '\r';
        }
        if (length == 2) {
            return buffer.get(start) == '\r' && buffer.get(start + 1) == '\n';
        }
        return false;
    }

    /**
     * Flushes the trailing sink to the digest.
     */
    private void flushSinkToDigest(BodyHash hash) {
        byte[] sinkBytes = hash.trailingSink.toByteArray();
        if (sinkBytes.length > 0) {
            hashBytesArray(hash, sinkBytes);
            hash.trailingSink.reset();
        }
    }

    /**
     * Hashes bytes from the buffer, respecting body length limit.
     */
    private void hashBytes(BodyHash hash, ByteBuffer buffer, int start, int length) {
        for (int i = 0; i < length; i++) {
            if (hash.limit >= 0 && hash.processed >= hash.limit) {
                hash.beyond = true;
                return;
            }
            hash.digest.update(buffer.get(start + i));
            hash.processed++;
        }
    }

    /**
     * Hashes a byte array, respecting body length limit.
     */
    private void hashBytesArray(BodyHash hash, byte[] bytes) {
        for (int i = 0; i < bytes.length; i++) {
            if (hash.limit >= 0 && hash.processed >= hash.limit) {
                hash.beyond = true;
                return;
            }
            hash.digest.update(bytes[i]);
            hash.processed++;
        }
    }

    /**
     * Hashes a single byte, respecting body length limit.
     */
    private void hashByte(BodyHash hash, byte b) {
        if (hash.limit >= 0 && hash.processed >= hash.limit) {
            hash.beyond = true;
            return;
        }
        hash.digest.update(b);
        hash.processed++;
    }

}
