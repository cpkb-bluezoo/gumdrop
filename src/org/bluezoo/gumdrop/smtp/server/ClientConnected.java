/*
 * ClientConnected.java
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

package org.bluezoo.gumdrop.smtp.server;

import org.bluezoo.gumdrop.Endpoint;

/**
 * Entry point handler for new inbound SMTP sessions (server point of view).
 *
 * <p>This interface is the first stage of the staged SMTP <strong>server</strong>
 * handler pipeline. {@link org.bluezoo.gumdrop.smtp.server.SmtpServer} and
 * {@link org.bluezoo.gumdrop.smtp.server.SmtpServerSessionProvider} mint a fresh
 * implementation per accepted control connection via
 * {@link org.bluezoo.gumdrop.ServerSessionProvider#openSession}.
 *
 * <p>The name {@code ClientConnected} is historical (remote client connected to
 * our server). Prefer thinking in terms of <em>inbound session opened</em>.
 * Stateless protocols (HTTP, DNS) do not use {@link org.bluezoo.gumdrop.ServerSessionProvider}.
 *
 * <p>The staged handler pattern guides implementers through the SMTP protocol
 * by providing type-safe state interfaces at each step. This makes it impossible
 * to perform out-of-order operations - you can only call methods that are valid
 * for the current protocol state.
 * 
 * <p><strong>Example implementation:</strong>
 * <pre>{@code
 * public class MyMailHandler implements ClientConnected, HelloHandler, 
 *                                        MailFromHandler, RecipientHandler {
 *     
 *     public void connected(ConnectedState state, Endpoint endpoint) {
 *         // Accept the connection with a greeting
 *         state.acceptConnection("mail.example.com ESMTP", this);
 *     }
 *     
 *     public void hello(HelloState state, boolean extended, String hostname) {
 *         // Accept the greeting and transition to ready state
 *         state.acceptHello(this);
 *     }
 *     
 *     public void disconnected() {
 *         // Clean up resources
 *     }
 *     
 *     // ... implement other handler methods
 * }
 * }</pre>
 * 
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 * @see org.bluezoo.gumdrop.smtp.server.SmtpServerSessionProvider
 * @see org.bluezoo.gumdrop.ServerSessionProvider
 * @see ConnectedState
 * @see HelloHandler
 * @see <a href="https://www.rfc-editor.org/rfc/rfc5321#section-4.2">RFC 5321 section 4.2</a> (initial connection)
 */
public interface ClientConnected {

    /**
     * Called when a new client connection is established.
     * 
     * <p>This is called immediately after the TCP connection is accepted and
     * any TLS handshake is completed (for implicit TLS connections). The
     * handler should evaluate whether to accept this connection and call
     * the appropriate method on the state interface.
     * 
     * <p>The endpoint provides access to:
     * <ul>
     *   <li>Client and server socket addresses via
     *       {@link Endpoint#getRemoteAddress()} and
     *       {@link Endpoint#getLocalAddress()}</li>
     *   <li>TLS status via {@link Endpoint#isSecure()} and security details
     *       via {@link Endpoint#getSecurityInfo()}</li>
     * </ul>
     * 
     * <p>To accept the connection, call {@code state.acceptConnection()} with
     * a greeting message and the handler for the next state. To reject, call
     * {@code state.rejectConnection()}.
     * 
     * @param state operations available for responding
     * @param endpoint the transport endpoint for this connection
     */
    void connected(ConnectedState state, Endpoint endpoint);

    /**
     * Called when the connection is closed for any reason.
     * 
     * <p>This may be called at any point in the protocol if the client
     * disconnects, the server closes the connection, or an error occurs.
     * Implementations should clean up any per-connection resources.
     */
    void disconnected();

}

