/*
 * Endpoint.java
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

package org.bluezoo.gumdrop;

import java.io.IOException;
import java.net.SocketAddress;
import java.nio.ByteBuffer;

import org.bluezoo.gumdrop.telemetry.TelemetryConfig;
import org.bluezoo.gumdrop.telemetry.Trace;

/**
 * Transport-agnostic connection interface.
 *
 * <p>This is the primary abstraction that protocol handlers interact with.
 * An Endpoint represents a bidirectional data channel -- a TCP connection,
 * a QUIC stream, or a UDP datagram association -- and provides a uniform
 * API regardless of the underlying transport.
 *
 * <p>All data passed through an Endpoint is plaintext. Security (TLS, DTLS,
 * QUIC TLS 1.3) is handled transparently by the transport implementation.
 * Protocol handlers never see ciphertext.
 *
 * <p>Implementations include:
 * <ul>
 * <li>TcpEndpoint -- TCP connections with optional in-tree TLS</li>
 * <li>UdpEndpoint -- UDP datagrams with optional in-tree DTLS</li>
 * <li>QuicStreamEndpoint -- a single QUIC stream (always secure)</li>
 * </ul>
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 * @see ProtocolHandler
 * @see SecurityInfo
 */
public interface Endpoint {

    // -- Data I/O (plaintext always, security is transparent) --

    /**
     * Sends application data to the remote peer.
     * The data is always plaintext; encryption is handled transparently
     * by the transport implementation.
     *
     * @param data the application data to send
     */
    void send(ByteBuffer data);

    /**
     * Sends an unreliable datagram on this endpoint's QUIC connection
     * (RFC 9221). The datagram is not retransmitted if lost, is subject
     * to congestion control, and is delivered at most once.
     *
     * <p>TCP and other non-QUIC transports return {@code false}.
     *
     * @param data the datagram payload; copied, the caller's buffer is
     *             not retained
     * @return true if the datagram was queued, false if this transport
     *         does not support DATAGRAM frames, the peer did not
     *         advertise a non-zero {@code max_datagram_frame_size}, or
     *         the encoded frame exceeds that limit
     */
    default boolean sendDatagram(ByteBuffer data) {
        return false;
    }

    // -- Lifecycle --

    /**
     * Returns whether this endpoint is open and capable of I/O.
     *
     * @return true if the endpoint is open
     */
    boolean isOpen();

    /**
     * Returns whether this endpoint is in the process of closing.
     *
     * @return true if close has been initiated but not yet completed
     */
    boolean isClosing();

    /**
     * Closes this endpoint gracefully.
     * For TLS connections, sends close_notify before closing.
     * For QUIC streams, sends a STREAM frame with the FIN bit.
     *
     * <p>Like {@link #send}, this is a loop-thread operation: all network
     * I/O for an endpoint happens on its own {@link SelectorLoop}. A caller
     * on another thread hands the close to that loop with
     * {@link #execute(Runnable)}. At shutdown the loop closes every endpoint
     * it owns itself.
     */
    void close();

    /**
     * Closes this endpoint once all outbound data already queued for
     * sending (including TLS-protected application data) has been written
     * to the transport, then sends {@code close_notify} for TLS.
     *
     * <p>Plaintext endpoints behave like {@link #close()}. Use this for
     * short TLS uploads where {@link #close()} immediately after
     * {@link #send(ByteBuffer)} could emit {@code close_notify} before
     * the final application-data records are framed.
     */
    default void closeWhenOutboundIdle() {
        close();
    }

    /**
     * Closes this endpoint at once, discarding unsent data. For a peer that
     * has stopped reading, which {@link #close()} would wait on for ever.
     * Call it on the endpoint's own loop.
     */
    default void abort() {
        close();
    }

    // -- Identity --

    /**
     * Returns the local address of this endpoint.
     *
     * @return the local socket address
     */
    SocketAddress getLocalAddress();

    /**
     * Returns the remote address of this endpoint.
     *
     * @return the remote socket address
     */
    SocketAddress getRemoteAddress();

    /**
     * Returns the address of the peer the transport is actually connected
     * to. This differs from {@link #getRemoteAddress()} only when a PROXY
     * protocol header has replaced the remote address with the one a relay
     * asserts; trust decisions (access control, rate limiting, whether a
     * relay may override client details) must use this address, never the
     * asserted one.
     *
     * @return the transport peer address
     */
    default SocketAddress getTransportPeerAddress() {
        return getRemoteAddress();
    }

