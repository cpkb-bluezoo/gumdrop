/*
 * TransportParameters.java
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

package org.bluezoo.gumdrop.quic.packet;

import java.nio.BufferUnderflowException;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;
import java.nio.ByteBuffer;

/**
 * QUIC transport parameters (RFC 9000 section 18), exchanged as a TLS
 * extension (RFC 9001 section 8.2) during the handshake. This is where
 * flow control limits are actually agreed -- without them, neither
 * side knows how much data the other is willing to buffer, so no
 * stream or connection data can be sent at all.
 *
 * <p>Only the parameters needed for basic connection setup, flow
 * control, Retry, and RFC 9221 DATAGRAM support are implemented:
 * connection ID validation
 * ({@code original_destination_connection_id}, {@code initial_source_connection_id},
 * {@code retry_source_connection_id}), idle timeout, the six
 * {@code initial_max_*} flow control limits, {@code max_ack_delay}
 * (defaults to the RFC-specified 25ms when absent, matching an
 * unsent value), and {@code max_datagram_frame_size} (RFC 9221; omitted
 * or 0 means DATAGRAM frames are not supported). {@code ack_delay_exponent}
 * is not sent -- its RFC-specified default (3) applies always, since this
 * endpoint never declares a non-default one. {@code stateless_reset_token}
 * is sent by servers so peers can recognise a stateless reset for the
 * handshake connection ID (RFC 9000 section 10.3). {@code preferred_address}
 * and {@code active_connection_id_limit} are carried too. Unknown
 * parameters received from a peer are ignored, per RFC 9000
 * section 18.1.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 * @see <a href="https://www.rfc-editor.org/rfc/rfc9000#section-18">RFC 9000 section 18</a>
 * @see <a href="https://www.rfc-editor.org/rfc/rfc9221#section-3">RFC 9221 section 3</a>
 */
public final class TransportParameters {

    /** Server-only: the client's original Destination Connection ID (RFC 9000 section 7.3). */
    public static final long ORIGINAL_DESTINATION_CONNECTION_ID = 0x00;
    public static final long MAX_IDLE_TIMEOUT = 0x01;
    /** Server-only: token for the handshake connection ID (RFC 9000 section 18.2). */
    public static final long STATELESS_RESET_TOKEN = 0x02;
    private static final long DISABLE_ACTIVE_MIGRATION = 0x0c;
    private static final long PREFERRED_ADDRESS = 0x0d;
    private static final long ACTIVE_CONNECTION_ID_LIMIT = 0x0e;
    public static final long MAX_UDP_PAYLOAD_SIZE = 0x03;
    public static final long INITIAL_MAX_DATA = 0x04;
    public static final long INITIAL_MAX_STREAM_DATA_BIDI_LOCAL = 0x05;
    public static final long INITIAL_MAX_STREAM_DATA_BIDI_REMOTE = 0x06;
    public static final long INITIAL_MAX_STREAM_DATA_UNI = 0x07;
    public static final long INITIAL_MAX_STREAMS_BIDI = 0x08;
    public static final long INITIAL_MAX_STREAMS_UNI = 0x09;
    public static final long ACK_DELAY_EXPONENT = 0x0a;
    public static final long MAX_ACK_DELAY = 0x0b;
    /** The sender's own connection ID from its first Initial packet (RFC 9000 section 7.3). */
    public static final long INITIAL_SOURCE_CONNECTION_ID = 0x0f;
    /** Server-only: the Source Connection ID from a Retry packet this handshake used (RFC 9000 section 7.3). */
    public static final long RETRY_SOURCE_CONNECTION_ID = 0x10;
    /** RFC 9221 section 3: maximum DATAGRAM frame size this endpoint will receive. Absent or 0 means DATAGRAM is not supported. */
    public static final long MAX_DATAGRAM_FRAME_SIZE = 0x20;
    /** draft-ietf-quic-ack-frequency section 3: the smallest max ack delay, in microseconds, this endpoint will accept in an ACK_FREQUENCY frame. */
    public static final long MIN_ACK_DELAY = AckFrequencyDraft.TRANSPORT_PARAMETER_MIN_ACK_DELAY;
    /** RFC 9368 section 3: the Chosen Version and Available Versions used to prevent version downgrade. */
    public static final long VERSION_INFORMATION = 0x11;

