/*
 * ImapServer.java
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

package org.bluezoo.gumdrop.imap.server;

import org.bluezoo.gumdrop.imap.ImapListener;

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
import org.bluezoo.gumdrop.quota.QuotaManager;
import org.bluezoo.gumdrop.quota.RoleBasedQuotaManager;
import org.bluezoo.gumdrop.telemetry.TelemetryConfig;
import org.bluezoo.gumdrop.telemetry.EventLogger;

/**
 * IMAP protocol server - listeners, configuration, and session composition.
 *
 * <p>Do not subclass for application logic. Use {@link #compose()} with an
 * {@link ImapServerSessionProvider} (typically
 * {@link MailboxStoreImapSessionProvider}) or configure listeners and properties
 * directly on this type for legacy XML.
 *
 * <p>Service-level configuration is pushed into each listener during
 * {@link #start()} so that the existing endpoint handler code
 * continues to read configuration from the endpoint.
 *
 * <h2>Configuration Example</h2>
 * <pre>{@code
 * <service class="org.bluezoo.gumdrop.imap.server.ImapServer">
 *   <property name="realm" ref="#myRealm"/>
 *   <property name="mailbox-factory" ref="#mboxStorage"/>
 *   <property name="quota-manager" ref="#quotas"/>
 *   <listener class="org.bluezoo.gumdrop.imap.ImapListener"
 *           port="143"/>
 *   <listener class="org.bluezoo.gumdrop.imap.ImapListener"
 *           port="993" secure="true"/>
 * </service>
 * }</pre>
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 * @see Server
 * @see ImapListener
 */
public class ImapServer implements Server, ImapServerSessionProvider {

    private volatile Gumdrop runtime;

    private static final ResourceBundle L10N =
            ResourceBundle.getBundle("org.bluezoo.gumdrop.imap.L10N");

    private EventLogger events() {
        return (runtime != null ? runtime.getTelemetryConfig() : new TelemetryConfig()).getLogger(ImapServer.class, L10N);
    }

    private final List<Listener> listeners = new ArrayList<Listener>();
    private ImapServerSessionProvider sessionProvider;

    // -- Service-level configuration --

    private Realm realm;
    private MailboxFactory mailboxFactory;
    private QuotaManager quotaManager;
    private long loginTimeoutMs = 60000;
    private long commandTimeoutMs = 300000;
    private boolean enableIDLE = true;
    private boolean enableNAMESPACE = true;
    private boolean enableQUOTA = true;
    private boolean enableMOVE = true;
    private boolean enableCOMPRESS = true;
    private boolean enableUTF8ACCEPT = true;
    private boolean enableSORT = true;
    private int maxLineLength = 8192;
    private int maxLiteralSize = 25 * 1024 * 1024;
    private boolean allowPlaintextLogin = false;
    private int maxLoginAttempts = 5;

    // -- Listener management --

    /**
     * Adds an IMAP listener to this service.
     *
     * @param endpoint the IMAP endpoint
     */
    public void addListener(ImapListener endpoint) {
        listeners.add(endpoint);
    }

    @Override
    public List<Listener> getListeners() {
        return Collections.unmodifiableList(listeners);
    }

    // -- Configuration accessors --

    public Realm getRealm() {
        return realm;
    }

    public ImapServer realm(Realm realm) {
        this.realm = realm;
        return this;
    }

    public MailboxFactory getMailboxFactory() {
        return mailboxFactory;
    }

    public ImapServer mailboxFactory(MailboxFactory factory) {
        if (factory != null) {
            ImapServerSessionProvider provider = sessionProvider;
            if (provider instanceof MailboxStoreImapSessionProvider) {
                ((MailboxStoreImapSessionProvider) provider).mailboxFactory(factory);
            } else if (provider == null) {
                sessionProvider = ImapServerSessionProviders.mailbox(factory);
            }
        }
        this.mailboxFactory = factory;
        return this;
    }

    public QuotaManager getQuotaManager() {
        return quotaManager;
    }

    public ImapServer quotaManager(QuotaManager quotaManager) {
        this.quotaManager = quotaManager;
        return this;
    }

    public long getLoginTimeoutMs() {
        return loginTimeoutMs;
    }

    public ImapServer loginTimeoutMs(long loginTimeoutMs) {
        this.loginTimeoutMs = loginTimeoutMs;
        return this;
    }

