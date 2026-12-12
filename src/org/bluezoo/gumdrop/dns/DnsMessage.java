/*
 * DnsMessage.java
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

package org.bluezoo.gumdrop.dns;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.text.MessageFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.ResourceBundle;

/**
 * A DNS protocol message.
 * RFC 1035 section 4.1 defines the message format: header, question,
 * answer, authority, and additional sections.
 *
 * <p>DNS messages are used for both queries and responses. The message
 * consists of a header followed by question, answer, authority, and
 * additional sections.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public final class DnsMessage {

    static final ResourceBundle L10N = ResourceBundle.getBundle("org.bluezoo.gumdrop.dns.L10N");

    // RFC 1035 section 4.1.1 - Header section format.
    // Flags word layout (16 bits):
    //   QR(1) OPCODE(4) AA(1) TC(1) RD(1) RA(1) Z(3) RCODE(4)

    /** Query/Response flag (bit 15): 0 = query, 1 = response. RFC 1035 section 4.1.1. */
    public static final int FLAG_QR = 0x8000;

    /** Authoritative Answer flag (bit 10). RFC 1035 section 4.1.1. */
    public static final int FLAG_AA = 0x0400;

    /** Truncation flag (bit 9). RFC 1035 section 4.1.1. */
    public static final int FLAG_TC = 0x0200;

    /** Recursion Desired flag (bit 8). RFC 1035 section 4.1.1. */
    public static final int FLAG_RD = 0x0100;

    /** Recursion Available flag (bit 7). RFC 1035 section 4.1.1. */
    public static final int FLAG_RA = 0x0080;

    /** Authenticated Data flag (bit 5). RFC 4035 section 3.2.3. */
    public static final int FLAG_AD = 0x0020;

    /** Checking Disabled flag (bit 4). RFC 4035 section 3.2.2. */
    public static final int FLAG_CD = 0x0010;

    /**
     * RFC 6762 section 5.4/10.2: in multicast DNS, the top bit of the
     * QCLASS field ("QU", unicast response requested) and the top bit
     * of the RR CLASS field ("cache-flush") are the same bit position,
     * repurposed from the class value's most significant bit.
     */
    static final int QU_OR_CACHE_FLUSH_BIT = 0x8000;

    // RFC 1035 section 4.1.1 - OPCODE (bits 14-11)

    /** Standard query. RFC 1035 section 4.1.1. */
    public static final int OPCODE_QUERY = 0;

    /** Inverse query (obsolete). RFC 1035 section 6.4. */
    public static final int OPCODE_IQUERY = 1;

    /** Server status request. RFC 1035 section 4.1.1. */
    public static final int OPCODE_STATUS = 2;

    /** Zone change notification. RFC 1996. */
    public static final int OPCODE_NOTIFY = 4;

    /** Dynamic update. RFC 2136. */
    public static final int OPCODE_UPDATE = 5;

    /** Mask for OPCODE bits in the flags word (bits 14-11). */
    public static final int FLAG_OPCODE_MASK = 0x7800;

    // RFC 1035 section 4.1.1 - RCODE (bits 3-0)

    /** No error. RFC 1035 section 4.1.1. */
    public static final int RCODE_NOERROR = 0;

    /** Format error. RFC 1035 section 4.1.1. */
    public static final int RCODE_FORMERR = 1;

    /** Server failure. RFC 1035 section 4.1.1. */
    public static final int RCODE_SERVFAIL = 2;

    /** Non-existent domain. RFC 1035 section 4.1.1. */
    public static final int RCODE_NXDOMAIN = 3;

    /** Not implemented. RFC 1035 section 4.1.1. */
    public static final int RCODE_NOTIMP = 4;

    /** Query refused. RFC 1035 section 4.1.1. */
    public static final int RCODE_REFUSED = 5;

    /** Name exists (dynamic update). RFC 2136 section 2.4.1. */
    public static final int RCODE_YXDOMAIN = 6;

    /** RRset exists. RFC 2136 section 2.4.1. */
    public static final int RCODE_YXRRSET = 7;

    /** RRset does not exist. RFC 2136 section 2.4.1. */
    public static final int RCODE_NXRRSET = 8;

    /** Not authoritative for zone. RFC 2136 section 2.4.1. */
    public static final int RCODE_NOTAUTH = 9;

    /** Name not in zone. RFC 2136 section 2.4.1. */
    public static final int RCODE_NOTZONE = 10;

    // RFC 1035 section 4.1.1: header is 12 octets (6 x 16-bit fields)
    private static final int HEADER_SIZE = 12;
    // RFC 4035 section 3.2: bits 5 (AD) and 4 (CD) are DNSSEC flags;
    // only bit 6 remains reserved as zero.
    private static final int Z_BITS_MASK = 0x0040;
    // RFC 1035 section 4.1.4: top 2 bits = 11 indicates a compression pointer
    private static final int COMPRESSION_MASK = 0xC0;
    private static final int COMPRESSION_POINTER = 0xC0;

    private final int id;
    private final int flags;
    private final List<DnsQuestion> questions;
    private final List<DnsResourceRecord> answers;
    private final List<DnsResourceRecord> authorities;
    private final List<DnsResourceRecord> additionals;

    /**
     * Creates a new DNS message.
     *
     * @param id the message ID
     * @param flags the header flags
     * @param questions the question section
     * @param answers the answer section
     * @param authorities the authority section
     * @param additionals the additional section
     */
    public DnsMessage(int id, int flags,
                      List<DnsQuestion> questions,
                      List<DnsResourceRecord> answers,
                      List<DnsResourceRecord> authorities,
                      List<DnsResourceRecord> additionals) {
        this.id = id & 0xFFFF;
        this.flags = flags & 0xFFFF;
        this.questions = Collections.unmodifiableList(new ArrayList<>(questions));
        this.answers = Collections.unmodifiableList(new ArrayList<>(answers));
        this.authorities = Collections.unmodifiableList(new ArrayList<>(authorities));
        this.additionals = Collections.unmodifiableList(new ArrayList<>(additionals));
    }

    /**
     * Returns the message ID.
     *
     * @return the message ID (0-65535)
     */
    public int getId() {
        return id;
    }

    /**
     * Returns the header flags.
     *
     * @return the flags
     */
    public int getFlags() {
        return flags;
    }

    /**
     * Returns true if this is a response message.
     *
     * @return true if response, false if query
     */
    public boolean isResponse() {
        return (flags & FLAG_QR) != 0;
    }

    /**
     * Returns true if this is a query message.
     *
     * @return true if query, false if response
     */
    public boolean isQuery() {
        return (flags & FLAG_QR) == 0;
    }

    /**
     * Returns the OPCODE.
     *
     * @return the opcode (0-15)
     */
    public int getOpcode() {
        return (flags >> 11) & 0x0F;
    }

    /**
     * Returns true if the Authoritative Answer flag is set.
     *
     * @return true if authoritative
     */
    public boolean isAuthoritative() {
        return (flags & FLAG_AA) != 0;
    }

    /**
     * Returns true if the message was truncated.
     *
     * @return true if truncated
     */
    public boolean isTruncated() {
        return (flags & FLAG_TC) != 0;
    }

    /**
     * Returns true if Recursion Desired is set.
     *
     * @return true if recursion is desired
     */
    public boolean isRecursionDesired() {
        return (flags & FLAG_RD) != 0;
    }

    /**
     * Returns true if Recursion Available is set.
     *
     * @return true if recursion is available
     */
    public boolean isRecursionAvailable() {
        return (flags & FLAG_RA) != 0;
    }

    /**
     * Returns true if the Authenticated Data flag is set.
     * RFC 4035 section 3.2.3: set by a validating resolver when all
     * answer and authority RRsets have been validated.
     *
     * @return true if authenticated
     */
    public boolean isAuthenticatedData() {
        return (flags & FLAG_AD) != 0;
    }

    /**
     * Returns true if the Checking Disabled flag is set.
     * RFC 4035 section 3.2.2: set by a stub resolver to indicate
     * that it will perform its own validation.
     *
     * @return true if checking is disabled
     */
    public boolean isCheckingDisabled() {
        return (flags & FLAG_CD) != 0;
    }

    /**
     * Returns the RCODE (response code).
     *
     * @return the response code (0-15)
     */
    public int getRcode() {
        return flags & 0x0F;
    }

    /**
     * Returns the question section.
     *
     * @return unmodifiable list of questions
     */
    public List<DnsQuestion> getQuestions() {
        return questions;
    }

    /**
     * Returns the answer section.
     *
     * @return unmodifiable list of answers
     */
    public List<DnsResourceRecord> getAnswers() {
        return answers;
    }

    /**
     * Returns the authority section.
     *
     * @return unmodifiable list of authority records
     */
    public List<DnsResourceRecord> getAuthorities() {
        return authorities;
    }

    /**
     * Returns the additional section.
     *
     * @return unmodifiable list of additional records
     */
    public List<DnsResourceRecord> getAdditionals() {
        return additionals;
    }

    /**
     * Returns true if the DNSSEC OK (DO) bit is set in this message's
     * EDNS0 OPT record.
     * RFC 4035 section 3.2.1: the DO bit signals that the sender
     * wants DNSSEC resource records in the response.
     *
     * @return true if DO is set, false if no OPT record or DO is clear
     */
    public boolean hasDO() {
        for (int i = 0; i < additionals.size(); i++) {
            DnsResourceRecord rr = additionals.get(i);
            if (rr.getType() == DnsType.OPT) {
                return (rr.getEDNSFlags() & DnsResourceRecord.EDNS_FLAG_DO) != 0;
            }
        }
        return false;
    }

    // -- Parsing --

    /**
     * Parses a DNS message from a byte buffer.
     *
     * @param data the buffer containing the DNS message
     * @return the parsed message
     * @throws DnsFormatException if the message is malformed
     */
    public static DnsMessage parse(ByteBuffer data) throws DnsFormatException {
        if (data.remaining() < HEADER_SIZE) {
            throw new DnsFormatException(L10N.getString("err.message_too_short"));
        }
        try {
            return parseUnchecked(data);
        } catch (IllegalStateException e) {
            // decodeName reports a malformed name (out-of-range or looping
            // compression pointer, name too long) via IllegalStateException;
            // convert it to this method's declared exception type here
            // rather than at each of decodeName's several call sites.
            throw new DnsFormatException(e.getMessage(), e);
        }
    }

    private static DnsMessage parseUnchecked(ByteBuffer data) throws DnsFormatException {
        ByteBuffer original = data.duplicate();

        // RFC 1035 section 4.1.1: parse 12-octet header
        // ID(16) FLAGS(16) QDCOUNT(16) ANCOUNT(16) NSCOUNT(16) ARCOUNT(16)
        int id = data.getShort() & 0xFFFF;
        // RFC 1035 section 4.1.1: mask Z bits (must be zero, lenient handling)
        int flags = (data.getShort() & 0xFFFF) & ~Z_BITS_MASK;
        int qdCount = data.getShort() & 0xFFFF;
        int anCount = data.getShort() & 0xFFFF;
        int nsCount = data.getShort() & 0xFFFF;
        int arCount = data.getShort() & 0xFFFF;

        // no room is made for more than the message could hold: a question
        // takes at least 5 octets and a record at least 11
        if (qdCount * 5L + (anCount + nsCount + (long) arCount) * 11L > data.remaining()) {
            throw new DnsFormatException(L10N.getString("err.truncated_resource_record"));
        }

        // Parse questions
        List<DnsQuestion> questions = new ArrayList<>(qdCount);
        for (int i = 0; i < qdCount; i++) {
            DnsQuestion question = parseQuestion(data, original);
            questions.add(question);
        }

        // Parse answers
        List<DnsResourceRecord> answers = new ArrayList<>(anCount);
        for (int i = 0; i < anCount; i++) {
            DnsResourceRecord record = parseResourceRecord(data, original);
            answers.add(record);
        }

        // Parse authority
        List<DnsResourceRecord> authorities = new ArrayList<>(nsCount);
        for (int i = 0; i < nsCount; i++) {
            DnsResourceRecord record = parseResourceRecord(data, original);
            authorities.add(record);
        }

        // Parse additional
        List<DnsResourceRecord> additionals = new ArrayList<>(arCount);
        for (int i = 0; i < arCount; i++) {
            DnsResourceRecord record = parseResourceRecord(data, original);
            additionals.add(record);
        }

        return new DnsMessage(id, flags, questions, answers, authorities, additionals);
    }

    private static DnsQuestion parseQuestion(ByteBuffer data, ByteBuffer original) throws DnsFormatException {
        String name = decodeName(data, original);
        if (data.remaining() < 4) {
            throw new DnsFormatException(L10N.getString("err.truncated_question"));
        }
        int typeValue = data.getShort() & 0xFFFF;
        int classValue = data.getShort() & 0xFFFF;

        DnsType type = DnsType.fromValue(typeValue);
        if (type == null) {
            String msg = MessageFormat.format(L10N.getString("err.unknown_type"), typeValue);
            throw new DnsFormatException(msg);
        }

        // RFC 6762 section 5.4: in mDNS, the top bit of QCLASS is the
        // "QU" unicast-response-requested bit, not part of the class
        // value itself.
        boolean unicastResponseRequested = (classValue & QU_OR_CACHE_FLUSH_BIT) != 0;
        DnsClass dnsClass = DnsClass.fromValue(classValue & ~QU_OR_CACHE_FLUSH_BIT);
        if (dnsClass == null) {
            String msg = MessageFormat.format(L10N.getString("err.unknown_class"), classValue);
            throw new DnsFormatException(msg);
        }

        return new DnsQuestion(name, type, dnsClass, unicastResponseRequested);
    }

    private static DnsResourceRecord parseResourceRecord(ByteBuffer data, ByteBuffer original)
            throws DnsFormatException {
        String name = decodeName(data, original);
        if (data.remaining() < 10) {
            throw new DnsFormatException(L10N.getString("err.truncated_resource_record"));
        }
        int typeValue = data.getShort() & 0xFFFF;
        int classValue = data.getShort() & 0xFFFF;
        int ttl = data.getInt();
        int rdLength = data.getShort() & 0xFFFF;

        if (data.remaining() < rdLength) {
            throw new DnsFormatException(L10N.getString("err.truncated_rdata"));
        }

        int rdataStart = data.position();
        byte[] rdata = new byte[rdLength];
        data.get(rdata);

        // RFC 3597: preserve unknown types/classes as opaque data.
        // RFC 6762 section 10.2: in mDNS, the top bit of the RR CLASS
        // field is the "cache-flush" bit, not part of the class value
        // itself; classValue (with the bit intact) is still passed
        // through as rawClass below so DnsResourceRecord.isCacheFlush()
        // can recover it and re-encoding round-trips it unchanged.
        DnsType type = DnsType.fromValue(typeValue);
        DnsClass dnsClass = DnsClass.fromValue(classValue & ~QU_OR_CACHE_FLUSH_BIT);

        // RFC 1035 section 4.1.4 / RFC 3597 section 4: only the RFC 1035
        // types may carry compression pointers in their RDATA, and those
        // pointers are relative to the whole message, so expand them here
        // while the message is at hand and keep canonical RDATA.
        byte[] expanded = expandRdataNames(type, original, rdataStart, rdLength);
        if (expanded != null) {
            rdata = expanded;
        }

        return new DnsResourceRecord(name, type, typeValue,
                dnsClass, classValue, ttl, rdata);
    }

    /**
     * Returns the RDATA of a CNAME, NS, PTR, MX or SOA record with its
     * domain names expanded (uncompressed), or null if the type carries no
     * compressible names or the RDATA is malformed (it is then kept raw).
     *
     * @throws IllegalStateException if an expanded name is malformed
     *         (pointer loop, out-of-range pointer, over 255 octets)
     */
    private static byte[] expandRdataNames(DnsType type, ByteBuffer original,
                                           int start, int length) {
        if (type != DnsType.CNAME && type != DnsType.NS && type != DnsType.PTR
                && type != DnsType.MX && type != DnsType.SOA) {
            return null;
        }
        int end = start + length;
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int pos = start;
        if (type == DnsType.MX) {
            if (length < 2) {
                return null;
            }
            out.write(original.get(start));
            out.write(original.get(start + 1));
            pos += 2;
        }
        int names = (type == DnsType.SOA) ? 2 : 1;
        for (int i = 0; i < names; i++) {
            int wire = inlineNameLength(original, pos, end);
            if (wire < 0) {
                return null;
            }
            ByteBuffer in = original.duplicate();
            in.limit(end);
            in.position(pos);
            String name = decodeName(in, original);
            byte[] encoded;
            try {
                encoded = encodeName(name);
            } catch (IllegalArgumentException e) {
                throw new IllegalStateException(L10N.getString("err.name_too_long_decode"), e);
            }
            out.write(encoded, 0, encoded.length);
            pos += wire;
        }
        if (type == DnsType.SOA) {
            if (end - pos != 20) {
                return null;
            }
            for (int i = pos; i < end; i++) {
                out.write(original.get(i));
            }
        } else if (pos != end) {
            return null;
        }
        return out.toByteArray();
    }

    /**
     * Length in the message of the name starting at {@code pos}, as it
     * appears inline (labels up to a terminating zero or a two-octet
     * pointer), or -1 if it runs past {@code end} or uses a reserved label
     * type.
     */
    private static int inlineNameLength(ByteBuffer msg, int pos, int end) {
        int p = pos;
        while (p < end) {
            int len = msg.get(p) & 0xFF;
            if (len == 0) {
                return p + 1 - pos;
            }
            if ((len & COMPRESSION_MASK) == COMPRESSION_POINTER) {
                return (p + 2 <= end) ? p + 2 - pos : -1;
            }
            if (len > MAX_LABEL_LENGTH) {
                return -1;
            }
            p += 1 + len;
        }
        return -1;
    }

    /**
     * Decodes a DNS name from the buffer.
     * RFC 1035 section 3.1: names are sequences of labels, each a length
     * octet followed by that many octets, terminated by a zero-length label.
     * RFC 1035 section 4.1.4: compression pointers (top 2 bits = 11) refer
     * to a prior occurrence of the same name in the message.
     *
     * @param data the current read position
     * @param original the original message for pointer resolution
     * @return the decoded domain name
     */
    static String decodeName(ByteBuffer data, ByteBuffer original) {
        return decodeName(data, original, new int[2]);
    }

    /**
     * @param state the compression pointers followed and the octets of name
     * collected so far, for the whole name. Both are shared across the
     * recursion: a chain of pointers is one name, and two pointers referring
     * to each other would otherwise never end.
     */
    private static String decodeName(ByteBuffer data, ByteBuffer original, int[] state) {
        StringBuilder name = new StringBuilder();
        int maxJumps = 10;

        while (true) {
            if (!data.hasRemaining()) {
                throw malformedName();
            }
            int len = data.get() & 0xFF;

            if (len == 0) {
                break;
            }

            if ((len & COMPRESSION_MASK) == COMPRESSION_POINTER) {
                // Compression pointer (2 bytes, terminates this name)
                if (!data.hasRemaining()) {
                    throw malformedName();
                }
                int offset = ((len & 0x3F) << 8) | (data.get() & 0xFF);

                if (++state[0] > maxJumps) {
                    throw new IllegalStateException(L10N.getString("err.too_many_compression_pointers"));
                }
                if (offset >= original.limit()) {
                    throw new IllegalStateException(L10N.getString("err.compression_pointer_out_of_range"));
                }

                // Follow pointer in original message
                ByteBuffer pointer = original.duplicate();
                pointer.position(offset);
                String rest = decodeName(pointer, original, state);
                if (name.length() > 0 && !rest.isEmpty()) {
                    name.append('.');
                }
                name.append(rest);
                break;
            }

            // RFC 1035 section 2.3.4: the other top bits are reserved, so a
            // label is at most 63 octets
            if (len > MAX_LABEL_LENGTH || data.remaining() < len) {
                throw malformedName();
            }
            state[1] += 1 + len; // length octet + label data
            if (state[1] + 1 > MAX_NAME_LENGTH) { // and the root label
                throw new IllegalStateException(
                        L10N.getString("err.name_too_long_decode"));
            }
            byte[] label = new byte[len];
            data.get(label);
            if (name.length() > 0) {
                name.append('.');
            }
            name.append(new String(label, StandardCharsets.US_ASCII));
        }

        return name.toString();
    }

    private static IllegalStateException malformedName() {
        return new IllegalStateException(L10N.getString("err.malformed_name"));
    }

    /**
     * Encodes a domain name to DNS wire format.
     * RFC 1035 section 3.1: each label is a length octet followed by that
     * many octets, terminated by a zero-length label.
     * RFC 1035 section 2.3.4: labels are limited to 63 octets, total name
     * to 255 octets.
     *
     * @param name the domain name
     * @return the encoded bytes
     */
    // RFC 1035 section 2.3.4
    private static final int MAX_LABEL_LENGTH = 63;
    private static final int MAX_NAME_LENGTH = 255;

    public static byte[] encodeName(String name) {
        if (name == null || name.isEmpty()) {
            return new byte[] { 0 };
        }

        // Remove trailing dot if present
        if (name.endsWith(".")) {
            name = name.substring(0, name.length() - 1);
        }

        ByteArrayOutputStream out = new ByteArrayOutputStream();

        // Parse labels manually without regex
        int start = 0;
        int len = name.length();
        while (start < len) {
            int dotIndex = name.indexOf('.', start);
            String label;
            if (dotIndex < 0) {
                label = name.substring(start);
                start = len;
            } else {
                label = name.substring(start, dotIndex);
                start = dotIndex + 1;
            }

            byte[] bytes = label.getBytes(StandardCharsets.US_ASCII);
            if (bytes.length > MAX_LABEL_LENGTH) {
                String msg = MessageFormat.format(L10N.getString("err.label_too_long"), label);
                throw new IllegalArgumentException(msg);
            }
            out.write(bytes.length);
            out.write(bytes, 0, bytes.length);
        }
        out.write(0); // Terminating zero

        // RFC 1035 section 2.3.4: total encoded name must not exceed 255 octets
        byte[] encoded = out.toByteArray();
        if (encoded.length > MAX_NAME_LENGTH) {
            String msg = MessageFormat.format(L10N.getString("err.name_too_long"), name);
            throw new IllegalArgumentException(msg);
        }

        return encoded;
    }

    // -- Serialization --

    /**
     * Serializes this message to DNS wire format with name compression.
     * RFC 1035 section 4.1: message consists of header, question, answer,
     * authority, and additional sections serialized sequentially.
     * RFC 1035 section 4.1.4: repeated domain name suffixes are replaced
     * with 2-byte compression pointers to reduce message size.
     *
     * @return the serialized message
     */
    public ByteBuffer serialize() {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        writeWireFormat(new StreamWireSink(out));
        return ByteBuffer.wrap(out.toByteArray());
    }

    /**
     * Returns the on-wire size of this message in bytes, using the same
     * name-compression rules as {@link #serialize()} but without building
     * the encoded message.
     */
    public int wireSize() {
        return writeWireFormat(new CountingWireSink());
    }

    private int writeWireFormat(WireSink out) {
        Map<String, Integer> compressionTable = new HashMap<>();

        writeShort(out, id);
        writeShort(out, flags & ~Z_BITS_MASK);
        writeShort(out, questions.size());
        writeShort(out, answers.size());
        writeShort(out, authorities.size());
        writeShort(out, additionals.size());

        for (DnsQuestion q : questions) {
            writeQuestion(out, q, compressionTable);
        }
        for (DnsResourceRecord rr : answers) {
            writeResourceRecord(out, rr, compressionTable);
        }
        for (DnsResourceRecord rr : authorities) {
            writeResourceRecord(out, rr, compressionTable);
        }
        for (DnsResourceRecord rr : additionals) {
            writeResourceRecord(out, rr, compressionTable);
        }
        return out.size();
    }

    private interface WireSink {
        void write(int b);
        void write(byte[] bytes, int off, int len);
        int size();
    }

    private static final class StreamWireSink implements WireSink {
        private final ByteArrayOutputStream out;

        StreamWireSink(ByteArrayOutputStream out) {
            this.out = out;
        }

        @Override
        public void write(int b) {
            out.write(b);
        }

        @Override
        public void write(byte[] bytes, int off, int len) {
            out.write(bytes, off, len);
        }

        @Override
        public int size() {
            return out.size();
        }
    }

    private static final class CountingWireSink implements WireSink {
        private int size;

        @Override
        public void write(int b) {
            size++;
        }

        @Override
        public void write(byte[] bytes, int off, int len) {
            size += len;
        }

        @Override
        public int size() {
            return size;
        }
    }

    private static void writeShort(WireSink out, int value) {
        out.write((value >> 8) & 0xFF);
        out.write(value & 0xFF);
    }

    private static void writeInt(WireSink out, int value) {
        out.write((value >> 24) & 0xFF);
        out.write((value >> 16) & 0xFF);
        out.write((value >> 8) & 0xFF);
        out.write(value & 0xFF);
    }

    private static void writeQuestion(WireSink out, DnsQuestion q) {
        byte[] name = encodeName(q.getName());
        out.write(name, 0, name.length);
        writeShort(out, q.getType().getValue());
        writeShort(out, questionClassValue(q));
    }

    private static void writeQuestion(WireSink out, DnsQuestion q,
                                       Map<String, Integer> compressionTable) {
        writeNameCompressed(out, q.getName(), compressionTable);
        writeShort(out, q.getType().getValue());
        writeShort(out, questionClassValue(q));
    }

    private static int questionClassValue(DnsQuestion q) {
        int value = q.getDNSClass().getValue();
        if (q.isUnicastResponseRequested()) {
            value |= QU_OR_CACHE_FLUSH_BIT;
        }
        return value;
    }

    private static void writeResourceRecord(WireSink out, DnsResourceRecord rr) {
        byte[] name = encodeName(rr.getName());
        out.write(name, 0, name.length);
        writeShort(out, rr.getRawType());
        writeShort(out, rr.getRawClass());
        writeInt(out, rr.getTTL());
        byte[] rdata = rr.getRData();
        writeShort(out, rdata.length);
        out.write(rdata, 0, rdata.length);
    }

    private static void writeResourceRecord(WireSink out, DnsResourceRecord rr,
                                              Map<String, Integer> compressionTable) {
        writeNameCompressed(out, rr.getName(), compressionTable);
        writeShort(out, rr.getRawType());
        writeShort(out, rr.getRawClass());
        writeInt(out, rr.getTTL());
        byte[] rdata = rr.getRData();
        writeShort(out, rdata.length);
        out.write(rdata, 0, rdata.length);
    }

    /**
     * RFC 1035 section 4.1.4: writes a domain name with compression.
     * For each suffix of the name, checks whether it has already been
     * written. If so, emits a 2-byte pointer (top two bits = 11,
     * remaining 14 bits = offset). Otherwise writes labels and records
     * the offset of each new suffix.
     *
     * <p>Pointers are only valid for offsets &lt; 16384 (14-bit range).
     */
    private static void writeNameCompressed(WireSink out,
                                             String name,
                                             Map<String, Integer> compressionTable) {
        if (name == null || name.isEmpty() || name.equals(".")) {
            out.write(0);
            return;
        }
        // Normalise: remove trailing dot, lowercase for matching
        String work = name;
        if (work.endsWith(".")) {
            work = work.substring(0, work.length() - 1);
        }
        String key = work.toLowerCase();

        Integer ptr = compressionTable.get(key);
        if (ptr != null && ptr < 0x3FFF) {
            // Emit compression pointer
            out.write(0xC0 | ((ptr >> 8) & 0x3F));
            out.write(ptr & 0xFF);
            return;
        }

        // Split into first label and remainder
        String[] labels = work.split("\\.", 2);
        String label = labels[0];

        // Record offset for this suffix before writing
        int offset = out.size();
        if (offset < 0x3FFF) {
            compressionTable.put(key, offset);
        }

        // Write the label
        byte[] labelBytes = label.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        out.write(labelBytes.length);
        out.write(labelBytes, 0, labelBytes.length);

        if (labels.length > 1 && !labels[1].isEmpty()) {
            writeNameCompressed(out, labels[1], compressionTable);
        } else {
            out.write(0);
        }
    }

    // -- EDNS(0) padding (RFC 7830, RFC 9250 section 5.4) --

    // RFC 6891: OPT record overhead = name(1) + type(2) + class(2) + ttl(4) + rdlen(2) = 11
    private static final int OPT_RECORD_OVERHEAD = 11;

    /** RFC 8945: TSIG is the last record and covers the whole message. */
    private static final int TSIG_TYPE = 250;
    // Padding option header: option-code(2) + option-length(2) = 4
    private static final int PADDING_OPTION_OVERHEAD = 4;

    /**
     * Pads a message that already has an OPT record by adding the padding
     * option to it, as only one is allowed (RFC 6891 section 6.1.1).
     *
     * @return the padded message; the message as it is if it is signed
     *         (padding would break the signature) or cannot be read; or null
     *         if it has no OPT record
     */
    private static ByteBuffer padExistingOpt(ByteBuffer serialized, int blockSize) {
        ByteBuffer in = serialized.slice();
        int length = in.remaining();
        int rdLengthAt = -1;
        int rdEnd = -1;
        try {
            int questions = in.getShort(4) & 0xFFFF;
            int records = (in.getShort(6) & 0xFFFF) + (in.getShort(8) & 0xFFFF)
                    + (in.getShort(10) & 0xFFFF);
            int at = 12;
            for (int i = 0; i < questions; i++) {
                at = skipName(in, at) + 4;
            }
            for (int i = 0; i < records; i++) {
                at = skipName(in, at);
                int type = in.getShort(at) & 0xFFFF;
                int end = at + 10 + (in.getShort(at + 8) & 0xFFFF);
                if (type == DnsType.OPT.getValue()) {
                    rdLengthAt = at + 8;
                    rdEnd = end;
                } else if (type == TSIG_TYPE) {
                    return serialized;
                }
                at = end;
            }
        } catch (IndexOutOfBoundsException e) {
            return serialized;
        }
        if (rdEnd < 0) {
            return null;
        }
        if (rdEnd > length) {
            return serialized;
        }
        int padding = (blockSize - ((length + PADDING_OPTION_OVERHEAD) % blockSize)) % blockSize;
        int added = PADDING_OPTION_OVERHEAD + padding;
        ByteBuffer out = ByteBuffer.allocate(length + added);
        ByteBuffer head = in.duplicate();
        head.limit(rdEnd);
        out.put(head);
        out.putShort((short) 12); // padding option, RFC 7830
        out.putShort((short) padding);
        out.position(rdEnd + added); // the padding itself is zeros
        ByteBuffer tail = in.duplicate();
        tail.position(rdEnd);
        out.put(tail);
        out.putShort(rdLengthAt, (short) (out.getShort(rdLengthAt) + added));
        out.flip();
        return out;
    }

    private static int skipName(ByteBuffer in, int at) {
        while (true) {
            int length = in.get(at) & 0xFF;
            if (length == 0) {
                return at + 1;
            }
            if ((length & 0xC0) == 0xC0) {
                return at + 2;
            }
            at += 1 + length;
        }
    }

    /**
     * Adds EDNS(0) padding to a serialized DNS message so that the total
     * message size (excluding the 2-octet TCP/DoQ length prefix) is a
     * multiple of {@code blockSize}.
     * RFC 7830 defines the padding option; RFC 8467 and RFC 9250 section 5.4
     * recommend block-length padding.
     *
     * <p>An OPT pseudo-record with a padding option is appended to the
     * additional section and ARCOUNT is incremented.
     *
     * @param serialized the serialized DNS message
     * @param blockSize the block size to align to (e.g., 128)
     * @return a new buffer with the padded message
     */
    public static ByteBuffer padToBlockSize(ByteBuffer serialized, int blockSize) {
        ByteBuffer joined = padExistingOpt(serialized, blockSize);
        if (joined != null) {
            return joined;
        }
        int msgLen = serialized.remaining();
        int overhead = OPT_RECORD_OVERHEAD + PADDING_OPTION_OVERHEAD;
        int totalWithOpt = msgLen + overhead;
        int paddingNeeded = (blockSize - (totalWithOpt % blockSize)) % blockSize;

        byte[] original = new byte[msgLen];
        int pos = serialized.position();
        serialized.get(original);
        serialized.position(pos);

        byte[] padded = new byte[msgLen + overhead + paddingNeeded];
        System.arraycopy(original, 0, padded, 0, msgLen);

        // Increment ARCOUNT (bytes 10-11)
        int arCount = ((padded[10] & 0xFF) << 8) | (padded[11] & 0xFF);
        arCount++;
        padded[10] = (byte) ((arCount >> 8) & 0xFF);
        padded[11] = (byte) (arCount & 0xFF);

        // Append OPT record at end
        int off = msgLen;
        padded[off] = 0; off++; // root name
        padded[off] = 0; off++; padded[off] = 41; off++; // TYPE = OPT
        padded[off] = 0x10; off++; padded[off] = 0x00; off++; // CLASS = 4096 (UDP payload)
        off += 4; // TTL = 0 (already zero)
        int rdLen = PADDING_OPTION_OVERHEAD + paddingNeeded;
        padded[off] = (byte) ((rdLen >> 8) & 0xFF); off++;
        padded[off] = (byte) (rdLen & 0xFF); off++;
        // Padding option (RFC 7830): option-code 12
        off++; // high byte = 0
        padded[off] = 12; off++;
        padded[off] = (byte) ((paddingNeeded >> 8) & 0xFF); off++;
        padded[off] = (byte) (paddingNeeded & 0xFF);
        // remaining padding bytes are already zero from array initialization

        return ByteBuffer.wrap(padded);
    }

    // -- Factory methods for creating responses --

    /**
     * Creates a response message for this query.
     *
     * @param answers the answer records
     * @return the response message
     */
    public DnsMessage createResponse(List<DnsResourceRecord> answers) {
        List<DnsResourceRecord> emptyList = Collections.emptyList();
        return createResponse(answers, emptyList, emptyList);
    }

    /**
     * Creates a response message for this query.
     * RFC 1035 section 4.1.1: response copies the query ID and questions,
     * sets QR=1, preserves RD from the query, and sets RA if recursion
     * is available.
     *
     * @param answers the answer records
     * @param authorities the authority records
     * @param additionals the additional records
     * @return the response message
     */
    public DnsMessage createResponse(List<DnsResourceRecord> answers,
                                      List<DnsResourceRecord> authorities,
                                      List<DnsResourceRecord> additionals) {
        int responseFlags = FLAG_QR | FLAG_RA | (flags & FLAG_RD);
        return new DnsMessage(id, responseFlags, questions, answers, authorities, additionals);
    }

    /**
     * Creates an error response for this query.
     *
     * @param rcode the response code (e.g., RCODE_NXDOMAIN)
     * @return the error response message
     */
    public DnsMessage createErrorResponse(int rcode) {
        int responseFlags = responseFlagsFromQuery(rcode, false);
        List<DnsResourceRecord> emptyList = Collections.emptyList();
        return new DnsMessage(id, responseFlags, questions, emptyList, emptyList, emptyList);
    }

    /**
     * Creates an authoritative error response, preserving OPCODE from the query.
     */
    public DnsMessage createAuthoritativeErrorResponse(int rcode) {
        int responseFlags = responseFlagsFromQuery(rcode, true);
        List<DnsResourceRecord> emptyList = Collections.emptyList();
        return new DnsMessage(id, responseFlags, questions, emptyList, emptyList, emptyList);
    }

    /**
     * Creates an authoritative response with empty sections, preserving OPCODE.
     */
    public DnsMessage createAuthoritativeEmptyResponse(int rcode) {
        return createAuthoritativeEmptyResponse(rcode, Collections.<DnsResourceRecord>emptyList());
    }

    /**
     * Creates an authoritative response, preserving OPCODE (for NOTIFY/UPDATE).
     */
    public DnsMessage createAuthoritativeEmptyResponse(int rcode,
            List<DnsResourceRecord> additionals) {
        int responseFlags = responseFlagsFromQuery(rcode, true);
        List<DnsResourceRecord> emptyList = Collections.emptyList();
        return new DnsMessage(id, responseFlags, questions, emptyList, emptyList,
                new ArrayList<DnsResourceRecord>(additionals));
    }

    private int responseFlagsFromQuery(int rcode, boolean authoritative) {
        int responseFlags = FLAG_QR | (flags & FLAG_OPCODE_MASK) | (rcode & 0x0F);
        if (authoritative) {
            responseFlags |= FLAG_AA;
        }
        if ((flags & FLAG_RD) != 0) {
            responseFlags |= FLAG_RD | FLAG_RA;
        }
        return responseFlags;
    }

    /**
     * RFC 2136 dynamic update request.
     *
     * @param id message ID
     * @param zoneSection zone to update (typically apex SOA)
     * @param prerequisites prerequisite RRs (authority section)
     * @param updates update RRs (additional section, before TSIG if any)
     */
    public static DnsMessage createDynamicUpdate(int id,
            List<DnsResourceRecord> zoneSection,
            List<DnsResourceRecord> prerequisites,
            List<DnsResourceRecord> updates) {
        int flags = OPCODE_UPDATE << 11;
        return new DnsMessage(id, flags,
                Collections.<DnsQuestion>emptyList(),
                new ArrayList<DnsResourceRecord>(zoneSection),
                new ArrayList<DnsResourceRecord>(prerequisites),
                new ArrayList<DnsResourceRecord>(updates));
    }

    /**
     * RFC 1996 NOTIFY request.
     */
    public static DnsMessage createNotify(int id, String zoneName) {
        int flags = (OPCODE_NOTIFY << 11) | FLAG_AA;
        DnsQuestion question = new DnsQuestion(zoneName, DnsType.SOA, DnsClass.IN);
        return new DnsMessage(id, flags,
                Collections.singletonList(question),
                Collections.<DnsResourceRecord>emptyList(),
                Collections.<DnsResourceRecord>emptyList(),
                Collections.<DnsResourceRecord>emptyList());
    }

    /**
     * Returns true if this message uses RFC 2136 section layout (UPDATE opcode).
     */
    public boolean isDynamicUpdate() {
        return getOpcode() == OPCODE_UPDATE;
    }

    /**
     * RFC 2136 zone section (stored in the answer section).
     */
    public List<DnsResourceRecord> getUpdateZoneSection() {
        return answers;
    }

    /**
     * RFC 2136 prerequisite section (stored in the authority section).
     */
    public List<DnsResourceRecord> getUpdatePrerequisites() {
        return authorities;
    }

    /**
     * RFC 2136 update section (non-TSIG records in the additional section).
     */
    public List<DnsResourceRecord> getUpdateChanges() {
        List<DnsResourceRecord> changes = new ArrayList<DnsResourceRecord>();
        for (int i = 0; i < additionals.size(); i++) {
            DnsResourceRecord rr = additionals.get(i);
            if (rr.getRawType() == DnsType.TSIG.getValue()) {
                continue;
            }
            changes.add(rr);
        }
        return changes;
    }

    /**
     * TSIG on this message, if present (last additional RR).
     */
    public DnsResourceRecord getTsigRecord() {
        for (int i = additionals.size() - 1; i >= 0; i--) {
            DnsResourceRecord rr = additionals.get(i);
            if (rr.getRawType() == DnsType.TSIG.getValue()) {
                return rr;
            }
        }
        return null;
    }

    /**
     * Default EDNS0 UDP payload size (4096 octets).
     * RFC 6891 section 6.2.5: values of less than 512 MUST be treated
     * as equal to 512. 4096 is the common practical default.
     */
    public static final int DEFAULT_EDNS_UDP_SIZE = 4096;

    /**
     * Creates a new query message.
     * RFC 1035 section 4.1.1: queries have QR=0. RD is set to request
     * recursive resolution from the server.
     *
     * @param id the message ID
     * @param name the domain name to query
     * @param type the record type
     * @return the query message
     */
    public static DnsMessage createQuery(int id, String name, DnsType type) {
        DnsQuestion question = new DnsQuestion(name, type, DnsClass.IN);
        List<DnsQuestion> questions = Collections.singletonList(question);
        List<DnsResourceRecord> emptyList = Collections.emptyList();
        return new DnsMessage(id, FLAG_RD, questions, emptyList, emptyList, emptyList);
    }

    /**
     * Creates a new query message with an EDNS0 OPT record.
     * RFC 6891 section 6.1.1: the OPT record is placed in the
     * additional section to signal extended capabilities.
     *
     * @param id the message ID
     * @param name the domain name to query
     * @param type the record type
     * @param additionals the additional section (typically containing an OPT record)
     * @return the query message
     */
    public static DnsMessage createQuery(int id, String name, DnsType type,
                                          List<DnsResourceRecord> additionals) {
        DnsQuestion question = new DnsQuestion(name, type, DnsClass.IN);
        List<DnsQuestion> questions = Collections.singletonList(question);
        List<DnsResourceRecord> emptyList = Collections.emptyList();
        return new DnsMessage(id, FLAG_RD, questions, emptyList, emptyList, additionals);
    }

    @Override
    public String toString() {
        StringBuilder sb = new StringBuilder();
        sb.append("DnsMessage{id=");
        sb.append(id);
        sb.append(", ");
        sb.append(isQuery() ? "QUERY" : "RESPONSE");
        sb.append(", opcode=");
        sb.append(getOpcode());
        if (isResponse()) {
            sb.append(", rcode=");
            sb.append(getRcode());
        }
        sb.append(", flags=");
        if (isAuthoritative()) {
            sb.append("AA ");
        }
        if (isTruncated()) {
            sb.append("TC ");
        }
        if (isRecursionDesired()) {
            sb.append("RD ");
        }
        if (isRecursionAvailable()) {
            sb.append("RA ");
        }
        if (isAuthenticatedData()) {
            sb.append("AD ");
        }
        if (isCheckingDisabled()) {
            sb.append("CD ");
        }

        sb.append(", questions=");
        sb.append(questions.size());
        sb.append(", answers=");
        sb.append(answers.size());
        sb.append(", authorities=");
        sb.append(authorities.size());
        sb.append(", additionals=");
        sb.append(additionals.size());
        sb.append("}");

        return sb.toString();
    }

}