    /** RFC 9000 section 18.2: default when max_udp_payload_size is absent. */
    public static final long DEFAULT_MAX_UDP_PAYLOAD_SIZE = 65527;
    /** RFC 9000 section 18.2: default when ack_delay_exponent is absent. */
    public static final long DEFAULT_ACK_DELAY_EXPONENT = 3;
    /** RFC 9000 section 18.2: default when max_ack_delay is absent. */
    public static final long DEFAULT_MAX_ACK_DELAY = 25;

    private byte[] originalDestinationConnectionId;
    private long maxIdleTimeout;
    private long maxUdpPayloadSize = DEFAULT_MAX_UDP_PAYLOAD_SIZE;
    private long maxAckDelay = DEFAULT_MAX_ACK_DELAY;
    private long ackDelayExponent = DEFAULT_ACK_DELAY_EXPONENT;
    private long initialMaxData;
    private long initialMaxStreamDataBidiLocal;
    private long initialMaxStreamDataBidiRemote;
    private long initialMaxStreamDataUni;
    private long initialMaxStreamsBidi;
    private long initialMaxStreamsUni;
    private byte[] initialSourceConnectionId;
    private byte[] retrySourceConnectionId;
    private byte[] statelessResetToken;
    
    // RFC 9000 section 18.2 preferred_address (servers only).
    private InetSocketAddress preferredAddressIpv4;
    private InetSocketAddress preferredAddressIpv6;
    private byte[] preferredAddressConnectionId;
    private byte[] preferredAddressResetToken;
    private long maxDatagramFrameSize;
    private boolean disableActiveMigration;
    // microseconds; negative when the parameter is absent
    private long minAckDelay = -1;
    /** RFC 9000 section 18.2: how many connection IDs the sender keeps for its peer; 2 when absent. */
    public static final long DEFAULT_ACTIVE_CONNECTION_ID_LIMIT = 2;
    private long activeConnectionIdLimit = DEFAULT_ACTIVE_CONNECTION_ID_LIMIT;
    private int versionInformationChosen;
    private int[] versionInformationAvailable;
    private boolean versionInformationMalformed;

    /**
     * Returns whether the min_ack_delay parameter is present, meaning the
     * endpoint accepts ACK_FREQUENCY frames.
     *
     * @return true if present
     */
    public boolean hasMinAckDelay() {
        return minAckDelay >= 0;
    }

    /**
     * Returns min_ack_delay in microseconds.
     *
     * @return the value, or a negative number if the parameter is absent
     */
    public long getMinAckDelay() {
        return minAckDelay;
    }

    /**
     * Sets min_ack_delay.
     *
     * @param microseconds the value in microseconds
     */
    public void setMinAckDelay(long microseconds) {
        this.minAckDelay = microseconds;
    }

    /**
     * Returns a copy of these parameters without min_ack_delay, for
     * remembering alongside a session ticket: the draft forbids using a
     * peer's value on a later connection.
     *
     * @return the copy
     */
    public TransportParameters copyWithoutMinAckDelay() {
        TransportParameters c = new TransportParameters();
        c.originalDestinationConnectionId = originalDestinationConnectionId;
        c.maxIdleTimeout = maxIdleTimeout;
        c.maxUdpPayloadSize = maxUdpPayloadSize;
        c.maxAckDelay = maxAckDelay;
        c.ackDelayExponent = ackDelayExponent;
        c.initialMaxData = initialMaxData;
        c.initialMaxStreamDataBidiLocal = initialMaxStreamDataBidiLocal;
        c.initialMaxStreamDataBidiRemote = initialMaxStreamDataBidiRemote;
        c.initialMaxStreamDataUni = initialMaxStreamDataUni;
        c.initialMaxStreamsBidi = initialMaxStreamsBidi;
        c.initialMaxStreamsUni = initialMaxStreamsUni;
        c.initialSourceConnectionId = initialSourceConnectionId;
        c.retrySourceConnectionId = retrySourceConnectionId;
        c.statelessResetToken = statelessResetToken;
        c.preferredAddressIpv4 = preferredAddressIpv4;
        c.preferredAddressIpv6 = preferredAddressIpv6;
        c.preferredAddressConnectionId = preferredAddressConnectionId;
        c.preferredAddressResetToken = preferredAddressResetToken;
        c.maxDatagramFrameSize = maxDatagramFrameSize;
        c.disableActiveMigration = disableActiveMigration;
        c.activeConnectionIdLimit = activeConnectionIdLimit;
        c.versionInformationChosen = versionInformationChosen;
        c.versionInformationAvailable = versionInformationAvailable;
        c.versionInformationMalformed = versionInformationMalformed;
        return c;
    }