    public long getCommandTimeoutMs() {
        return commandTimeoutMs;
    }

    public ImapServer commandTimeoutMs(long commandTimeoutMs) {
        this.commandTimeoutMs = commandTimeoutMs;
        return this;
    }

    public boolean isEnableIDLE() {
        return enableIDLE;
    }

    public ImapServer enableIDLE(boolean enableIDLE) {
        this.enableIDLE = enableIDLE;
        return this;
    }

    public boolean isEnableNAMESPACE() {
        return enableNAMESPACE;
    }

    public ImapServer enableNAMESPACE(boolean enableNAMESPACE) {
        this.enableNAMESPACE = enableNAMESPACE;
        return this;
    }

    public boolean isEnableQUOTA() {
        return enableQUOTA;
    }

    public ImapServer enableQUOTA(boolean enableQUOTA) {
        this.enableQUOTA = enableQUOTA;
        return this;
    }

    public boolean isEnableMOVE() {
        return enableMOVE;
    }

    public ImapServer enableMOVE(boolean enableMOVE) {
        this.enableMOVE = enableMOVE;
        return this;
    }

    public boolean isEnableCOMPRESS() {
        return enableCOMPRESS;
    }

    public ImapServer enableCOMPRESS(boolean enableCOMPRESS) {
        this.enableCOMPRESS = enableCOMPRESS;
        return this;
    }

    public boolean isEnableUTF8ACCEPT() {
        return enableUTF8ACCEPT;
    }

    public ImapServer enableUTF8ACCEPT(boolean enableUTF8ACCEPT) {
        this.enableUTF8ACCEPT = enableUTF8ACCEPT;
        return this;
    }

    public boolean isEnableSORT() {
        return enableSORT;
    }

    public ImapServer enableSORT(boolean enableSORT) {
        this.enableSORT = enableSORT;
        return this;
    }

    public int getMaxLineLength() {
        return maxLineLength;
    }

    public ImapServer maxLineLength(int maxLineLength) {
        this.maxLineLength = maxLineLength;
        return this;
    }

    public int getMaxLiteralSize() {
        return maxLiteralSize;
    }

    public ImapServer maxLiteralSize(int maxLiteralSize) {
        this.maxLiteralSize = maxLiteralSize;
        return this;
    }

    public boolean isAllowPlaintextLogin() {
        return allowPlaintextLogin;
    }

    public ImapServer allowPlaintextLogin(boolean allow) {
        this.allowPlaintextLogin = allow;
        return this;
    }

    public int getMaxLoginAttempts() {
        return maxLoginAttempts;
    }

    /** See {@link ImapListener#maxLoginAttempts(int)}. */
    public ImapServer maxLoginAttempts(int maxLoginAttempts) {
        this.maxLoginAttempts = maxLoginAttempts;
        return this;
    }

    // -- Handler creation --

    /**
     * Opens the staged handler pipeline for an incoming IMAP connection on
     * the given listener.
     *
     * @param listener the listener that accepted the connection
     * @return the session pipeline entry handler, or {@code null} for default
     */
    @Override
    public ClientConnected openSession(TcpListener listener) {
        ImapServerSessionProvider provider = sessionProvider;
        if (provider == null) {
            return null;
        }
        return provider.openSession(listener);
    }

    /**
     * @deprecated use {@link #openSession(TcpListener)}.
     */
    @Deprecated
    public final ClientConnected createHandler(TcpListener endpoint) {
        return openSession(endpoint);
    }

    // -- Lifecycle --

    /**
     * Initialises service resources before listeners are started.
     *
     * <p>The default implementation does nothing.
     */
    protected void initService() {
        ImapServerSessionProvider provider = getSessionProvider();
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
        ImapServerSessionProvider provider = getSessionProvider();
        if (provider != null) {
            provider.stop();
        }
    }

    /**
     * Returns the configured session provider, or {@code null} for protocol-only
     * behaviour with no mailbox backing.
     */
    protected ImapServerSessionProvider getSessionProvider() {
        return sessionProvider;
    }

    void setComposedSessionProvider(ImapServerSessionProvider provider) {
        this.sessionProvider = provider;
    }

