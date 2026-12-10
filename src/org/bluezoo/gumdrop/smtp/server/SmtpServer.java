/*
 * SmtpServer.java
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

package org.bluezoo.gumdrop.smtp.server;

import org.bluezoo.gumdrop.smtp.SmtpListener;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.ResourceBundle;
import java.util.function.Supplier;

import org.bluezoo.gumdrop.Gumdrop;
import org.bluezoo.gumdrop.Listener;
import org.bluezoo.gumdrop.Server;
import org.bluezoo.gumdrop.TcpListener;
import org.bluezoo.gumdrop.auth.Realm;
import org.bluezoo.gumdrop.mailbox.MailboxFactory;
import org.bluezoo.gumdrop.telemetry.TelemetryConfig;
import org.bluezoo.gumdrop.telemetry.EventLogger;

/**
 * Abstract base for SMTP protocol servers.
 *
 * <p>An {@code SmtpServer} defines the application logic for handling
 * SMTP connections. It implements {@link SmtpServerSessionProvider}:
 * {@link #openSession(TcpListener)} returns the staged handler pipeline for
 * each new control connection.
 *
 * <p>Stateless protocols (HTTP, DNS) do not use {@link
 * org.bluezoo.gumdrop.ServerSessionProvider}; they compose with request or
 * query handlers instead — see {@code web/configuration.html}.
 *
 * <p>New applications should use {@link #compose()} rather than subclassing
 * {@code SmtpServer} or configuring XML services.
 *
 * <h2>Composition Example</h2>
 * <pre>{@code
 * SmtpServer server = SmtpServer.compose()
 *         .listener(new SmtpListener().port(2525).bindWildcard())
 *         .sessionPerConnection(new Supplier&lt;ClientConnected&gt;() {
 *             public ClientConnected get() { return new MyMailHandler(); }
 *         })
 *         .server();
 * gumdrop.addServer(server);
 * }</pre>
 *
 * <p>Service-level configuration (realm, mailbox factory, message
 * limits, authentication requirements) is pushed into each listener
 * during {@link #start()} so that the existing endpoint handlers
 * continue to read configuration from the endpoint.
 *
 * <h2>Configuration Example</h2>
 * <pre>{@code
 * <service class="com.example.MySmtpService">
 *   <property name="realm" ref="#myRealm"/>
 *   <property name="mailbox-factory" ref="#mboxStorage"/>
 *   <property name="max-message-size">35882577</property>
 *   <listener class="org.bluezoo.gumdrop.smtp.SmtpListener"
 *           name="mx" port="25"/>
 *   <listener class="org.bluezoo.gumdrop.smtp.SmtpListener"
 *           name="submission" port="587" auth-required="true"/>
 * </service>
 * }</pre>
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 * @see <a href="https://www.rfc-editor.org/rfc/rfc5321">RFC 5321 - SMTP</a>
 * @see Server
 * @see SmtpListener
 */
public abstract class SmtpServer implements Server, SmtpServerSessionProvider {

    private volatile Gumdrop runtime;

    private EventLogger events() {
        return (runtime != null ? runtime.getTelemetryConfig() : new TelemetryConfig()).getLogger(SmtpServer.class, L10N);
    }

    private static final ResourceBundle L10N =
            ResourceBundle.getBundle("org.bluezoo.gumdrop.smtp.L10N");

    private final List<Listener> listeners = new ArrayList<Listener>();

    // ── Service-level configuration ──

    private Realm realm;
    private MailboxFactory mailboxFactory;
    private long maxMessageSize = 35882577;
    private int maxRecipients = 100;
    private int maxTransactionsPerSession = 0;
    private boolean authRequired = false;
    private List<String> senderDomains;

    // ── Listener management ──

    /**
     * Adds an SMTP listener to this service.
     *
     * @param endpoint the SMTP endpoint
     */
    public void addListener(SmtpListener endpoint) {
        listeners.add(endpoint);
    }

    @Override
    public List<Listener> getListeners() {
        return Collections.unmodifiableList(listeners);
    }

    // ── Configuration accessors ──

    public Realm getRealm() {
        return realm;
    }

    public SmtpServer realm(Realm realm) {
        this.realm = realm;
        return this;
    }

    public MailboxFactory getMailboxFactory() {
        return mailboxFactory;
    }

    public SmtpServer mailboxFactory(MailboxFactory factory) {
        this.mailboxFactory = factory;
        return this;
    }