    /**
     * Returns the TLVs from a PROXY protocol v2 header that preceded this
     * connection, or null if there were none.
     *
     * @return the TLVs, or null
     */
    default ProxyTlvs getProxyTlvs() {
        return null;
    }

    // -- Security (transparent to protocol handlers) --

    /**
     * Returns whether this endpoint is secured by a cryptographic protocol.
     *
     * <p>For TCP, this is true when TLS is active (either from the start
     * or after a STARTTLS upgrade). For QUIC, this always returns true
     * because QUIC mandates TLS 1.3.
     *
     * @return true if the endpoint is secure
     */
    boolean isSecure();

    /**
     * Whether what was received on a secure connection may have been cut
     * short: the peer has not said, with a TLS {@code close_notify}, that it
     * sent all it meant to. A protocol in which the end of the connection
     * marks the end of the data must check this before accepting the data
     * as whole.
     *
     * @return true for a secure connection that has had no
     *         {@code close_notify}; false otherwise
     */
    default boolean isInputTruncated() {
        return false;
    }

    /**
     * Returns security metadata for this endpoint.
     *
     * <p>When {@link #isSecure()} returns true, this provides details about
     * the negotiated cipher suite, protocol version, certificates, and ALPN.
     * When not secure, returns a NullSecurityInfo singleton.
     *
     * @return the security info, never null
     */
    SecurityInfo getSecurityInfo();

    /**
     * Initiates a TLS upgrade on a plaintext connection (STARTTLS).
     *
     * <p>This is only meaningful for TCP endpoints that start in plaintext
     * mode. After the TLS handshake completes, the ProtocolHandler's
     * {@link ProtocolHandler#securityEstablished(SecurityInfo)} method
     * is called.
     *
     * <p>For QUIC endpoints (always secure), this throws
     * {@link UnsupportedOperationException}.
     *
     * @throws IOException if the TLS handshake cannot be initiated
     * @throws UnsupportedOperationException if the transport does not
     *         support TLS upgrades (e.g., QUIC)
     */
    void startTLS() throws IOException;

    // -- Flow control --

    /**
     * Pauses reading from the network for this endpoint.
     *
     * <p>When paused, the transport stops delivering data via
     * {@link ProtocolHandler#receive(ByteBuffer)}.  For TCP, this
     * removes {@code OP_READ} from the selector interest ops, causing
     * TCP flow control to propagate backpressure to the remote peer.
     *
     * <p>Call {@link #resumeRead()} to resume delivery.
     *
     * <p>May be called from any thread.
     *
     * @throws UnsupportedOperationException if the transport does not
     *         support read flow control (e.g., UDP)
     */
    void pauseRead();

    /**
     * Resumes reading from the network after a previous
     * {@link #pauseRead()}.
     *
     * <p>The transport re-enables reading from the network.  Any data
     * that has already arrived at the OS level will be delivered
     * promptly, followed by further data as it arrives.
     *
     * <p>May be called from any thread.
     *
     * @throws UnsupportedOperationException if the transport does not
     *         support read flow control (e.g., UDP)
     */
    void resumeRead();

    /**
     * Registers a one-shot callback invoked when the write buffer has
     * been fully drained by the transport.
     *
     * <p>Only one callback may be registered at a time; setting a new
     * one replaces any previously registered callback.  Pass
     * {@code null} to clear an existing callback.
     *
     * <p>The callback always runs on the endpoint's SelectorLoop
     * thread, making it safe to perform further I/O operations.
     *
     * <p>Typical use: send a chunk of data, then register a callback
     * to send the next chunk when the transport has flushed.
     *
     * @param callback the callback, or null to clear
     * @throws UnsupportedOperationException if the transport does not
     *         support write-ready notification (e.g., UDP)
     */
    void onWriteReady(Runnable callback);

    /**
     * Returns the number of bytes accepted by {@link #send(ByteBuffer)}
     * that the transport is still holding, not yet written to the network.
     * A sender that produces data faster than the peer reads it should
     * stop once this grows and resume from {@link #onWriteReady(Runnable)}:
     * a transport may close a connection whose unsent data passes its
     * ceiling. May be called from any thread.
     *
     * @return the number of unsent bytes held; 0 if none or if the
     *         transport does not hold unsent data
     */
    default int pendingWriteBytes() {
        return 0;
    }