    @Override
    public void start(Gumdrop gumdrop) {
        this.runtime = gumdrop;
        initService();

        if (quotaManager instanceof RoleBasedQuotaManager) {
            ((RoleBasedQuotaManager) quotaManager).setGumdrop(gumdrop);
        }

        for (int i = 0; i < listeners.size(); i++) {
            Object listener = listeners.get(i);
            if (listener instanceof ImapListener) {
                ImapListener ep = (ImapListener) listener;
                wireEndpoint(ep);
                ImapServerSessionProvider provider = getSessionProvider();
                if (provider != null) {
                    ep.sessionProvider(provider);
                }
                ep.server(this);
            }
            startListener(gumdrop, listener);
        }
    }

    @Override
    public void stop() {
        for (int i = 0; i < listeners.size(); i++) {
            stopListener(listeners.get(i));
        }
        destroyService();
    }

    // -- Internal wiring --

    /**
     * Pushes service-level configuration into a listener.
     */
    private void wireEndpoint(ImapListener ep) {
        if (realm != null) {
            ep.realm(realm);
        }
        if (mailboxFactory != null) {
            ep.mailboxFactory(mailboxFactory);
        }
        if (quotaManager != null) {
            ep.quotaManager(quotaManager);
        }
        ep.loginTimeoutMs(loginTimeoutMs);
        ep.commandTimeoutMs(commandTimeoutMs);
        ep.enableIDLE(enableIDLE);
        ep.enableNAMESPACE(enableNAMESPACE);
        ep.enableQUOTA(enableQUOTA);
        ep.enableMOVE(enableMOVE);
        ep.enableCOMPRESS(enableCOMPRESS);
        ep.enableUTF8ACCEPT(enableUTF8ACCEPT);
        ep.enableSORT(enableSORT);
        ep.maxLineLength(maxLineLength);
        ep.maxLiteralSize(maxLiteralSize);
        ep.allowPlaintextLogin(allowPlaintextLogin);
        ep.maxLoginAttempts(maxLoginAttempts);
    }

    private void startListener(Gumdrop gumdrop, Object listener) {
        if (listener instanceof Listener) {
            try {
                ((Listener) listener).start(gumdrop);
            } catch (Exception e) {
                events().error("warn.failed_start_imap_listener")
                        .attr("listener", String.valueOf(listener))
                        .thrown(e).emit();
            }
        }
    }

    private void stopListener(Object listener) {
        if (listener instanceof Listener) {
            try {
                ((Listener) listener).stop();
            } catch (Exception e) {
                events().warn("warn.error_stopping_imap_listener")
                        .attr("listener", String.valueOf(listener))
                        .thrown(e).emit();
            }
        }
    }

    /**
     * Starts fluent composition of a concrete {@link ImapServer}.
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
     * Fluent composition of listeners and an {@link ImapServerSessionProvider}.
     */
    public static final class Composer {

        private final List<ImapListener> listeners = new ArrayList<ImapListener>();
        private ImapServerSessionProvider sessionProvider;
        private Realm realm;
        private QuotaManager quotaManager;
        private long loginTimeoutMs = 60000;
        private long commandTimeoutMs = 300000;
        private boolean enableIDLE = true;
        private boolean enableNAMESPACE = true;
        private boolean enableQUOTA = true;
        private boolean enableMOVE = true;
        private boolean enableCOMPRESS = true;
        private boolean enableUTF8ACCEPT = true;
        private boolean enableSORT = true;
        private int maxLineLength = 8192;
        private int maxLiteralSize = 25 * 1024 * 1024;
        private boolean allowPlaintextLogin = false;
        private int maxLoginAttempts = 5;

        private Composer() {
        }

        public Composer listener(ImapListener listener) {
            if (listener == null) {
                throw new NullPointerException("listener");
            }
            listeners.add(listener);
            return this;
        }

        public Composer sessionProvider(ImapServerSessionProvider provider) {
            if (provider == null) {
                throw new NullPointerException("provider");
            }
            this.sessionProvider = provider;
            return this;
        }

        public Composer sessionPerConnection(Supplier<ClientConnected> supplier) {
            return sessionProvider(ImapServerSessionProviders.perSession(supplier));
        }

        public Composer realm(Realm realm) {
            this.realm = realm;
            return this;
        }