    public byte[] getOriginalDestinationConnectionId() {
        return originalDestinationConnectionId;
    }

    public void setOriginalDestinationConnectionId(byte[] originalDestinationConnectionId) {
        this.originalDestinationConnectionId = originalDestinationConnectionId;
    }

    public long getMaxIdleTimeout() {
        return maxIdleTimeout;
    }

    public void setMaxIdleTimeout(long maxIdleTimeout) {
        this.maxIdleTimeout = maxIdleTimeout;
    }

    public long getMaxUdpPayloadSize() {
        return maxUdpPayloadSize;
    }

    public void setMaxUdpPayloadSize(long maxUdpPayloadSize) {
        this.maxUdpPayloadSize = maxUdpPayloadSize;
    }

    /**
     * Returns this endpoint's {@code max_ack_delay} (RFC 9000 section
     * 18.2): the maximum amount of time, in milliseconds, by which it
     * intends to delay sending acknowledgments. Defaults to
     * {@link #DEFAULT_MAX_ACK_DELAY} when never set, matching the RFC's
     * own default for when the parameter is absent.
     *
     * @return the max ack delay, in milliseconds
     */
    public long getAckDelayExponent() {
        return ackDelayExponent;
    }

    public void setAckDelayExponent(long ackDelayExponent) {
        this.ackDelayExponent = ackDelayExponent;
    }

    public long getMaxAckDelay() {
        return maxAckDelay;
    }

    /**
     * Returns the {@code active_connection_id_limit}: how many connection
     * IDs the sender of these parameters will keep for its peer.
     *
     * @return the limit, 2 when the parameter was absent
     */
    public long getActiveConnectionIdLimit() {
        return activeConnectionIdLimit;
    }

    public void setActiveConnectionIdLimit(long activeConnectionIdLimit) {
        this.activeConnectionIdLimit = activeConnectionIdLimit;
    }

    public void setMaxAckDelay(long maxAckDelay) {
        this.maxAckDelay = maxAckDelay;
    }

    public long getInitialMaxData() {
        return initialMaxData;
    }

    public void setInitialMaxData(long initialMaxData) {
        this.initialMaxData = initialMaxData;
    }

    public long getInitialMaxStreamDataBidiLocal() {
        return initialMaxStreamDataBidiLocal;
    }

    public void setInitialMaxStreamDataBidiLocal(long initialMaxStreamDataBidiLocal) {
        this.initialMaxStreamDataBidiLocal = initialMaxStreamDataBidiLocal;
    }

    public long getInitialMaxStreamDataBidiRemote() {
        return initialMaxStreamDataBidiRemote;
    }

    public void setInitialMaxStreamDataBidiRemote(long initialMaxStreamDataBidiRemote) {
        this.initialMaxStreamDataBidiRemote = initialMaxStreamDataBidiRemote;
    }

    public long getInitialMaxStreamDataUni() {
        return initialMaxStreamDataUni;
    }

    public void setInitialMaxStreamDataUni(long initialMaxStreamDataUni) {
        this.initialMaxStreamDataUni = initialMaxStreamDataUni;
    }

    public long getInitialMaxStreamsBidi() {
        return initialMaxStreamsBidi;
    }

    public void setInitialMaxStreamsBidi(long initialMaxStreamsBidi) {
        this.initialMaxStreamsBidi = initialMaxStreamsBidi;
    }

    public long getInitialMaxStreamsUni() {
        return initialMaxStreamsUni;
    }

    public void setInitialMaxStreamsUni(long initialMaxStreamsUni) {
        this.initialMaxStreamsUni = initialMaxStreamsUni;
    }

    public byte[] getInitialSourceConnectionId() {
        return initialSourceConnectionId;
    }

    public void setInitialSourceConnectionId(byte[] initialSourceConnectionId) {
        this.initialSourceConnectionId = initialSourceConnectionId;
    }