    public long getMaxMessageSize() {
        return maxMessageSize;
    }

    public SmtpServer maxMessageSize(long maxMessageSize) {
        this.maxMessageSize = maxMessageSize;
        return this;
    }

    public int getMaxRecipients() {
        return maxRecipients;
    }

    public SmtpServer maxRecipients(int maxRecipients) {
        this.maxRecipients = maxRecipients;
        return this;
    }

    public int getMaxTransactionsPerSession() {
        return maxTransactionsPerSession;
    }

    public SmtpServer maxTransactionsPerSession(int max) {
        this.maxTransactionsPerSession = max;
        return this;
    }

    public boolean isAuthRequired() {
        return authRequired;
    }

    /**
     * Sets the sender domains of this server's listeners.
     *
     * @param domains the domains
     * @return this
     * @see SmtpListener#senderDomains
     */
    public SmtpServer senderDomains(List<String> domains) {
        this.senderDomains = domains;
        return this;
    }

    public SmtpServer authRequired(boolean authRequired) {
        this.authRequired = authRequired;
        return this;
    }

    // ── Handler creation ──

    /**
     * Opens the staged handler pipeline for an incoming SMTP connection on
     * the given listener.
     *
     * <p>Subclasses implement this to provide connection-level SMTP behaviour
     * (message acceptance, relay decisions, etc.). The {@code listener}
     * parameter identifies which control listener accepted the connection,
     * allowing different policies per listener (e.g., MX on port 25 vs.
     * submission on port 587).
     *
     * @param listener the listener that accepted the connection
     * @return the session pipeline entry handler, or {@code null} for default
     */
    @Override
    public abstract ClientConnected openSession(TcpListener listener);

    /**
     * @deprecated use {@link #openSession(TcpListener)}.
     */
    @Deprecated
    public final ClientConnected createHandler(TcpListener endpoint) {
        return openSession(endpoint);
    }

    // ── Lifecycle ──

    /**
     * Initialises service resources before listeners are started.
     *
     * <p>The default implementation does nothing. Subclasses may
     * override to initialise application-level resources.
     */
    protected void initService() {
        SmtpServerSessionProvider provider = getSessionProvider();
        if (provider != null) {
            provider.start();
        }
    }

    /**
     * Tears down service resources after listeners are stopped.
     *
     * <p>The default implementation does nothing.
     */
    protected void destroyService() {
        SmtpServerSessionProvider provider = getSessionProvider();
        if (provider != null) {
            provider.stop();
        }
    }

    /**
     * Returns the session provider for composed servers, or {@code null}.
     *
     * <p>When non-null, {@link #start()} wires this provider onto each
     * {@link SmtpListener} and calls {@link SmtpServerSessionProvider#start()}.
     */
    protected SmtpServerSessionProvider getSessionProvider() {
        return null;
    }

    @Override
    public void start(Gumdrop gumdrop) {
        this.runtime = gumdrop;
        SmtpServerSessionProvider providerForGumdrop = getSessionProvider();
        if (providerForGumdrop instanceof SimpleRelaySessionProvider) {
            ((SimpleRelaySessionProvider) providerForGumdrop).setGumdrop(gumdrop);
        }
        initService();

        for (int i = 0; i < listeners.size(); i++) {
            // Only SmtpListener instances can be added (addListener,
            // setListeners), so every element is one.
            SmtpListener ep = (SmtpListener) listeners.get(i);
            wireEndpoint(ep);
            SmtpServerSessionProvider provider = getSessionProvider();
            if (provider != null) {
                ep.sessionProvider(provider);
            }
            ep.server(this);
            startListener(gumdrop, ep);
        }
    }

    @Override
    public void stop() {
        for (int i = 0; i < listeners.size(); i++) {
            stopListener(listeners.get(i));
        }
        destroyService();
    }

    // ── Internal wiring ──

    /**
     * Pushes service-level configuration into a listener so that the
     * existing endpoint handler code can read it from the endpoint.
     */
    private void wireEndpoint(SmtpListener ep) {
        if (realm != null) {
            ep.realm(realm);
        }
        if (mailboxFactory != null) {
            ep.mailboxFactory(mailboxFactory);
        }
        ep.maxMessageSize(maxMessageSize);
        ep.maxRecipients(maxRecipients);
        ep.maxTransactionsPerSession(maxTransactionsPerSession);
        ep.authRequired(authRequired);
        if (senderDomains != null) {
            ep.senderDomains(senderDomains);
        }
    }