    /**
     * Returns how many bytes the transport has handed to the network so far.
     * With {@link #pendingWriteBytes()}, this tells a peer that is reading
     * slowly from one that has stopped. May be called from any thread.
     *
     * @return the count; 0 if the transport does not hold unsent data
     */
    default long writtenBytes() {
        return 0L;
    }

    // -- Infrastructure --

    /**
     * Returns the SelectorLoop that this endpoint is registered with.
     * All I/O for this endpoint occurs on this loop's thread.
     *
     * @return the selector loop
     */
    SelectorLoop getSelectorLoop();

    /**
     * Dispatches a task to run on this endpoint's SelectorLoop thread.
     * If the caller is already on the SelectorLoop thread, the task
     * runs immediately.  Otherwise it is enqueued and will run on
     * the next selector iteration.
     *
     * @param task the task to execute
     */
    void execute(Runnable task);

    /**
     * Schedules a callback to be executed after the specified delay.
     * The callback runs on this endpoint's SelectorLoop thread,
     * making it safe to perform I/O operations. For a timer on state that
     * is not an endpoint's but belongs to a loop, see
     * {@link SelectorLoop#schedule(long, Runnable)}.
     *
     * @param delayMs delay in milliseconds before the callback executes
     * @param callback the callback to execute
     * @return a handle that can be used to cancel the timer
     */
    TimerHandle scheduleTimer(long delayMs, Runnable callback);

    // -- Idle timeout --

    /**
     * Decides what an idle connection is, and what happens to it. See
     * {@link #setIdleTimeout(long, IdleHandler)}.
     */
    interface IdleHandler {

        /**
         * Whether the connection is quiet for a reason other than the peer:
         * a transfer on another connection, a response that is still being
         * produced. While it is, the connection is not idle, and the time
         * it has been quiet is not counted.
         *
         * @return true if the connection is busy
         */
        boolean isBusy();

        /**
         * Whether data sent to the peer counts as activity. True for a
         * connection that carries a download or a relay; a protocol that
         * must hear from the peer, like MQTT, answers false.
         *
         * @return true if writes to the peer count
         */
        boolean countsWrites();

        /**
         * The connection has been idle for the whole timeout. The idle timer
         * does not run again until {@link #setIdleTimeout(long, IdleHandler)}
         * is called. Close the connection here, or say goodbye first.
         */
        void idleExpired();
    }

    /**
     * Sets how long this connection may sit idle before it is closed, and
     * replaces the idle timeout the listener gave it when it was accepted
     * ({@link Listener#getIdleTimeoutMs()}). Idle means that the peer has
     * sent nothing, and nothing has been sent to it, for the whole timeout
     * (see {@link IdleHandler}). A protocol that needs another timeout at a
     * stage of its own, such as before login or for an MQTT keep-alive, sets
     * it here.
     *
     * <p>The default does nothing: an endpoint that does not carry a stream
     * of its own is not timed out here.
     *
     * @param timeoutMs the timeout in milliseconds, or 0 for none
     * @param handler decides what is idle and what happens when it is, or
     *        null to close the connection when it has been quiet
     */
    default void setIdleTimeout(long timeoutMs, IdleHandler handler) {
    }

    /**
     * Notes activity that the endpoint does not see, so that the connection
     * is not idle: a datagram relayed for a SOCKS client whose TCP
     * connection stays quiet. The default does nothing.
     */
    default void touchIdle() {
    }

    // -- Telemetry --

    /**
     * Returns the trace context for this endpoint.
     *
     * @return the trace, or null if telemetry is disabled
     */
    Trace getTrace();

    /**
     * Sets the trace context for this endpoint.
     *
     * @param trace the trace context
     */
    void setTrace(Trace trace);

    /**
     * Returns the telemetry configuration for this endpoint: where its
     * traces, log events and metrics go. Never null; an endpoint outside
     * any runtime has a configuration whose exporter prints log events
     * through {@code java.util.logging} and takes nothing else.
     *
     * @return the telemetry config
     */
    TelemetryConfig getTelemetryConfig();
}