    public byte[] getRetrySourceConnectionId() {
        return retrySourceConnectionId;
    }

    public void setRetrySourceConnectionId(byte[] retrySourceConnectionId) {
        this.retrySourceConnectionId = retrySourceConnectionId;
    }

    /**
     * Returns the stateless reset token for the handshake connection ID,
     * or {@code null} if none was sent (client endpoints never send this).
     *
     * @return the 16-byte token, or {@code null}
     */
    public byte[] getStatelessResetToken() {
        return statelessResetToken;
    }

    /**
     * Sets the stateless reset token (server-only transport parameter).
     *
     * @param statelessResetToken the 16-byte token
     */
    public void setStatelessResetToken(byte[] statelessResetToken) {
        this.statelessResetToken = statelessResetToken;
    }

    /**
     * Returns whether {@code disable_active_migration} is present (RFC 9000
     * section 18.2).
     *
     * @return true if the sender does not want its peer to migrate
     */
    public boolean isDisableActiveMigration() {
        return disableActiveMigration;
    }

    /**
     * Sets whether to send {@code disable_active_migration}.
     *
     * @param disableActiveMigration true to ask the peer not to migrate
     */
    public void setDisableActiveMigration(boolean disableActiveMigration) {
        this.disableActiveMigration = disableActiveMigration;
    }

    /**
     * Returns {@code max_datagram_frame_size} (RFC 9221 section 3): the
     * maximum size of a DATAGRAM frame, including type and Length
     * fields, this endpoint is willing to receive. Zero (the default
     * when the parameter is absent) means DATAGRAM frames are not
     * supported.
     *
     * @return the limit in bytes, or 0 if DATAGRAM is not supported
     */
    public long getMaxDatagramFrameSize() {
        return maxDatagramFrameSize;
    }

    /**
     * Sets {@code max_datagram_frame_size} (RFC 9221 section 3). A value
     * of 0 (the default) omits the parameter from {@link #encode},
     * matching an endpoint that does not support DATAGRAM frames.
     *
     * @param maxDatagramFrameSize the limit in bytes, including type
     *                             and Length fields
     */
    public void setMaxDatagramFrameSize(long maxDatagramFrameSize) {
        this.maxDatagramFrameSize = maxDatagramFrameSize;
    }

    /**
     * Sets {@code version_information} (RFC 9368 section 3).
     *
     * @param chosen the Chosen Version
     * @param available the Available Versions: for a client, the versions
     *        its first flight is compatible with in descending preference;
     *        for a server, its fully deployed versions
     */
    public void setVersionInformation(int chosen, int[] available) {
        this.versionInformationChosen = chosen;
        this.versionInformationAvailable = available.clone();
    }

    /**
     * Returns whether a well-formed {@code version_information} parameter
     * is present.
     *
     * @return true if present
     */
    public boolean hasVersionInformation() {
        return versionInformationAvailable != null;
    }

    /**
     * Returns the Chosen Version of {@code version_information}.
     *
     * @return the version, meaningful only if {@link #hasVersionInformation}
     */
    public int getVersionInformationChosen() {
        return versionInformationChosen;
    }

    /**
     * Returns the Available Versions of {@code version_information}.
     *
     * @return a copy of the list, or {@code null} if absent
     */
    public int[] getVersionInformationAvailable() {
        return versionInformationAvailable == null ? null : versionInformationAvailable.clone();
    }

    /**
     * Returns whether a received {@code version_information} parameter
     * failed to parse (RFC 9368 section 4): shorter than four bytes,
     * length not divisible by four, or a zero version. The connection
     * must then be closed with TRANSPORT_PARAMETER_ERROR.
     *
     * @return true if malformed
     */
    public boolean isVersionInformationMalformed() {
        return versionInformationMalformed;
    }

