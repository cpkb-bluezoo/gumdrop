/*
 * Request.java
 * Copyright (C) 2005, 2025, 2026 Chris Burdess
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

package org.bluezoo.gumdrop.servlet;

import org.bluezoo.gumdrop.SecurityInfo;
import org.bluezoo.gumdrop.http.Header;
import org.bluezoo.gumdrop.http.server.HttpAuthenticationProvider;
import org.bluezoo.gumdrop.http.HttpDateFormat;
import org.bluezoo.gumdrop.http.server.HttpResponse;
import org.bluezoo.gumdrop.http.HttpVersion;
import org.bluezoo.gumdrop.websocket.WebSocketHandshake;
import org.bluezoo.gumdrop.mime.ContentType;
import org.bluezoo.gumdrop.mime.ContentTypeParser;
import org.bluezoo.gumdrop.util.IteratorEnumeration;

import java.io.File;
import java.io.InputStream;
import java.io.FilterInputStream;
import java.io.*;
import java.net.InetSocketAddress;
import java.net.ProtocolException;
import java.net.SocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.file.Paths;
import java.nio.file.Path;
import java.nio.file.Files;
import java.nio.charset.Charset;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.Principal;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.text.DateFormat;

import org.bluezoo.gumdrop.auth.Realm;
import org.bluezoo.gumdrop.telemetry.EventLogger;
import org.bluezoo.gumdrop.telemetry.TelemetryConfig;
import java.text.MessageFormat;
import java.text.ParseException;
import org.bluezoo.gumdrop.servlet.session.SessionManager;
import java.util.HashMap;
import java.util.*;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import jakarta.servlet.*;
import jakarta.servlet.http.*;

/**
 * A single HTTP request, from the point of view of the servlet.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
@SuppressWarnings("removal") // uses value classes that are deprecated for removal
class Request implements HttpServletRequest {

    private EventLogger events() {
        TelemetryConfig telemetry = handler != null ? handler.getTelemetryConfig() : new TelemetryConfig();
        return telemetry.getLogger(Request.class, Context.L10N);
    }

    private static final AtomicLong REQUEST_SEQ = new AtomicLong();

    enum InputStreamState {
        NONE,
        GET_INPUT_STREAM_CALLED,
        GET_READER_CALLED,
        GET_PARTS_CALLED;
    }

    /** The spelling of the client certificate method in web.xml login-config. */
    private static final String CLIENT_CERT_DESCRIPTOR_NAME = "CLIENT-CERT";

    static final DateFormat dateFormat = new HttpDateFormat();
    private static final byte COLON = 0x3a;

    final ServletHandler handler;

    String method;
    /** The {@code :protocol} pseudo-header of an Extended CONNECT request (RFC 8441, RFC 9220), or null. */
    String protocol;
    String requestTarget;
    URI uri;

    boolean secure;
    ServletHeaders headers;
    final RequestInputStream in;
    final Map<String,Object> attributes = new HashMap<String,Object>();
    Map<String,String[]> parameters = new LinkedHashMap<>();
    boolean parametersParsed;
    // Set if the parameters were refused, so a partial set is never returned
    private IllegalStateException parameterFailure;
    String encoding;
    Thread handlerThread;
    Cookie[] cookies;

    // Determined during servlet resolution
    Context context;
    String contextPath;
    ServletMatch match;
    String queryString;
    /** The request URI after an asynchronous dispatch, or null. */
    private String dispatchedURI;
    /** Query strings replaced by those of dispatches, newest first. */
    private final List<String> earlierQueries = new ArrayList<>();

    String sessionId;
    Boolean sessionType;
    ServletPrincipal userPrincipal;

    AsyncContextImpl asyncContext;
    private boolean upgraded;
    InputStreamState inputStreamState = InputStreamState.NONE;
    Collection<Part> parts;

    private final String requestId;
    final String connectionId;
    final String protocolRequestId;
    private transient ServletConnection servletConnection;

    Request(ServletHandler handler, int bufferSize, String method, String requestTarget, ServletHeaders headers,
            RequestBodyStream bodyStream) throws IOException {
        this.handler = handler;
        in = new RequestInputStream(this, bodyStream);
        this.method = method;
        this.requestTarget = requestTarget;
        this.headers = headers;
        uri = "*".equals(requestTarget) ? null : URI.create(requestTarget);
        if (uri != null) {
            queryString = uri.getRawQuery();
        }
        
        HttpResponse state = handler.getState();
        this.secure = state.isSecure();
        this.requestId = Long.toHexString(REQUEST_SEQ.incrementAndGet());
        this.connectionId = state.getConnectionId();
        this.protocolRequestId = state.getProtocolConnectionId();

        if (secure) {
            SecurityInfo secInfo = state.getSecurityInfo();
            if (secInfo != null) {
                Certificate[] certificates = secInfo.getPeerCertificates();
                String cipherSuite = secInfo.getCipherSuite();
                int keySize = secInfo.getKeySize();
                populateTLSAttributes(certificates, cipherSuite, keySize, secInfo.getProtocol());
            }
        }
    }

    private void populateTLSAttributes(Certificate[] certificates, String cipherSuite,
            int keySize, String secureProtocol) {
        if (certificates != null) {
            List<X509Certificate> x509 = new ArrayList<>();
            for (Certificate c : certificates) {
                if (c instanceof X509Certificate) {
                    x509.add((X509Certificate) c);
                }
            }
            X509Certificate[] array = x509.toArray(new X509Certificate[x509.size()]);
            attributes.put("jakarta.servlet.request.X509Certificate", array);
        }
        attributes.put("jakarta.servlet.request.cipher_suite", cipherSuite);
        if (keySize > 0) {
            attributes.put("jakarta.servlet.request.key_size", Integer.valueOf(keySize));
        }
        if (secureProtocol != null) {
            attributes.put("jakarta.servlet.request.secure_protocol", secureProtocol);
        }
    }

    private Certificate[] getPeerCertificates() {
        SecurityInfo secInfo = handler.getState().getSecurityInfo();
        return secInfo != null ? secInfo.getPeerCertificates() : null;
    }

    // Helper methods for accessing connection info

    private HttpVersion getHTTPVersion() {
        return handler.getState().getVersion();
    }

    private String getHTTPScheme() {
        return handler.getState().getScheme();
    }

    private InetSocketAddress getRemoteSocketAddress() {
        SocketAddress addr = handler.getState().getRemoteAddress();
        if (addr instanceof InetSocketAddress) {
            return (InetSocketAddress) addr;
        }
        return null;
    }

    private InetSocketAddress getLocalSocketAddress() {
        SocketAddress addr = handler.getState().getLocalAddress();
        if (addr instanceof InetSocketAddress) {
            return (InetSocketAddress) addr;
        }
        return null;
    }

    private boolean isStreamClosed() {
        // Handler doesn't have a closed concept the same way
        return false;
    }

    private boolean isResponseAlreadyStarted() {
        return handler.isResponseStarted();
    }

    private Map<String, String> getRequestTrailerFields() {
        return handler.getRequestTrailerFields();
    }

    private boolean areTrailerFieldsReady() {
        return handler.isRequestFinished();
    }

    /**
     * Initialize this request's session data.
     * This is called by the RequestHandlerThread during path resolution.
     */
    void initSession() {
        // From the query string only. Asking for it as a parameter would
        // parse the body of a form POST before the servlet has run, when
        // the body is the servlet's to read or to name the encoding of
        // (Servlet spec section 3.1.1); nor is the body a place a session
        // id may come from.
        sessionId = queryParameter("jsessionid");
        if (sessionId == null) {
            getCookies();
            if (cookies != null) {
                for (int i = 0; i < cookies.length; i++) {
                    if ("JSESSIONID".equals(cookies[i].getName())) {
                        sessionId = cookies[i].getValue();
                        sessionType = Boolean.TRUE;
                    }
                }
            }
        } else {
            sessionType = Boolean.FALSE;
        }
        // A request carrying the id is an access of the session, whether or
        // not the application asks for it
        if (sessionId != null) {
            restoreFormUser(context.getSessionManager().getSession(sessionId, false));
        }
    }

    /**
     * Returns the first value of a parameter given in the query string,
     * or null if it is not there. Does not parse the request parameters.
     */
    private String queryParameter(String name) {
        if (queryString == null || queryString.indexOf(name) == -1) {
            return null;
        }
        Map<String,List<String>> accum = new LinkedHashMap<>();
        addEncodedParameters(accum, queryString, "UTF-8");
        List<String> values = accum.get(name);
        if (values == null || values.isEmpty()) {
            return null;
        }
        return values.get(0);
    }

    URI getURI() {
        return uri;
    }

    // -- HttpServletRequest --

    @Override public String getAuthType() {
        if (userPrincipal == null) {
            return null;
        }
        String authMethod = context.getAuthMethod();
        if (CLIENT_CERT_DESCRIPTOR_NAME.equals(authMethod)) {
            // web.xml spells it CLIENT-CERT; the API constant is CLIENT_CERT
            return HttpServletRequest.CLIENT_CERT_AUTH;
        }
        return authMethod;
    }

    @SuppressWarnings("removal") // legacy $Version cookie parsing; Cookie.setVersion until API removal
    @Override public Cookie[] getCookies() {
        if (cookies != null) {
            return cookies;
        }
        String cookieHeader = getHeader("Cookie");
        if (cookieHeader != null) {
            List<String> tokens = new LinkedList<>();
            int start = 0, end = 0, len = cookieHeader.length();
            while (end < len) {
                char c = cookieHeader.charAt(end);
                if (c == ',') {
                    tokens.add(cookieHeader.substring(start, end));
                    start = end + 1;
                } else if (c == ';' && end < len - 1 && cookieHeader.charAt(end + 1) == ' ') {
                    tokens.add(cookieHeader.substring(start, end));
                    start = end + 1;
                }
                end++;
            }
            if (start < len) {
                tokens.add(cookieHeader.substring(start, len));
            }
            List<Cookie> acc = new ArrayList<>();
            int version = -1;
            for (String token : tokens) {
                token = token.trim();
                if (token.length() == 0) {
                    continue;
                }
                String name = token, value = null;
                String path = null, domain = null;
                int ei = token.indexOf('=');
                if (ei != -1) {
                    name = token.substring(0, ei);
                    value = token.substring(ei + 1);
                } else {
                    value = "";
                }
                int sci = value.indexOf(';');
                if (sci != -1) {
                    StringTokenizer vst = new StringTokenizer(value.substring(sci + 1), ";");
                    value = value.substring(0, sci);
                    while (vst.hasMoreTokens()) {
                        String vtoken = vst.nextToken().trim();
                        String vname = vtoken, vvalue = null;
                        ei = vtoken.indexOf('=');
                        if (ei != -1) {
                            vname = vtoken.substring(0, ei);
                            vvalue = vtoken.substring(ei + 1);
                        }
                        if ("$Path".equals(vname)) {
                            path = vvalue;
                        } else if ("$Domain".equals(vname)) {
                            domain = vvalue;
                        }
                    }
                }
                if ("$Version".equals(name)) {
                    try {
                        version = Integer.parseInt(value);
                    } catch (NumberFormatException e) {
                        version = -1;
                    }
                } else {
                    Cookie cookie;
                    try {
                        cookie = new Cookie(name, value);
                    } catch (IllegalArgumentException e) {
                        // Not a cookie name. The header is the client's, and
                        // may hold cookies set by other applications on the
                        // domain: skip this one and keep the rest.
                        continue;
                    }
                    if (version != -1) {
                        cookie.setVersion(version);
                    }
                    if (path != null) {
                        cookie.setPath(path);
                    }
                    if (domain != null) {
                        cookie.setDomain(domain);
                    }
                    acc.add(cookie);
                }
            }
            cookies = new Cookie[acc.size()];
            acc.toArray(cookies);
            return cookies;
        }
        return null;
    }

    @Override public long getDateHeader(String name) {
        String value = getHeader(name);
        if (value == null) {
            return -1L;
        }
        try {
            Date date = dateFormat.parse(value);
            if (date == null) {
                throw new IllegalArgumentException(value);
            }
            return date.getTime();
        } catch (ParseException e) {
            throw (IllegalArgumentException) new IllegalArgumentException(value).initCause(e);
        }
    }

    @Override public String getHeader(String name) {
        return headers.getValue(name);
    }

    @Override public Enumeration<String> getHeaders(String name) {
        return new IteratorEnumeration<>(headers.getValues(name));
    }

    @Override public Enumeration<String> getHeaderNames() {
        Collection<String> acc = new LinkedHashSet<>();
        for (Header header : headers) {
            acc.add(header.getName());
        }
        return new IteratorEnumeration<>(acc);
    }

    @Override public int getIntHeader(String name) {
        String value = getHeader(name);
        if (value == null) {
            return -1;
        }
        return Integer.parseInt(value);
    }

    @Override public HttpServletMapping getHttpServletMapping() {
        return match;
    }

    @Override public String getMethod() {
        return method;
    }

    @Override public String getPathInfo() {
        return match.pathInfo;
    }

    @Override public String getPathTranslated() {
        if (match.pathInfo != null) {
            return context.getRealPath(match.pathInfo);
        }
        return null;
    }

    @Override public String getContextPath() {
        return contextPath;
    }

    @Override public String getQueryString() {
        return queryString;
    }

    @Override public String getRemoteUser() {
        return (userPrincipal == null) ? null : userPrincipal.getName();
    }

    @Override public boolean isUserInRole(String role) {
        return (userPrincipal == null) ? false : userPrincipal.hasRole(role);
    }

    @Override public Principal getUserPrincipal() {
        return userPrincipal;
    }

    @Override public String getRequestedSessionId() {
        return sessionId;
    }

    @Override public String getRequestURI() {
        if (dispatchedURI != null) {
            return dispatchedURI;
        }
        return uri == null ? null : uri.getRawPath();
    }

    @Override public StringBuffer getRequestURL() {
        // Note: For forwards/includes, FilterRequest delegates to this method
        // which correctly returns the original request URL per Servlet spec
        //
        // The URL the client used: scheme, the server it named, and the
        // path. No query string.
        StringBuffer url = new StringBuffer();
        String scheme = getScheme();
        url.append(scheme);
        url.append("://");
        String name = getServerName();
        if (name == null) {
            // no Host and no local address to go by
            name = "localhost";
        }
        if (name.indexOf(':') != -1 && name.charAt(0) != '[') {
            // IPv6 address of the local endpoint, when there is no Host
            url.append('[');
            url.append(name);
            url.append(']');
        } else {
            url.append(name);
        }
        // A Host without a port means the default port of the scheme,
        // whichever port the connection was accepted on.
        String host = getHeader("Host");
        int port = (host == null) ? getLocalPort() : hostPort(host);
        boolean defaultPort = ("http".equals(scheme) && port == 80)
                || ("https".equals(scheme) && port == 443);
        if (port > 0 && !defaultPort) {
            url.append(':');
            url.append(port);
        }
        String path = getRequestURI();
        if (path != null) {
            url.append(path);
        }
        return url;
    }

    /**
     * Returns the index of the colon that introduces the port in a Host
     * field value, or -1 if it names no port. The colons of an IPv6
     * literal, which is bracketed (RFC 3986 section 3.2.2), are not it.
     */
    private static int hostPortSeparator(String host) {
        int from = 0;
        if (host.startsWith("[")) {
            from = host.indexOf(']');
            if (from == -1) {
                return -1;
            }
        }
        return host.indexOf(':', from);
    }

    /**
     * Returns the port named in a Host field value, or -1 if none is.
     */
    private static int hostPort(String host) {
        int ci = hostPortSeparator(host);
        if (ci >= 0) {
            try {
                return Integer.parseInt(host.substring(ci + 1));
            } catch (NumberFormatException e) {
                // not a port
            }
        }
        return -1;
    }

    @Override public String getServletPath() {
        return match.servletPath;
    }

    @Override public HttpSession getSession(boolean create) {
        HttpSession session = context.getSessionManager().getSession(sessionId, create);
        // A new session, whether the request named none or one that is gone
        if (session != null && !session.getId().equals(sessionId)) {
            sessionId = session.getId();
            // Notify session listeners for new sessions
            HttpSessionEvent event = new HttpSessionEvent(session);
            for (HttpSessionListener l : context.sessionListeners) {
                l.sessionCreated(event);
            }
        }
        return session;
    }

    // Sessions given to applications dispatched to that have no id to
    // share with this request's own
    private Map<Context,String> dispatchedSessionIds;

    /**
     * Returns the session of an application this request was forwarded to
     * or included from. It has the id of this request's own session where
     * there is one, so that a later request finds it again.
     */
    HttpSession getSession(Context target, boolean create) {
        SessionManager manager = target.getSessionManager();
        String id = null;
        if (dispatchedSessionIds != null) {
            id = dispatchedSessionIds.get(target);
        }
        HttpSession session = manager.getSession(id != null ? id : sessionId, false);
        if (session != null || !create) {
            return session;
        }
        if (sessionId != null && context.getSessionManager().getSession(sessionId) != null) {
            session = manager.createSession(sessionId);
        } else {
            session = manager.createSession();
        }
        if (dispatchedSessionIds == null) {
            dispatchedSessionIds = new HashMap<Context,String>();
        }
        dispatchedSessionIds.put(target, session.getId());
        HttpSessionEvent event = new HttpSessionEvent(session);
        for (HttpSessionListener l : target.sessionListeners) {
            l.sessionCreated(event);
        }
        return session;
    }

    /** Changes the id of a session given to an application dispatched to. */
    String changeSessionId(Context target, String id) {
        String newId = target.getSessionManager().changeSessionId(id);
        if (dispatchedSessionIds == null) {
            dispatchedSessionIds = new HashMap<Context,String>();
        }
        dispatchedSessionIds.put(target, newId);
        return newId;
    }

    @Override public HttpSession getSession() {
        return getSession(true);
    }

    @Override public String changeSessionId() { // @since 3.1
        String newId = sessionId == null ? null
                : context.getSessionManager().changeSessionId(sessionId);
        if (newId == null) {
            throw new IllegalStateException("No session associated with request");
        }
        sessionId = newId;
        return newId;
    }

    /** Rotates the session ID if a session already exists, to prevent fixation. */
    private void rotateSessionIdIfPresent() {
        if (sessionId != null
                && context.getSessionManager().getSession(sessionId, false) != null) {
            changeSessionId();
        }
    }

    @Override public boolean isRequestedSessionIdValid() {
        return sessionId != null && context.getSessionManager().getSession(sessionId) != null;
    }

    @Override public boolean isRequestedSessionIdFromCookie() {
        return Boolean.TRUE == sessionType;
    }

    @Override public boolean isRequestedSessionIdFromURL() {
        return Boolean.FALSE == sessionType;
    }

    @SuppressWarnings("deprecation")
    public boolean isRequestedSessionIdFromUrl() {
        return isRequestedSessionIdFromURL();
    }

    @Override public boolean authenticate(HttpServletResponse response) throws IOException, ServletException {
        String authMethod = context.getAuthMethod();
        if (authMethod == null) {
            return true; // No authentication required
        }

        // Handle servlet-specific authentication methods
        if (HttpServletRequest.FORM_AUTH.equals(authMethod)) {
            return authenticateForm(response);
        } else if (HttpServletRequest.CLIENT_CERT_AUTH.equals(authMethod)
                || CLIENT_CERT_DESCRIPTOR_NAME.equals(authMethod)) {
            return authenticateClientCert(response);
        }

        // All other authentication methods (BASIC, DIGEST, BEARER, OAUTH, JWT)
        ServletAuthenticationProvider authProvider = context.authenticationProvider();
        String authHeader = getHeader("Authorization");
        // The servlet worker waits for the answer; the realm works on a loop.
        RealmAwait<HttpAuthenticationProvider.AuthenticationResult> answer =
                new RealmAwait<HttpAuthenticationProvider.AuthenticationResult>();
        // RFC 7616 section 3.4: Digest covers the target as sent, query and all
        String target = queryString == null ? getRequestURI()
                : getRequestURI() + "?" + queryString;
        authProvider.authenticate(context.realmLoop(), authHeader,
                getMethod(), target, answer);
        HttpAuthenticationProvider.AuthenticationResult result = answer.await();

        if (!result.success) {
            // Generate the authentication challenge
            String challenge = authProvider.generateChallenge();
            
            if (challenge == null) {
                // Challenge could not be generated - likely the Realm doesn't support
                // the configured authentication method (e.g., DIGEST with LDAP)
                String message = MessageFormat.format(Context.L10N.getString("err.auth_method_not_supported"), authMethod);
                events().error("err.auth_method_not_supported").attr("auth_method", authMethod).emit();
                response.sendError(HttpServletResponse.SC_INTERNAL_SERVER_ERROR, message);
                return false;
            }
            
            // Authentication failed - send challenge
            response.setHeader("WWW-Authenticate", challenge);
            response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
            response.setContentLength(0);
            return false;
        }

        // Authentication succeeded - create principal and rotate session ID
        // to prevent session fixation (OWASP A07).
        userPrincipal = new ServletPrincipal(context, result.realm, result.username);
        rotateSessionIdIfPresent();
        return true;
    }

    /**
     * Resolves a context-relative path from the deployment descriptor (such
     * as the form login page) against this request's context path.
     */
    private String contextRelative(String path) {
        if (path != null && path.startsWith("/")) {
            return contextPath + path;
        }
        return path;
    }

    /*
     * FORM authentication (Servlet spec section 13.6.3). An unauthenticated
     * request is sent to the login page; the page posts to j_security_check;
     * the user is then remembered in the session.
     */

    /** Session attribute naming the user who logged in by form. */
    private static final String FORM_USER =
            "org.bluezoo.gumdrop.servlet.auth.user";
    /** Session attribute holding where the user was going. */
    private static final String FORM_TARGET =
            "org.bluezoo.gumdrop.servlet.auth.target";

    private boolean authenticateForm(HttpServletResponse response) throws IOException {
        if (userPrincipal != null) {
            return true;
        }
        String target = getRequestURI();
        if (queryString != null) {
            target = target + "?" + queryString;
        }
        // only the first request that was turned away is returned to
        HttpSession session = getSession(true);
        if (session.getAttribute(FORM_TARGET) == null && "GET".equals(method)) {
            session.setAttribute(FORM_TARGET, target);
        }
        response.sendRedirect(contextRelative(context.getFormLoginPage()));
        return false;
    }

    /**
     * Whether this request submits the login form.
     */
    boolean isFormLogin(String path) {
        return "POST".equals(method) && path.endsWith("/j_security_check")
                && HttpServletRequest.FORM_AUTH.equals(context.getAuthMethod());
    }

    /**
     * Checks the submitted login form, and answers with a redirect: to where
     * the user was going, or to the error page.
     */
    void formLogin(HttpServletResponse response) throws IOException {
        String username = getParameter("j_username");
        String password = getParameter("j_password");
        String realm = context.getRealmName();
        if (username == null || password == null
                || !context.passwordMatch(realm, username, password)) {
            events().warn("err.auth_fail").attr("username", String.valueOf(username)).emit();
            response.sendRedirect(contextRelative(context.getFormErrorPage()));
            return;
        }
        userPrincipal = new ServletPrincipal(context, realm, username);
        HttpSession session = getSession(true);
        // a new id, so that one known before the login is no use after it
        changeSessionId();
        session.setAttribute(FORM_USER, username);
        Object target = session.getAttribute(FORM_TARGET);
        session.removeAttribute(FORM_TARGET);
        response.sendRedirect(target == null ? contextRelative("/")
                : onThisServer((String) target));
    }

    /**
     * Makes sure a path cannot be read as naming another host, which one
     * beginning with two slashes, or a slash and a backslash, would be.
     */
    private static String onThisServer(String path) {
        int start = 0;
        while (start < path.length()
                && (path.charAt(start) == '/' || path.charAt(start) == '\\')) {
            start++;
        }
        return "/" + path.substring(start);
    }

    /** Restores the user who logged in by form earlier in this session. */
    private void restoreFormUser(HttpSession session) {
        if (session != null && HttpServletRequest.FORM_AUTH.equals(context.getAuthMethod())) {
            Object username = session.getAttribute(FORM_USER);
            if (username instanceof String) {
                userPrincipal = new ServletPrincipal(context, context.getRealmName(),
                        (String) username);
            }
        }
    }

    /**
     * Handle CLIENT_CERT authentication (servlet-specific).
     */
    private boolean authenticateClientCert(HttpServletResponse response) throws IOException {
        String realmName = context.getRealmName();

        Certificate[] certificates = getPeerCertificates();
        if (certificates == null || certificates.length == 0) {
            response.setStatus(HttpServletResponse.SC_FORBIDDEN);
            response.setContentLength(0);
            return false;
        }

        X509Certificate x509 = null;
        for (Certificate certificate : certificates) {
            if (certificate instanceof X509Certificate) {
                x509 = (X509Certificate) certificate;
                break;
            }
        }
        if (x509 == null) {
            response.setStatus(HttpServletResponse.SC_FORBIDDEN);
            response.setContentLength(0);
            return false;
        }

        String username;
        if (realmName == null) {
            // No realm to consult: trust in the certificate, established
            // by TLS, is all there is, and its subject names the user
            username = x509.getSubjectX500Principal().getName();
        } else {
            // A configured realm decides. A realm that is missing, has no
            // certificate mapping or does not know this one refuses it.
            Realm.CertificateAuthenticationResult result = null;
            Realm realm = context.getRealm(realmName);
            if (realm != null) {
                RealmAwait<Realm.CertificateAuthenticationResult> answer =
                        new RealmAwait<Realm.CertificateAuthenticationResult>();
                realm.forSelectorLoop(context.realmLoop())
                        .authenticateCertificate(x509, answer);
                result = answer.await();
            }
            if (result == null || !result.valid) {
                events().warn("err.auth_fail")
                        .attr("username", x509.getSubjectX500Principal().getName())
                        .emit();
                response.setStatus(HttpServletResponse.SC_FORBIDDEN);
                response.setContentLength(0);
                return false;
            }
            username = result.username;
        }
        userPrincipal = new ServletPrincipal(context, realmName, username);
        rotateSessionIdIfPresent();
        return true;
    }

    @Override public void login(String username, String password) throws ServletException {
        String realm = context.getRealmName();
        if (userPrincipal != null || !context.passwordMatch(realm, username, password)) {
            String message = MessageFormat.format(Context.L10N.getString("err.auth_fail"), username);
            throw new ServletException(message);
        }
        userPrincipal = new ServletPrincipal(context, realm, username);
        rotateSessionIdIfPresent();
        if (HttpServletRequest.FORM_AUTH.equals(context.getAuthMethod())) {
            getSession(true).setAttribute(FORM_USER, username);
        }
    }

    @Override public void logout() throws ServletException {
        userPrincipal = null;
        if (sessionId != null) {
            HttpSession session = context.getSessionManager().getSession(sessionId, false);
            if (session != null) {
                session.removeAttribute(FORM_USER);
            }
        }
    }

    @Override public Collection<Part> getParts() throws IOException, ServletException {
        if (parts != null) {
            return parts;
        }
        String contentTypeString = getContentType();
        if (contentTypeString == null) {
            throw new ServletException(Context.L10N.getString("err.not_multipart_form_data"));
        }
        ContentType contentType = ContentTypeParser.parse(contentTypeString);
        if (contentType == null || !contentType.isMimeType("multipart/form-data")) {
            throw new ServletException(Context.L10N.getString("err.not_multipart_form_data"));
        }
        String boundary = contentType.getParameter("boundary");
        if (boundary == null) {
            throw new ServletException(Context.L10N.getString("err.no_boundary"));
        }
        ServletDef servletDef = match.servletDef;
        MultipartConfigDef multipartConfig = servletDef.multipartConfig;
        if (multipartConfig == null) {
            throw new IllegalStateException(Context.L10N.getString("err.no_multipart_config"));
        }
        switch (inputStreamState) {
            case NONE:
            case GET_PARTS_CALLED:
                inputStreamState = InputStreamState.GET_PARTS_CALLED;
                long contentLength = getContentLengthLong();
                if (multipartConfig.maxRequestSize >= 0L
                        && contentLength > multipartConfig.maxRequestSize) {
                    throw new IllegalStateException(Context.L10N.getString("err.request_body_exceeds_maximum_size"));
                }
                MultipartParser parser = new MultipartParser(multipartConfig, boundary)
                        .maxParts(context.maxPartCount)
                        .directory(uploadDirectory(multipartConfig));
                InputStream body = in;
                if (multipartConfig.maxRequestSize >= 0L) {
                    body = new SizeLimitedStream(in, multipartConfig.maxRequestSize);
                }
                parts = parser.parse(body);
                return parts;
            default:
                throw new IllegalStateException(Context.L10N.getString("err.input_stream_state"));
        }
    }

    /**
     * Returns the directory for uploads. A location that is empty or
     * relative is taken within the context's temporary directory.
     */
    private Path uploadDirectory(MultipartConfigDef config) throws IOException {
        if (config.locationPath != null) {
            return config.locationPath;
        }
        String location = config.location == null ? "" : config.location;
        Path path = Paths.get(location);
        if (path.isAbsolute()) {
            return path;
        }
        File temp = (File) context.getAttribute("jakarta.servlet.context.tempdir");
        return Files.createDirectories(temp.toPath().resolve(path));
    }

    /** Deletes what is stored for the parts of a multipart request. */
    void deleteParts() {
        if (parts == null) {
            return;
        }
        for (Part part : parts) {
            try {
                part.delete();
            } catch (IOException e) {
                events().warn("warn.part_delete_failed")
                        .attr("reason", e.getMessage()).emit();
            }
        }
    }

    /** Refuses a body that turns out longer than the multipart limit. */
    private static final class SizeLimitedStream extends FilterInputStream {

        private long remaining;

        SizeLimitedStream(InputStream in, long limit) {
            super(in);
            remaining = limit;
        }

        @Override
        public int read() throws IOException {
            int b = super.read();
            if (b != -1) {
                count(1);
            }
            return b;
        }

        @Override
        public int read(byte[] buf, int off, int len) throws IOException {
            int n = super.read(buf, off, len);
            if (n > 0) {
                count(n);
            }
            return n;
        }

        private void count(int n) {
            remaining -= n;
            if (remaining < 0) {
                throw new IllegalStateException(
                        Context.L10N.getString("err.request_body_exceeds_maximum_size"));
            }
        }
    }

    @Override public Part getPart(String name) throws IOException, ServletException {
        Collection<Part> parts = getParts();
        for (Part part : parts) {
            if (part.getName().equals(name)) {
                return part;
            }
        }
        return null;
    }

    @Override public <T extends HttpUpgradeHandler> T upgrade(Class<T> handlerClass) throws ServletException {
        // Validate that this request is eligible for upgrade
        if (isResponseAlreadyStarted()) {
            throw new IllegalStateException("Response has already been started");
        }

        // Check if this is a WebSocket upgrade request
        if (!isWebSocketUpgrade()) {
            throw new IllegalStateException("Request is not a valid WebSocket upgrade");
        }

        try {
            // Create the upgrade handler instance
            T handler = handlerClass.getDeclaredConstructor().newInstance();
            
            // Perform the WebSocket upgrade
            performWebSocketUpgrade(handler);
            
            return handler;
            
        } catch (Exception e) {
            throw new ServletException("Failed to create or initialize upgrade handler", e);
        }
    }

    /**
     * Checks if this request is a valid WebSocket upgrade request: the
     * RFC 6455 handshake on HTTP/1.1, or Extended CONNECT with
     * {@code :protocol} {@code websocket} on HTTP/2 (RFC 8441) and HTTP/3
     * (RFC 9220), which carries none of the RFC 6455 header fields.
     *
     * @return true if this is a valid WebSocket upgrade request
     */
    boolean isWebSocketUpgrade() {
        if (isExtendedConnectWebSocket()) {
            return true;
        }
        return WebSocketHandshake.isValidWebSocketUpgrade(
                combinedHeader("Upgrade"),
                combinedHeader("Connection"),
                getHeader("Sec-WebSocket-Key"),
                getHeader("Sec-WebSocket-Version"));
    }

    /** Whether this is the Extended CONNECT form of the WebSocket handshake. */
    boolean isExtendedConnectWebSocket() {
        return "CONNECT".equals(method) && "websocket".equalsIgnoreCase(protocol);
    }

    /**
     * The method that security constraints and servlet dispatch see. The
     * Extended CONNECT handshake is the HTTP/2 and HTTP/3 form of the
     * HTTP/1.1 {@code GET} upgrade, so it is treated as that {@code GET}.
     */
    String getSecurityMethod() {
        return isExtendedConnectWebSocket() ? "GET" : method;
    }

    /** The values of a request header joined as a comma-separated list, or null if absent. */
    private String combinedHeader(String name) {
        Enumeration<String> values = getHeaders(name);
        if (values == null || !values.hasMoreElements()) {
            return null;
        }
        StringBuilder combined = new StringBuilder();
        while (values.hasMoreElements()) {
            if (combined.length() > 0) {
                combined.append(", ");
            }
            combined.append(values.nextElement());
        }
        return combined.toString();
    }

    /**
     * Performs the WebSocket upgrade process.
     *
     * @param upgradeHandler the upgrade handler to use
     * @throws ServletException if the upgrade fails
     */
    private void performWebSocketUpgrade(HttpUpgradeHandler upgradeHandler)
            throws ServletException {
        // Get negotiated subprotocol
        String protocol = getHeader("Sec-WebSocket-Protocol");

        // Create the WebConnection that will bridge to the servlet
        final ServletWebConnection webConnection =
                new ServletWebConnection(upgradeHandler, handler.getState(), handler);

        final CountDownLatch latch = new CountDownLatch(1);
        final AtomicReference<Exception> failure = new AtomicReference<Exception>();
        handler.getState().execute(new Runnable() {
            @Override
            public void run() {
                try {
                    // Perform the upgrade; WebConnectionEventHandler.opened()
                    // calls upgradeHandler.init(webConnection) when the
                    // connection is established.
                    handler.getState().upgradeToWebSocket(
                            protocol, webConnection.getEventHandler());
                } catch (Exception e) {
                    failure.set(e);
                } finally {
                    latch.countDown();
                }
            }
        });
        try {
            if (!latch.await(30L, TimeUnit.SECONDS)) {
                throw new ServletException("Timed out waiting for WebSocket upgrade");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ServletException("Interrupted waiting for WebSocket upgrade", e);
        }
        Exception error = failure.get();
        if (error != null) {
            if (error instanceof ServletException) {
                throw (ServletException) error;
            }
            throw new ServletException("WebSocket upgrade failed", error);
        }

        this.upgraded = true;
        Response response = handler.getResponse();
        if (response != null) {
            response.markUpgraded();
        }
    }

    boolean isUpgraded() {
        return upgraded;
    }

    @Override public Map<String,String> getTrailerFields() {
        return getRequestTrailerFields();
    }

    @Override public boolean isTrailerFieldsReady() {
        return areTrailerFieldsReady();
    }

    public void setHeader(String name, String value) {
        removeHeaders(name);
        addHeader(name, value);
    }

    private void removeHeaders(String name) {
        for (Iterator<Header> i = headers.iterator(); i.hasNext(); ) {
            Header header = i.next();
            if (header.getName().equalsIgnoreCase(name)) {
                i.remove();
            }
        }
    }

    public void addHeader(String name, String value) {
        if (!Response.MULTIPLE_VALUE.contains(name.toLowerCase())) {
            removeHeaders(name);
        }
        headers.add(new Header(name, value));
    }

    public long getLongHeader(String name) {
        String value = getHeader(name);
        if (value == null) {
            return -1;
        }
        return Long.parseLong(value);
    }

    // -- ServletRequest --

    @Override public Object getAttribute(String name) {
        return attributes.get(name);
    }

    @Override public Enumeration<String> getAttributeNames() {
        return new IteratorEnumeration<>(attributes.keySet());
    }

    @Override public String getCharacterEncoding() {
        if (encoding != null) {
            return encoding;
        }
        String contentType = getHeader("Content-Type");
        if (contentType == null) {
            return null;
        }
        // Get charset parameter
        StringTokenizer st = new StringTokenizer(contentType, "; ");
        while (st.hasMoreTokens()) {
            String token = st.nextToken();
            int ei = token.indexOf('=');
            if (ei != -1) {
                String key = token.substring(0, ei);
                if ("charset".equals(key)) {
                    String value = token.substring(ei + 1);
                    return unquote(value);
                }
            }
        }
        if (contentType.startsWith("application/x-www-form-urlencoded")) {
            // See servlet 4.0 section 3.12
            return "US-ASCII";
        }
        return null;
    }

    @Override public void setCharacterEncoding(String encoding) throws UnsupportedEncodingException {
        if (encoding != null) {
            // Check that encoding is supported by InputStreamReader
            if (!Charset.isSupported(encoding)) {
                throw new UnsupportedEncodingException(encoding);
            }
        }
        // OK
        this.encoding = encoding;
    }

    @Override public int getContentLength() {
        return getIntHeader("Content-Length");
    }

    @Override public long getContentLengthLong() {
        return getLongHeader("Content-Length");
    }

    @Override public String getContentType() {
        return getHeader("Content-Type");
    }

    @Override public ServletInputStream getInputStream() {
        switch (inputStreamState) {
            case NONE:
            case GET_INPUT_STREAM_CALLED:
                inputStreamState = InputStreamState.GET_INPUT_STREAM_CALLED;
                return in;
            default:
                throw new IllegalStateException(Context.L10N.getString("err.input_stream_state"));
        }
    }

    @Override public String getParameter(String name) {
        if (!parametersParsed) {
            parseParameters();
        }
        String[] values = parameters.get(name);
        return (values == null || values.length == 0) ? null : values[0];
    }

    @Override public Enumeration<String> getParameterNames() {
        if (!parametersParsed) {
            parseParameters();
        }
        return new IteratorEnumeration<>(parameters.keySet());
    }

    @Override public String[] getParameterValues(String name) {
        if (!parametersParsed) {
            parseParameters();
        }
        return parameters.get(name);
    }

    @Override public Map<String,String[]> getParameterMap() {
        if (!parametersParsed) {
            parseParameters();
        }
        return Collections.unmodifiableMap(parameters);
    }

    /**
     * Makes this request describe the target of an asynchronous dispatch,
     * keeping what it arrived with in the {@code jakarta.servlet.async}
     * attributes (Servlet spec section 9.7.2).
     *
     * @param targetContext the application dispatched to
     * @param requestURI the request URI of the target
     * @param target the mapping of the target
     * @param query the query string given with the target, or null
     */
    void asyncDispatched(Context targetContext, String requestURI, ServletMatch target, String query) {
        if (attributes.get(AsyncContext.ASYNC_REQUEST_URI) == null) {
            attributes.put(AsyncContext.ASYNC_REQUEST_URI, getRequestURI());
            attributes.put(AsyncContext.ASYNC_CONTEXT_PATH, getContextPath());
            attributes.put(AsyncContext.ASYNC_SERVLET_PATH, getServletPath());
            attributes.put(AsyncContext.ASYNC_PATH_INFO, getPathInfo());
            attributes.put(AsyncContext.ASYNC_QUERY_STRING, getQueryString());
            attributes.put(AsyncContext.ASYNC_MAPPING, getHttpServletMapping());
        }
        if (targetContext != context) {
            // Sessions belong to their application: only keep the id if
            // the target has a session of its own under it
            if (sessionId != null
                    && targetContext.getSessionManager().getSession(sessionId) == null) {
                sessionId = null;
                sessionType = null;
            }
            context = targetContext;
            contextPath = targetContext.contextPath;
            // So do users and their roles: only a user the target itself
            // remembers is carried over
            userPrincipal = null;
            if (sessionId != null) {
                restoreFormUser(targetContext.getSessionManager().getSession(sessionId, false));
            }
        }
        dispatchedURI = requestURI;
        match = target;
        if (query != null) {
            if (parametersParsed) {
                // The body may be gone, so add to what was read
                Map<String,List<String>> accum = new LinkedHashMap<>();
                addEncodedParameters(accum, query, "UTF-8");
                for (Map.Entry<String,String[]> entry : parameters.entrySet()) {
                    for (String value : entry.getValue()) {
                        addParameter(accum, entry.getKey(), value);
                    }
                }
                parameters.clear();
                for (Map.Entry<String,List<String>> entry : accum.entrySet()) {
                    parameters.put(entry.getKey(), entry.getValue().toArray(new String[0]));
                }
            } else if (queryString != null) {
                earlierQueries.add(0, queryString);
            }
            queryString = query;
        }
    }

    /**
     * Parse the request parameters (SRV.4.1).
     */
    private void parseParameters() {
        if (parameterFailure != null) {
            throw parameterFailure;
        }
        // Accumulate into Lists first rather than growing a String[] by one
        // element per repeated value (O(k^2) for k values of one name) -
        // see issue #142. Converted to the String[]-valued map the Servlet
        // API contract requires once, below.
        Map<String,List<String>> accum = new LinkedHashMap<>();
        // Parameters specified in query-string
        int count = 0;
        if (queryString != null) {
            count = addLimitedParameters(accum, queryString, "UTF-8", count);
        }
        for (String earlier : earlierQueries) {
            count = addLimitedParameters(accum, earlier, "UTF-8", count);
        }
        // Parameters in x-www-form-urlencoded POST body: only while the
        // body is still the container's to read. Once the servlet has
        // taken the input stream or the reader, the body is its own, and
        // what it has left of it is not the form (Servlet spec section
        // 3.1.1).
        if ("POST".equals(method) && inputStreamState == InputStreamState.NONE) {
            String contentType = getContentType();
            if (contentType != null
                    && contentType.startsWith("application/x-www-form-urlencoded")) {
                ByteArrayOutputStream sink = new ByteArrayOutputStream();
                byte[] buf = new byte[4096];
                try {
                    for (int len = in.read(buf); len != -1; len = in.read(buf)) {
                        sink.write(buf, 0, len);
                    }
                    buf = sink.toByteArray();
                    // The raw body is percent-encoded ASCII; the declared
                    // charset applies to the decoded octets (addParameter)
                    String body = new String(buf, "ISO-8859-1");
                    String formCharset = getFormCharset();
                    addLimitedParameters(accum, body, formCharset, count);
                } catch (IOException e) {
                    events().warn("warn.form_parameters_parse_failed")
                            .attr("reason", e.getMessage()).emit();
                }
            }
        }
        for (Map.Entry<String,List<String>> entry : accum.entrySet()) {
            parameters.put(entry.getKey(), entry.getValue().toArray(new String[0]));
        }
        parametersParsed = true;
    }

    private int addLimitedParameters(Map<String,List<String>> accum, String encoded,
            String charset, int count) {
        int limit = context.maxParameterCount;
        int total = addEncodedParameters(accum, encoded, charset, count,
                limit > 0 ? limit : Integer.MAX_VALUE);
        if (total < 0) {
            parameterFailure = new IllegalStateException(
                    Context.L10N.getString("err.too_many_parameters"));
            throw parameterFailure;
        }
        return total;
    }

    /**
     * Returns the character set used to interpret percent-encoded octets in
     * a form body: the declared or explicitly set character encoding, else
     * the context request character encoding, else ISO-8859-1. The US-ASCII
     * fallback reported by getCharacterEncoding for form bodies is not an
     * explicit declaration.
     */
    private String getFormCharset() {
        String cs = getCharacterEncoding();
        if (cs != null && !"US-ASCII".equalsIgnoreCase(cs)) {
            return cs;
        }
        cs = context.getRequestCharacterEncoding();
        if (cs != null) {
            return cs;
        }
        return "ISO-8859-1";
    }

    /**
     * Adds every name=value pair of an {@code &}-separated, percent-encoded
     * parameter string, skipping empty segments such as those produced by
     * consecutive or trailing ampersands.
     */
    static void addEncodedParameters(Map<String,List<String>> parameters, String encoded,
            String charset) {
        addEncodedParameters(parameters, encoded, charset, 0, Integer.MAX_VALUE);
    }

    /**
     * As above, stopping once {@code count} parameters plus those added would
     * pass {@code limit}.
     *
     * @return the new count, or -1 if the limit was passed
     */
    private static int addEncodedParameters(Map<String,List<String>> parameters, String encoded,
            String charset, int count, int limit) {
        int len = encoded.length();
        int start = 0;
        while (start <= len) {
            int end = encoded.indexOf('&', start);
            if (end < 0) {
                end = len;
            }
            if (end > start) {
                if (count >= limit) {
                    return -1;
                }
                count++;
                addEncodedParameter(parameters, encoded.substring(start, end), charset);
            }
            start = end + 1;
        }
        return count;
    }

    static void addParameter(Map<String,List<String>> parameters, String param) {
        addEncodedParameter(parameters, param, "UTF-8");
    }

    static void addEncodedParameter(Map<String,List<String>> parameters, String param, String charset) {
        try {
            param = URLDecoder.decode(param, charset);
        } catch (UnsupportedEncodingException e) {
            RuntimeException e2 = new RuntimeException(charset + " not supported");
            e2.initCause(e);
            throw e2;
        }
        String paramName = param;
        String paramValue = null;
        int ei = param.indexOf('=');
        if (ei != -1) {
            paramName = param.substring(0, ei);
            paramValue = param.substring(ei + 1);
        }
        if (paramName.length() == 0) {
            return;
        }
        addParameter(parameters, paramName, paramValue);
    }

    static void addParameter(Map<String,List<String>> parameters, String name, String value) {
        List<String> values = parameters.get(name);
        if (values == null) {
            values = new ArrayList<>();
            parameters.put(name, values);
        }
        values.add(value);
    }

    @Override public String getProtocol() {
        return getHTTPVersion().toString();
    }

    @Override public String getScheme() {
        return getHTTPScheme();
    }

    @Override public String getServerName() {
        String host = getHeader("Host");
        if (host == null) {
            host = getLocalName();
            if (host == null) {
                host = getLocalAddr();
            }
        } else {
            int ci = hostPortSeparator(host);
            if (ci >= 0) {
                host = host.substring(0, ci);
            }
        }
        return host;
    }

    @Override public int getServerPort() {
        String host = getHeader("Host");
        if (host != null) {
            int port = hostPort(host);
            if (port != -1) {
                return port;
            }
        }
        return getLocalPort();
    }

    @Override public BufferedReader getReader() throws IOException {
        switch (inputStreamState) {
            case NONE:
            case GET_READER_CALLED:
                String charset = getCharacterEncoding();
                if (charset == null) {
                    // See servlet 4.0 section 3.12
                    charset = context.getRequestCharacterEncoding();
                    if (charset == null) {
                        charset = "ISO-8859-1";
                    }
                }
                inputStreamState = InputStreamState.GET_READER_CALLED;
                return new BufferedReader(new InputStreamReader(in, charset));
            default:
                throw new IllegalStateException(Context.L10N.getString("err.input_stream_state"));
        }
    }

    @Override public String getRemoteAddr() {
        InetSocketAddress remoteAddress = getRemoteSocketAddress();
        if (remoteAddress != null) {
            return remoteAddress.getAddress().getHostAddress();
        }
        return null;
    }

    @Override public String getRemoteHost() {
        InetSocketAddress remoteAddress = getRemoteSocketAddress();
        if (remoteAddress != null) {
            return remoteAddress.getHostName();
        }
        return null;
    }

    @Override public void setAttribute(String name, Object value) {
        Object oldValue = attributes.put(name, value);
        ServletRequestAttributeEvent event =
            new ServletRequestAttributeEvent(context, this, name, value);
        for (ServletRequestAttributeListener l : context.servletRequestAttributeListeners) {
            if (oldValue == null) {
                l.attributeAdded(event);
            } else {
                l.attributeReplaced(event);
            }
        }
    }

    @Override public void removeAttribute(String name) {
        Object oldValue = attributes.remove(name);
        ServletRequestAttributeEvent event =
            new ServletRequestAttributeEvent(context, this, name, oldValue);
        for (ServletRequestAttributeListener l : context.servletRequestAttributeListeners) {
            l.attributeRemoved(event);
        }
    }

    @Override public Locale getLocale() {
        String acceptLanguage = getHeader("Accept-Language");
        if (acceptLanguage != null) {
            List<AcceptLanguage> locales = getLocales(acceptLanguage);
            if (!locales.isEmpty()) {
                Collections.sort(locales);
                return locales.get(0).toLocale();
            }
        }
        return Locale.getDefault();
    }

    @Override public Enumeration<Locale> getLocales() {
        String acceptLanguage = getHeader("Accept-Language");
        if (acceptLanguage != null) {
            List<AcceptLanguage> locales = getLocales(acceptLanguage);
            if (!locales.isEmpty()) {
                List<Locale> ret = new LinkedList<>();
                for (AcceptLanguage al : locales) {
                    ret.add(al.toLocale());
                }
                return new IteratorEnumeration<>(ret);
            }
        }
        return new IteratorEnumeration<>(Collections.singleton(Locale.getDefault()));
    }

    List<AcceptLanguage> getLocales(String acceptLanguage) {
        List<AcceptLanguage> ret = new LinkedList<>();
        StringTokenizer st = new StringTokenizer(acceptLanguage, ",");
        while (st.hasMoreTokens()) {
            String token = st.nextToken().trim();
            String spec = token;
            double q = 1.0;
            int sci = token.indexOf(';');
            if (sci != -1) {
                spec = token.substring(0, sci);
                String qspec = token.substring(sci + 1).trim();
                if (qspec.startsWith("q=")) {
                    try {
                        q = parseDouble(qspec.substring(2));
                    } catch (NumberFormatException e) {
                        // malformed weight: ignore this language range
                        continue;
                    }
                }
            }
            ret.add(new AcceptLanguage(spec, q));
        }
        return ret;
    }

    /**
     * This method parses an all-numeric double value (i.e. without exponent
     * syntax. It would be easier and faster to use Double.parseDouble.
     */
    static double parseDouble(String text) {
        int di = text.indexOf('.');
        if (di == -1) {
            return (double) Long.parseLong(text);
        } else {
            double d = (double) Long.parseLong(text.substring(0, di));
            int len = text.length() - di;
            for (int i = 1; i < len; i++) {
                char c = text.charAt(di + i);
                int n = Character.digit(c, 10);
                if (n > 0) {
                    d += (n * Math.pow(10.0, -((double) i)));
                }
            }
            return d;
        }
    }

    @Override public boolean isSecure() {
        return secure;
    }

    @Override public RequestDispatcher getRequestDispatcher(String path) {
        // Convert to absolute path
        if (!path.startsWith("/")) {
            String ref = (match.pathInfo == null) ? match.servletPath : match.servletPath + match.pathInfo;
            int si = ref.lastIndexOf('/');
            if (si != -1) {
                ref = ref.substring(0, si + 1);
            }
            path = ref + path;
        }
        return context.getRequestDispatcher(path);
    }

    @SuppressWarnings("deprecation")
    public String getRealPath(String path) {
        // Convert to absolute path
        if (!path.startsWith("/")) {
            String ref = (match.pathInfo == null) ? match.servletPath : match.servletPath + match.pathInfo;
            int si = ref.lastIndexOf('/');
            if (si != -1) {
                ref = ref.substring(0, si + 1);
            }
            path = ref + path;
        }
        return context.getRealPath(path);
    }

    @Override public int getRemotePort() {
        InetSocketAddress remoteAddress = getRemoteSocketAddress();
        if (remoteAddress != null) {
            return remoteAddress.getPort();
        }
        return -1;
    }

    @Override public String getLocalName() {
        InetSocketAddress localAddress = getLocalSocketAddress();
        if (localAddress != null) {
            return localAddress.getHostName();
        }
        return null;
    }

    @Override public String getLocalAddr() {
        InetSocketAddress localAddress = getLocalSocketAddress();
        if (localAddress != null) {
            return localAddress.getAddress().getHostAddress();
        }
        return null;
    }

    @Override public int getLocalPort() {
        InetSocketAddress localAddress = getLocalSocketAddress();
        if (localAddress != null) {
            return localAddress.getPort();
        }
        return -1;
    }

    // -- 3.0 --

    @Override public ServletContext getServletContext() {
        return context;
    }

    @Override public synchronized AsyncContext startAsync() throws IllegalStateException {
        if (!isAsyncSupported()) {
            throw new IllegalStateException("Async not supported for this request");
        }
        if (asyncContext != null && asyncContext.isCompleted()) {
            throw new IllegalStateException("Async already completed");
        }
        asyncContext = new AsyncContextImpl(handler, this, handler.getResponse());
        return asyncContext;
    }

    @Override public AsyncContext startAsync(ServletRequest request, ServletResponse response) throws IllegalStateException {
        if (!isAsyncSupported()) {
            throw new IllegalStateException("Async not supported for this request");
        }
        ServletRequest innerRequest = request;
        while (innerRequest instanceof ServletRequestWrapper) {
            innerRequest = ((ServletRequestWrapper) innerRequest).getRequest();
        }
        if (innerRequest != this) {
            throw new IllegalStateException("Request must wrap this request");
        }
        ServletResponse innerResponse = response;
        while (innerResponse instanceof ServletResponseWrapper) {
            innerResponse = ((ServletResponseWrapper) innerResponse).getResponse();
        }
        if (innerResponse != handler.getResponse()) {
            throw new IllegalStateException("Response must wrap this response");
        }
        if (asyncContext != null && asyncContext.isCompleted()) {
            throw new IllegalStateException("Async already completed");
        }
        asyncContext = new AsyncContextImpl(handler, this, handler.getResponse(), request, response);
        return asyncContext;
    }

    @Override public boolean isAsyncStarted() {
        return asyncContext != null && !asyncContext.isCompleted();
    }

    @Override public boolean isAsyncSupported() {
        // Check if the target servlet supports async
        if (match != null && match.servletDef != null) {
            return match.servletDef.asyncSupported;
        }
        // Default to supporting async
        return true;
    }

    @Override public AsyncContext getAsyncContext() {
        if (asyncContext == null) {
            throw new IllegalStateException("Async not started");
        }
        return asyncContext;
    }

    @Override public DispatcherType getDispatcherType() {
        return (asyncContext != null && !asyncContext.isCompleted()) ? DispatcherType.ASYNC : DispatcherType.REQUEST;
    }
    
    // -- Servlet 4.0 --
    
    /**
     * Creates a new PushBuilder for HTTP/2 server push functionality.
     * 
     * <p>Server push allows the server to proactively send resources that the client
     * will likely request, reducing round-trip latency. This is only supported on
     * HTTP/2 connections.
     * 
     * <p>If server push is not supported (e.g., on HTTP/1.x connections), this method
     * returns null.
     * 
     * @return a new PushBuilder instance, or null if server push is not supported
     * @since Servlet 4.0
     */
    @Deprecated
    @Override
    public PushBuilder newPushBuilder() {
        // Check if server push is supported
        if (!handler.supportsServerPush()) {
            return null;
        }
        return new ServletPushBuilder(handler, this);
    }

    /**
     * Remove quotes from a quoted string.
     */
    private String unquote(String text) {
        if (text != null) {
            int len = text.length();
            if (len > 1 && text.charAt(0) == '"' && text.charAt(len - 1) == '"') {
                text = text.substring(1, len - 1);
            }
        }
        return text;
    }

    /**
     * Static utility method to remove quotes from a quoted string.
     * Used by other classes in the servlet package.
     */
    static String unq(String text) {
        if (text != null) {
            int len = text.length();
            if (len > 1 && text.charAt(0) == '"' && text.charAt(len - 1) == '"') {
                text = text.substring(1, len - 1);
            }
        }
        return text;
    }

    @Override
    public String getRequestId() {
        return requestId;
    }

    @Override
    public String getProtocolRequestId() {
        return protocolRequestId;
    }

    @Override
    public ServletConnection getServletConnection() {
        ServletConnection conn = servletConnection;
        if (conn == null) {
            servletConnection = conn = new RequestServletConnection(this);
        }
        return conn;
    }

    // -- Debugging --

    public String toString() {
        return String.format("%s %s %s", method, requestTarget, getProtocol());
    }

}