    private void startListener(Gumdrop gumdrop, Listener listener) {
        try {
            listener.start(gumdrop);
        } catch (Exception e) {
            events().error("log.listener_start_failed").attr("listener", String.valueOf(listener)).thrown(e).emit();
        }
    }

    private void stopListener(Listener listener) {
        try {
            listener.stop();
        } catch (Exception e) {
            events().warn("log.listener_stop_error").attr("listener", String.valueOf(listener)).thrown(e).emit();
        }
    }

    /**
     * Starts fluent composition of a concrete {@link SmtpServer}.
     *
     * @return a new composer
     */
    public static Composer compose() {
        return new Composer();
    }

    /**
     * @deprecated use {@link #compose()}.
     */
    @Deprecated
    public static Composer builder() {
        return compose();
    }

    /**
     * Fluent composition of listeners and a {@link SmtpServerSessionProvider}.
     */
    public static final class Composer {

        private final List<SmtpListener> listeners = new ArrayList<SmtpListener>();
        private SmtpServerSessionProvider sessionProvider;
        private Realm realm;
        private MailboxFactory mailboxFactory;
        private long maxMessageSize = 35882577;
        private int maxRecipients = 100;
        private int maxTransactionsPerSession = 0;
        private boolean authRequired = false;
        private List<String> senderDomains;

        private Composer() {
        }

        public Composer listener(SmtpListener listener) {
            if (listener == null) {
                throw new NullPointerException("listener");
            }
            listeners.add(listener);
            return this;
        }

        public Composer sessionProvider(SmtpServerSessionProvider provider) {
            if (provider == null) {
                throw new NullPointerException("provider");
            }
            this.sessionProvider = provider;
            return this;
        }

        /**
         * Creates a fresh staged handler pipeline for each accepted connection.
         */
        public Composer sessionPerConnection(Supplier<ClientConnected> supplier) {
            return sessionProvider(SmtpServerSessionProviders.perSession(supplier));
        }

        public Composer realm(Realm realm) {
            this.realm = realm;
            return this;
        }

        public Composer mailboxFactory(MailboxFactory mailboxFactory) {
            this.mailboxFactory = mailboxFactory;
            return this;
        }

        public Composer maxMessageSize(long maxMessageSize) {
            this.maxMessageSize = maxMessageSize;
            return this;
        }

        public Composer maxRecipients(int maxRecipients) {
            this.maxRecipients = maxRecipients;
            return this;
        }

        public Composer maxTransactionsPerSession(int maxTransactionsPerSession) {
            this.maxTransactionsPerSession = maxTransactionsPerSession;
            return this;
        }

        public Composer authRequired(boolean authRequired) {
            this.authRequired = authRequired;
            return this;
        }

        /**
         * @param domains the domains at which a user's name is its address
         * @return this
         * @see SmtpListener#senderDomains
         */
        public Composer senderDomains(List<String> domains) {
            this.senderDomains = domains;
            return this;
        }

        /**
         * Creates the composed server. At least one listener and a session
         * provider are required.
         */
        public SmtpServer server() {
            SmtpServerSessionProvider provider = sessionProvider;
            if (provider == null && listeners.size() == 1) {
                provider = listeners.get(0).getSessionProvider();
            }
            if (provider == null) {
                throw new IllegalStateException(
                        "sessionProvider is required on the composer or on"
                                + " the sole listener");
            }
            if (listeners.isEmpty()) {
                throw new IllegalStateException(
                        "at least one listener is required");
            }
            ComposedSmtpServer server = new ComposedSmtpServer(provider);
            if (realm != null) {
                server.realm(realm);
            }
            if (mailboxFactory != null) {
                server.mailboxFactory(mailboxFactory);
            }
            server.maxMessageSize(maxMessageSize);
            server.maxRecipients(maxRecipients);
            server.maxTransactionsPerSession(maxTransactionsPerSession);
            server.authRequired(authRequired);
            server.senderDomains(senderDomains);
            for (int i = 0; i < listeners.size(); i++) {
                server.addListener(listeners.get(i));
            }
            return server;
        }

        /**
         * @deprecated use {@link #server()}.
         */
        @Deprecated
        public SmtpServer build() {
            return server();
        }
    }

}