    /**
     * Sets the server's {@code preferred_address} (RFC 9000 section 18.2):
     * where it would rather the client sent after the handshake, with the
     * connection ID (sequence number 1) and stateless reset token the
     * client uses there. Either address may be null.
     *
     * @param ipv4 the IPv4 address and port, or null
     * @param ipv6 the IPv6 address and port, or null
     * @param connectionId the connection ID, 1 to 20 bytes
     * @param statelessResetToken its 16-byte stateless reset token
     */
    public void setPreferredAddress(InetSocketAddress ipv4, InetSocketAddress ipv6, byte[] connectionId,
            byte[] statelessResetToken) {
        if (ipv4 == null && ipv6 == null) {
            throw new IllegalArgumentException("preferred_address needs at least one address");
        }
        if (ipv4 != null && !(ipv4.getAddress() instanceof Inet4Address)) {
            throw new IllegalArgumentException("not an IPv4 address: " + ipv4);
        }
        if (ipv6 != null && !(ipv6.getAddress() instanceof Inet6Address)) {
            throw new IllegalArgumentException("not an IPv6 address: " + ipv6);
        }
        if (connectionId == null || connectionId.length < 1 || connectionId.length > 20) {
            throw new IllegalArgumentException("preferred_address connection ID must be 1 to 20 bytes");
        }
        if (statelessResetToken == null || statelessResetToken.length != 16) {
            throw new IllegalArgumentException("stateless reset token must be 16 bytes");
        }
        this.preferredAddressIpv4 = ipv4;
        this.preferredAddressIpv6 = ipv6;
        this.preferredAddressConnectionId = connectionId.clone();
        this.preferredAddressResetToken = statelessResetToken.clone();
    }

    /** Whether a {@code preferred_address} is present. */
    public boolean hasPreferredAddress() {
        return preferredAddressConnectionId != null;
    }

    /** The preferred IPv4 address and port, or null if none was given. */
    public InetSocketAddress getPreferredAddressIpv4() {
        return preferredAddressIpv4;
    }

    /** The preferred IPv6 address and port, or null if none was given. */
    public InetSocketAddress getPreferredAddressIpv6() {
        return preferredAddressIpv6;
    }

    /** The connection ID to use at the preferred address, or null. */
    public byte[] getPreferredAddressConnectionId() {
        return preferredAddressConnectionId == null ? null : preferredAddressConnectionId.clone();
    }

    /** The stateless reset token of that connection ID, or null. */
    public byte[] getPreferredAddressResetToken() {
        return preferredAddressResetToken == null ? null : preferredAddressResetToken.clone();
    }

    private int preferredAddressLength() {
        return 4 + 2 + 16 + 2 + 1 + preferredAddressConnectionId.length + 16;
    }