        /**
         * @deprecated configure {@link MailboxFactory} on
         *             {@link ImapServerSessionProviders#mailbox(MailboxFactory)}
         *             instead.
         */
        @Deprecated
        public Composer mailboxFactory(MailboxFactory mailboxFactory) {
            if (mailboxFactory == null) {
                throw new NullPointerException("mailboxFactory");
            }
            if (sessionProvider == null) {
                sessionProvider = ImapServerSessionProviders.mailbox(mailboxFactory);
            } else if (sessionProvider instanceof MailboxStoreImapSessionProvider) {
                ((MailboxStoreImapSessionProvider) sessionProvider)
                        .mailboxFactory(mailboxFactory);
            } else {
                throw new IllegalStateException(
                        "mailboxFactory belongs on"
                                + " MailboxStoreImapSessionProvider, not on the"
                                + " composer when a custom session provider is"
                                + " set");
            }
            return this;
        }

        public Composer quotaManager(QuotaManager quotaManager) {
            this.quotaManager = quotaManager;
            return this;
        }

        public Composer loginTimeoutMs(long loginTimeoutMs) {
            this.loginTimeoutMs = loginTimeoutMs;
            return this;
        }

        public Composer commandTimeoutMs(long commandTimeoutMs) {
            this.commandTimeoutMs = commandTimeoutMs;
            return this;
        }

        public Composer enableIDLE(boolean enableIDLE) {
            this.enableIDLE = enableIDLE;
            return this;
        }

        public Composer enableNAMESPACE(boolean enableNAMESPACE) {
            this.enableNAMESPACE = enableNAMESPACE;
            return this;
        }

        public Composer enableQUOTA(boolean enableQUOTA) {
            this.enableQUOTA = enableQUOTA;
            return this;
        }

        public Composer enableMOVE(boolean enableMOVE) {
            this.enableMOVE = enableMOVE;
            return this;
        }

        public Composer enableCOMPRESS(boolean enableCOMPRESS) {
            this.enableCOMPRESS = enableCOMPRESS;
            return this;
        }

        public Composer enableUTF8ACCEPT(boolean enableUTF8ACCEPT) {
            this.enableUTF8ACCEPT = enableUTF8ACCEPT;
            return this;
        }

        public Composer enableSORT(boolean enableSORT) {
            this.enableSORT = enableSORT;
            return this;
        }

        public Composer maxLineLength(int maxLineLength) {
            this.maxLineLength = maxLineLength;
            return this;
        }

        public Composer maxLiteralSize(int maxLiteralSize) {
            this.maxLiteralSize = maxLiteralSize;
            return this;
        }

        public Composer allowPlaintextLogin(boolean allowPlaintextLogin) {
            this.allowPlaintextLogin = allowPlaintextLogin;
            return this;
        }

        /** See {@link ImapListener#maxLoginAttempts(int)}. */
        public Composer maxLoginAttempts(int maxLoginAttempts) {
            this.maxLoginAttempts = maxLoginAttempts;
            return this;
        }

        public ImapServer server() {
            ImapServerSessionProvider provider = sessionProvider;
            if (provider == null && listeners.size() == 1) {
                provider = listeners.get(0).getSessionProvider();
            }
            if (listeners.isEmpty()) {
                throw new IllegalStateException(
                        "at least one listener is required");
            }
            ImapServer server = new ImapServer();
            server.setComposedSessionProvider(provider);
            if (realm != null) {
                server.realm(realm);
            }
            if (quotaManager != null) {
                server.quotaManager(quotaManager);
            }
            server.loginTimeoutMs(loginTimeoutMs);
            server.commandTimeoutMs(commandTimeoutMs);
            server.enableIDLE(enableIDLE);
            server.enableNAMESPACE(enableNAMESPACE);
            server.enableQUOTA(enableQUOTA);
            server.enableMOVE(enableMOVE);
            server.enableCOMPRESS(enableCOMPRESS);
            server.enableUTF8ACCEPT(enableUTF8ACCEPT);
            server.enableSORT(enableSORT);
            server.maxLineLength(maxLineLength);
            server.maxLiteralSize(maxLiteralSize);
            server.allowPlaintextLogin(allowPlaintextLogin);
            server.maxLoginAttempts(maxLoginAttempts);
            for (int i = 0; i < listeners.size(); i++) {
                server.addListener(listeners.get(i));
            }
            return server;
        }

        /**
         * @deprecated use {@link #server()}.
         */
        @Deprecated
        public ImapServer build() {
            return server();
        }
    }

}