    /**
     * Encodes these parameters as the transport-parameters TLV list
     * (RFC 9000 section 18.1) -- the extension_data of the
     * quic_transport_parameters TLS extension (RFC 9001 section 8.2),
     * without that extension's own type/length wrapper.
     *
     * @return the encoded parameter list
     */
    public byte[] encode() {
        int size = 0;
        size += entryLength(MAX_IDLE_TIMEOUT, varIntValueLength(maxIdleTimeout));
        size += entryLength(MAX_UDP_PAYLOAD_SIZE, varIntValueLength(maxUdpPayloadSize));
        size += entryLength(INITIAL_MAX_DATA, varIntValueLength(initialMaxData));
        size += entryLength(INITIAL_MAX_STREAM_DATA_BIDI_LOCAL, varIntValueLength(initialMaxStreamDataBidiLocal));
        size += entryLength(INITIAL_MAX_STREAM_DATA_BIDI_REMOTE, varIntValueLength(initialMaxStreamDataBidiRemote));
        size += entryLength(INITIAL_MAX_STREAM_DATA_UNI, varIntValueLength(initialMaxStreamDataUni));
        size += entryLength(INITIAL_MAX_STREAMS_BIDI, varIntValueLength(initialMaxStreamsBidi));
        size += entryLength(INITIAL_MAX_STREAMS_UNI, varIntValueLength(initialMaxStreamsUni));
        size += entryLength(MAX_ACK_DELAY, varIntValueLength(maxAckDelay));
        if (ackDelayExponent != DEFAULT_ACK_DELAY_EXPONENT) {
            size += entryLength(ACK_DELAY_EXPONENT, varIntValueLength(ackDelayExponent));
        }
        if (initialSourceConnectionId != null) {
            size += entryLength(INITIAL_SOURCE_CONNECTION_ID, initialSourceConnectionId.length);
        }
        if (originalDestinationConnectionId != null) {
            size += entryLength(ORIGINAL_DESTINATION_CONNECTION_ID, originalDestinationConnectionId.length);
        }
        if (retrySourceConnectionId != null) {
            size += entryLength(RETRY_SOURCE_CONNECTION_ID, retrySourceConnectionId.length);
        }
        if (statelessResetToken != null) {
            size += entryLength(STATELESS_RESET_TOKEN, statelessResetToken.length);
        }
        if (disableActiveMigration) {
            size += entryLength(DISABLE_ACTIVE_MIGRATION, 0);
        }
        if (preferredAddressConnectionId != null) {
            size += entryLength(PREFERRED_ADDRESS, preferredAddressLength());
        }
        if (maxDatagramFrameSize > 0) {
            size += entryLength(MAX_DATAGRAM_FRAME_SIZE, varIntValueLength(maxDatagramFrameSize));
        }
        if (versionInformationAvailable != null) {
            size += entryLength(VERSION_INFORMATION, 4 + 4 * versionInformationAvailable.length);
        }
        if (activeConnectionIdLimit != DEFAULT_ACTIVE_CONNECTION_ID_LIMIT) {
            size += entryLength(ACTIVE_CONNECTION_ID_LIMIT, varIntValueLength(activeConnectionIdLimit));
        }
        if (minAckDelay >= 0) {
            size += entryLength(MIN_ACK_DELAY, varIntValueLength(minAckDelay));
        }

        ByteBuffer buf = ByteBuffer.allocate(size);
        writeVarIntParam(buf, MAX_IDLE_TIMEOUT, maxIdleTimeout);
        writeVarIntParam(buf, MAX_UDP_PAYLOAD_SIZE, maxUdpPayloadSize);
        writeVarIntParam(buf, INITIAL_MAX_DATA, initialMaxData);
        writeVarIntParam(buf, INITIAL_MAX_STREAM_DATA_BIDI_LOCAL, initialMaxStreamDataBidiLocal);
        writeVarIntParam(buf, INITIAL_MAX_STREAM_DATA_BIDI_REMOTE, initialMaxStreamDataBidiRemote);
        writeVarIntParam(buf, INITIAL_MAX_STREAM_DATA_UNI, initialMaxStreamDataUni);
        writeVarIntParam(buf, INITIAL_MAX_STREAMS_BIDI, initialMaxStreamsBidi);
        writeVarIntParam(buf, INITIAL_MAX_STREAMS_UNI, initialMaxStreamsUni);
        writeVarIntParam(buf, MAX_ACK_DELAY, maxAckDelay);
        if (ackDelayExponent != DEFAULT_ACK_DELAY_EXPONENT) {
            writeVarIntParam(buf, ACK_DELAY_EXPONENT, ackDelayExponent);
        }
        if (initialSourceConnectionId != null) {
            writeBytesParam(buf, INITIAL_SOURCE_CONNECTION_ID, initialSourceConnectionId);
        }
        if (originalDestinationConnectionId != null) {
            writeBytesParam(buf, ORIGINAL_DESTINATION_CONNECTION_ID, originalDestinationConnectionId);
        }
        if (retrySourceConnectionId != null) {
            writeBytesParam(buf, RETRY_SOURCE_CONNECTION_ID, retrySourceConnectionId);
        }
        if (statelessResetToken != null) {
            writeBytesParam(buf, STATELESS_RESET_TOKEN, statelessResetToken);
        }
        if (disableActiveMigration) {
            writeBytesParam(buf, DISABLE_ACTIVE_MIGRATION, new byte[0]);
        }
        if (preferredAddressConnectionId != null) {
            VarInt.encode(PREFERRED_ADDRESS, buf);
            VarInt.encode(preferredAddressLength(), buf);
            writeAddress(buf, preferredAddressIpv4, 4);
            writeAddress(buf, preferredAddressIpv6, 16);
            buf.put((byte) preferredAddressConnectionId.length);
            buf.put(preferredAddressConnectionId);
            buf.put(preferredAddressResetToken);
        }
        if (maxDatagramFrameSize > 0) {
            writeVarIntParam(buf, MAX_DATAGRAM_FRAME_SIZE, maxDatagramFrameSize);
        }
        if (versionInformationAvailable != null) {
            VarInt.encode(VERSION_INFORMATION, buf);
            VarInt.encode(4 + 4 * versionInformationAvailable.length, buf);
            buf.putInt(versionInformationChosen);
            for (int i = 0; i < versionInformationAvailable.length; i++) {
                buf.putInt(versionInformationAvailable[i]);
            }
        }
        if (activeConnectionIdLimit != DEFAULT_ACTIVE_CONNECTION_ID_LIMIT) {
            writeVarIntParam(buf, ACTIVE_CONNECTION_ID_LIMIT, activeConnectionIdLimit);
        }
        if (minAckDelay >= 0) {
            writeVarIntParam(buf, MIN_ACK_DELAY, minAckDelay);
        }
        return buf.array();
    }

    // RFC 9368 section 4: a malformed value is recorded, not thrown, so the
    // connection can close with the transport error the RFC prescribes.
    // An absent address is all zero bytes with port 0 (RFC 9000 section 18.2).
    private static void writeAddress(ByteBuffer buf, InetSocketAddress address, int addressLength) {
        if (address == null) {
            buf.put(new byte[addressLength]);
            buf.putShort((short) 0);
        } else {
            buf.put(address.getAddress().getAddress());
            buf.putShort((short) address.getPort());
        }
    }

    private static InetSocketAddress readAddress(ByteBuffer buf, int addressLength) {
        byte[] address = new byte[addressLength];
        buf.get(address);
        int port = buf.getShort() & 0xffff;
        boolean allZero = port == 0;
        for (int i = 0; allZero && i < address.length; i++) {
            allZero = address[i] == 0;
        }
        if (allZero) {
            return null;
        }
        try {
            return new InetSocketAddress(InetAddress.getByAddress(address), port);
        } catch (UnknownHostException e) {
            throw new IllegalArgumentException("Malformed preferred_address", e);
        }
    }

    private void decodePreferredAddress(ByteBuffer buf, int length) {
        if (length < 4 + 2 + 16 + 2 + 1 + 16) {
            throw new IllegalArgumentException("Malformed transport parameters: preferred_address too short");
        }
        InetSocketAddress ipv4 = readAddress(buf, 4);
        InetSocketAddress ipv6 = readAddress(buf, 16);
        int connectionIdLength = buf.get() & 0xff;
        if (connectionIdLength < 1 || connectionIdLength > 20
                || length != 4 + 2 + 16 + 2 + 1 + connectionIdLength + 16) {
            throw new IllegalArgumentException("Malformed transport parameters: preferred_address connection ID");
        }
        if (ipv4 == null && ipv6 == null) {
            throw new IllegalArgumentException("Malformed transport parameters: preferred_address has no address");
        }
        byte[] connectionId = new byte[connectionIdLength];
        buf.get(connectionId);
        byte[] token = new byte[16];
        buf.get(token);
        preferredAddressIpv4 = ipv4;
        preferredAddressIpv6 = ipv6;
        preferredAddressConnectionId = connectionId;
        preferredAddressResetToken = token;
    }

    private void decodeVersionInformation(ByteBuffer buf, int length) {
        if (length < 4 || length % 4 != 0) {
            versionInformationMalformed = true;
            return;
        }
        int chosen = buf.getInt();
        int[] available = new int[(length - 4) / 4];
        boolean valid = chosen != 0;
        for (int i = 0; i < available.length; i++) {
            available[i] = buf.getInt();
            valid &= available[i] != 0;
        }
        if (!valid) {
            versionInformationMalformed = true;
            return;
        }
        versionInformationChosen = chosen;
        versionInformationAvailable = available;
    }

    private static int varIntValueLength(long value) {
        return VarInt.encodedLength(value);
    }

    private static int entryLength(long id, int valueLength) {
        return VarInt.encodedLength(id) + VarInt.encodedLength(valueLength) + valueLength;
    }

    private static void writeVarIntParam(ByteBuffer buf, long id, long value) {
        int valueLength = VarInt.encodedLength(value);
        VarInt.encode(id, buf);
        VarInt.encode(valueLength, buf);
        VarInt.encode(value, buf);
    }

    private static void writeBytesParam(ByteBuffer buf, long id, byte[] value) {
        VarInt.encode(id, buf);
        VarInt.encode(value.length, buf);
        buf.put(value);
    }

    /**
     * Decodes a transport-parameters TLV list.
     *
     * @param buf the buffer to decode from, positioned at the start of
     *            the list, consumed fully on return
     * @return the decoded parameters
     * @throws IllegalArgumentException if the list is truncated or a
     *         length field is inconsistent with the bytes present
     */
    public static TransportParameters decode(ByteBuffer buf) {
        try {
            return decodeList(buf);
        } catch (BufferUnderflowException | IndexOutOfBoundsException | NegativeArraySizeException e) {
            // VarInt.decode() and ByteBuffer.get() assume the bytes are
            // there; truncated peer input must surface as one malformed
            // error, not as whichever runtime exception fell out
            throw new IllegalArgumentException("Malformed transport parameters", e);
        }
    }

    private static TransportParameters decodeList(ByteBuffer buf) {
        TransportParameters params = new TransportParameters();
        while (buf.hasRemaining()) {
            long id = VarInt.decode(buf);
            long declared = VarInt.decode(buf);
            if (declared > buf.remaining()) {
                throw new IllegalArgumentException("Malformed transport parameters: length "
                        + declared + " exceeds the " + buf.remaining() + " bytes present");
            }
            int length = (int) declared;
            int valueStart = buf.position();

            if (id == MAX_IDLE_TIMEOUT) {
                params.maxIdleTimeout = VarInt.decode(buf);
            } else if (id == MAX_UDP_PAYLOAD_SIZE) {
                params.maxUdpPayloadSize = VarInt.decode(buf);
            } else if (id == INITIAL_MAX_DATA) {
                params.initialMaxData = VarInt.decode(buf);
            } else if (id == INITIAL_MAX_STREAM_DATA_BIDI_LOCAL) {
                params.initialMaxStreamDataBidiLocal = VarInt.decode(buf);
            } else if (id == INITIAL_MAX_STREAM_DATA_BIDI_REMOTE) {
                params.initialMaxStreamDataBidiRemote = VarInt.decode(buf);
            } else if (id == INITIAL_MAX_STREAM_DATA_UNI) {
                params.initialMaxStreamDataUni = VarInt.decode(buf);
            } else if (id == INITIAL_MAX_STREAMS_BIDI) {
                params.initialMaxStreamsBidi = VarInt.decode(buf);
            } else if (id == INITIAL_MAX_STREAMS_UNI) {
                params.initialMaxStreamsUni = VarInt.decode(buf);
            } else if (id == ACK_DELAY_EXPONENT) {
                params.ackDelayExponent = VarInt.decode(buf);
            } else if (id == MAX_ACK_DELAY) {
                params.maxAckDelay = VarInt.decode(buf);
            } else if (id == INITIAL_SOURCE_CONNECTION_ID) {
                params.initialSourceConnectionId = new byte[length];
                buf.get(params.initialSourceConnectionId);
            } else if (id == ORIGINAL_DESTINATION_CONNECTION_ID) {
                params.originalDestinationConnectionId = new byte[length];
                buf.get(params.originalDestinationConnectionId);
            } else if (id == RETRY_SOURCE_CONNECTION_ID) {
                params.retrySourceConnectionId = new byte[length];
                buf.get(params.retrySourceConnectionId);
            } else if (id == STATELESS_RESET_TOKEN) {
                params.statelessResetToken = new byte[length];
                buf.get(params.statelessResetToken);
            } else if (id == DISABLE_ACTIVE_MIGRATION) {
                if (length != 0) {
                    throw new IllegalArgumentException(
                            "Malformed transport parameters: disable_active_migration has a value");
                }
                params.disableActiveMigration = true;
            } else if (id == PREFERRED_ADDRESS) {
                params.decodePreferredAddress(buf, length);
            } else if (id == MAX_DATAGRAM_FRAME_SIZE) {
                params.maxDatagramFrameSize = VarInt.decode(buf);
            } else if (id == VERSION_INFORMATION) {
                params.decodeVersionInformation(buf, length);
            } else if (id == ACTIVE_CONNECTION_ID_LIMIT) {
                params.activeConnectionIdLimit = VarInt.decode(buf);
            } else if (id == MIN_ACK_DELAY) {
                params.minAckDelay = VarInt.decode(buf);
            }
            // RFC 9000 section 18.1: ignore parameters we don't understand.

            buf.position(valueStart + length);
        }
        return params;
    }
}
