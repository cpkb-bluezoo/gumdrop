/*
 * ContextRequestDispatcher.java
 * Copyright (C) 2005 Chris Burdess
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

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.ObjectOutputStream;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import jakarta.servlet.DispatcherType;
import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.RequestDispatcher;
import jakarta.servlet.Servlet;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletRequestWrapper;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.UnavailableException;
import jakarta.servlet.annotation.ServletSecurity;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletMapping;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;

import java.util.logging.Level;
import java.util.logging.Logger;
import java.text.MessageFormat;
import java.util.ResourceBundle;

/**
 * The handler chain for a request.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
class ContextRequestDispatcher implements RequestDispatcher, FilterChain {

        private static final ResourceBundle L10N = ResourceBundle.getBundle("org.bluezoo.gumdrop.servlet.L10N");
private static final Logger LOGGER = Logger.getLogger(ContextRequestDispatcher.class.getName());

    final Context context;
    final ServletMatch match;
    final String queryString;
    final List<FilterMatch> filterMatches;
    final boolean named;
    int index; // current index of this dispatcher in the filter list
    boolean errorSent;
    DispatcherType mode;
    Request originalRequest;
    Response originalResponse;

    ContextRequestDispatcher(Context context, ServletMatch match, String queryString, List<FilterMatch> filterMatches, boolean named) {
        this.context = context;
        this.match = match;
        this.queryString = queryString;
        this.filterMatches = filterMatches;
        this.named = named;
        index = 0;
        mode = DispatcherType.REQUEST;
    }

    // Called by worker
    void handleRequest(Request request, Response response) throws ServletException, IOException {
        if (LOGGER.isLoggable(Level.FINEST)) {
            String servletName = (match.servletDef != null) ? match.servletDef.name : "null";
            String servletClass = (match.servletDef != null) ? match.servletDef.className : "null";
            LOGGER.finest(MessageFormat.format(L10N.getString("debug.dispatch_request"),
                    request.getRequestURI(),
                    match.servletPath,
                    match.pathInfo,
                    servletName,
                    servletClass,
                    request.getQueryString(),
                    match.mappingMatch));
        }
        
        originalRequest = request;
        originalResponse = response;
        String path = request.match.pathInfo == null ? request.match.servletPath
                : request.match.servletPath + request.match.pathInfo;
        if (request.isFormLogin(path)) {
            request.formLogin(response);
            return;
        }
        if (!context.authentication || authorize(request, response)) {
            doFilter(request, response);
        }
    }

    /**
     * Runs the target of an asynchronous dispatch. Security constraints
     * apply to the request as it arrived and not to dispatches within the
     * application (Servlet spec section 13.2), so they are not checked.
     */
    void handleAsyncDispatch(Request request, Response response) throws ServletException, IOException {
        originalRequest = request;
        originalResponse = response;
        mode = DispatcherType.ASYNC;
        doFilter(request, response);
    }

    // -- RequestDispatcher --

    @Override public void forward(ServletRequest request, ServletResponse response) throws ServletException, IOException {
        if (response.isCommitted()) {
            // SRV.8.4
            String message = Context.L10N.getString("err.committed");
            throw new IllegalStateException(message);
        }

        if (request instanceof HttpServletRequest) {
            HttpServletRequest hq = (HttpServletRequest) request;
            ServletMatch match = this.match;

            if (named) {
                // We need to populate the match values for the request
                HttpServletMapping hsm = hq.getHttpServletMapping();
                match = new ServletMatch();
                match.servletDef = this.match.servletDef;
                // A named dispatcher has no path of its own: the request
                // keeps the path and the mapping it arrived with
                // (Servlet spec section 9.4.2)
                match.mappingMatch = hsm.getMappingMatch();
                match.pattern = hsm.getPattern();
                match.matchValue = hsm.getMatchValue();
                match.servletPath = hq.getServletPath();
                match.pathInfo = hq.getPathInfo();
            }

            // SRV.8.4.1, SRV.8.4.2
            String contextPath = context.contextPath;
            StringBuilder uri = new StringBuilder(contextPath);
            if (match.servletPath != null) {
                uri.append(match.servletPath);
            }
            if (match.pathInfo != null) {
                uri.append(match.pathInfo);
            }
            Map<String,Object> attrs = new HashMap<String,Object>();
            attrs.put("jakarta.servlet.forward.request_uri", hq.getRequestURI());
            attrs.put("jakarta.servlet.forward.context_path", hq.getContextPath());
            attrs.put("jakarta.servlet.forward.servlet_path", hq.getServletPath());
            attrs.put("jakarta.servlet.forward.path_info", hq.getPathInfo());
            attrs.put("jakarta.servlet.forward.query_string", hq.getQueryString());
            request = new FilterRequest(hq, uri.toString(), contextPath, match, queryString, attrs, DispatcherType.FORWARD);
            ((FilterRequest) request).dispatchedTo(context);
        }
        DispatcherType oldMode = mode;
        mode = DispatcherType.FORWARD;
        doFilter(request, response);
        mode = oldMode;
    }

    @Override public void include(ServletRequest request, ServletResponse response) throws ServletException, IOException {
        if (request instanceof HttpServletRequest) {
            HttpServletRequest hq = (HttpServletRequest) request;
            ServletMatch match = this.match;

            if (named) {
                // We need to populate the match values for the request
                HttpServletMapping hsm = hq.getHttpServletMapping();
                match = new ServletMatch();
                match.servletDef = this.match.servletDef;
                // A named dispatcher has no path of its own: the request
                // keeps the path and the mapping it arrived with
                // (Servlet spec section 9.4.2)
                match.mappingMatch = hsm.getMappingMatch();
                match.pattern = hsm.getPattern();
                match.matchValue = hsm.getMatchValue();
                match.servletPath = hq.getServletPath();
                match.pathInfo = hq.getPathInfo();
            }

            // SRV.8.3.1
            String contextPath = context.contextPath;
            StringBuilder uri = new StringBuilder(contextPath);
            if (match.servletPath != null) {
                uri.append(match.servletPath);
            }
            if (match.pathInfo != null) {
                uri.append(match.pathInfo);
            }
            Map<String,Object> attrs = new HashMap<String,Object>();
            attrs.put("jakarta.servlet.include.request_uri", hq.getRequestURI());
            attrs.put("jakarta.servlet.include.context_path", hq.getContextPath());
            attrs.put("jakarta.servlet.include.servlet_path", hq.getServletPath());
            attrs.put("jakarta.servlet.include.path_info", hq.getPathInfo());
            attrs.put("jakarta.servlet.include.query_string", hq.getQueryString());
            request = new FilterRequest(hq, uri.toString(), contextPath, match, queryString, attrs, DispatcherType.INCLUDE);
            ((FilterRequest) request).dispatchedTo(context);
        }
        if (response instanceof HttpServletResponse) {
            HttpServletResponse hr = (HttpServletResponse) response;
            // SRV.8.3
            response = new FilterResponse(hr, true);
        }
        DispatcherType oldMode = mode;
        mode = DispatcherType.INCLUDE;
        doFilter(request, response);
        mode = oldMode;
    }

    // -- FilterChain --

    @Override public void doFilter(ServletRequest request, ServletResponse response) throws ServletException, IOException {
        ServletResponse filterResponse =
            (response instanceof HttpServletResponse)
            ? new FilterResponse((HttpServletResponse) response)
            : response;
        String servletName = null;
        Servlet servlet = null;
        // Get original request
        ServletRequest cur = request;
        while (cur != null && (cur instanceof ServletRequestWrapper)) {
            cur = ((ServletRequestWrapper) cur).getRequest();
        }
        Request r = (Request) cur;
        try {
            boolean handled = false;
            if (index < filterMatches.size()) {
                FilterMatch filterMatch = null;
                // Get next filter matching mode
                do {
                    filterMatch = filterMatches.get(index++);
                    handled = filterMatch.filterMapping.matches(mode);
                } while (!handled && index < filterMatches.size());
                if (handled) {
                    // apply matching filter
                    // Filters are already loaded
                    FilterDef filterDef = filterMatch.filterDef;
                    servletName = filterDef.name;
                    try {
                        Filter filter = context.loadFilter(filterDef);
                        filter.doFilter(request, filterResponse, this);
                    } catch (UnavailableException e) {
                        if (e.isPermanent()) {
                            filterDef.unavailableUntil = -1L;
                        } else {
                            filterDef.unavailableUntil = System.currentTimeMillis() + ((long) e.getUnavailableSeconds() * 1000L);
                        }
                        throw e;
                    }
                    handled = true;
                }
                // otherwise fall through to servlet
            }
            if (!handled) {
                ServletDef servletDef = match.servletDef;
                servletName = servletDef.name;
                try {
                    // Servlet may be loaded or not
                    servlet = context.loadServlet(servletDef);
                    ServletRequest serviceRequest = request;
                    if (r.isExtendedConnectWebSocket() && servlet instanceof HttpServlet) {
                        // HttpServlet.service() selects doGet/doPost by the
                        // method it reads first, and answers 501 for CONNECT.
                        // Show it GET once; the application then sees CONNECT.
                        serviceRequest = new ExtendedConnectRequest((HttpServletRequest) request);
                    }
                    servlet.service(serviceRequest, filterResponse);
                } catch (UnavailableException e) {
                    if (e.isPermanent()) {
                        servletDef.unavailableUntil = -1L;
                    } else {
                        servletDef.unavailableUntil = System.currentTimeMillis() + ((long) e.getUnavailableSeconds() * 1000L);
                    }
                    throw e;
                }
            }
            // Async handling is done in RequestHandler - no action needed here
        } catch (Exception e) {
            // If async is started, the error should be handled by the async context
            // Otherwise, proceed with normal error handling
            if (!errorSent) {
                if (originalResponse != null && !originalResponse.committed) {
                    originalResponse.reset();
                    if (e instanceof UnavailableException) {
                        UnavailableException ue = (UnavailableException) e;
                        int retryAfter = ue.getUnavailableSeconds();
                        if (!ue.isPermanent() && retryAfter > -1) {
                            originalResponse.setIntHeader("Retry-After", retryAfter);
                            originalResponse.sendError(503, null, servletName, e);
                        } else {
                            originalResponse.sendError(500, null, servletName, e);
                        }
                    } else {
                        originalResponse.sendError(500, null, servletName, e);
                    }
                }
                // context.log(servletName, e);
                errorSent = true;
            }
            // Rethrow the exception
            if (e instanceof UnavailableException) {
                UnavailableException ue = (UnavailableException) e;
                if (ue.isPermanent()) {
                    // SRV.2.3.3.2
                    synchronized (context) {
                        servlet.destroy();
                        context.servlets.remove(servletName);
                        context.servletDefs.remove(servletName);
                    }
                }
                throw (UnavailableException) e;
            } else if (e instanceof ServletException) {
                throw (ServletException) e;
            } else if (e instanceof IOException) {
                throw (IOException) e;
            } else if (e instanceof RuntimeException) {
                throw (RuntimeException) e;
            }
        }
        if (!errorSent && (filterResponse instanceof FilterResponse)) {
            // An error status set with setStatus and no body to go with
            // it gets the error page for that status. A servlet that
            // went on to write a body has made its own response:
            // sendError would throw that body away.
            int sc = ((FilterResponse) filterResponse).code;
            if (sc > 399 && originalResponse != null && !originalResponse.committed
                    && !originalResponse.isBodyOpened()) {
                originalResponse.sendError(sc, null, servletName, null);
            }
        }
    }

    boolean authorize(Request request, Response response) throws ServletException, IOException {
        String path =
            (request.match.pathInfo == null)
            ? request.match.servletPath
            : request.match.servletPath + request.match.pathInfo;
        AuthState authState = new AuthState();

        ServletDef servletDef = request.match.servletDef;
        if (servletDef.servletSecurity != null) {
            for (SecurityConstraint sc : servletDef.servletSecurity) {
                if (!sc.matches(request.getSecurityMethod(), path)) {
                    continue;
                }
                if (!enforceSecurityConstraint(sc, request, response, authState)) {
                    return false;
                }
            }
        }

        SecurityConstraintIndex index = context.securityConstraintIndex();
        if (!index.forEachPathCandidate(path, new SecurityConstraintIndex.PathCandidate() {
            @Override
            public boolean accept(int i) throws ServletException, IOException {
                SecurityConstraint sc = index.constraintAt(i);
                if (!sc.matches(request.getSecurityMethod(), path)) {
                    return true;
                }
                return enforceSecurityConstraint(sc, request, response, authState);
            }
        })) {
            return false;
        }
        return true;
    }

    private static final class AuthState {
        boolean authenticated;
    }

    /**
     * Applies one matched security constraint. Returns false if the
     * response is committed to an error or redirect.
     */
    private boolean enforceSecurityConstraint(SecurityConstraint sc, Request request,
            Response response, AuthState authState) throws ServletException, IOException {
        // Check if HTTPS is required
        if (sc.transportGuarantee != ServletSecurity.TransportGuarantee.NONE && !request.isSecure()) {
            // Redirect to the secure host and port
            if (context.secureHost == null) {
                String message = Context.L10N.getString("http.no_secure_host");
                response.sendError(500, message);
                return false;
            }
            String url = request.getRequestURI();
            String urlQueryString = request.getQueryString();
            if (urlQueryString != null) {
                url = url + "?" + urlQueryString;
            }
            url = "https://" + context.secureHost + url;
            response.sendRedirect(url);
            return false;
        }

        ConstraintRequirement requirement = requirementOf(sc);
        if (requirement == ConstraintRequirement.NONE) {
            // No role restriction imposed by this constraint.
            return true;
        }
        if (requirement == ConstraintRequirement.DENY_ALL) {
            // An empty auth-constraint denies all access.
            response.sendError(HttpServletResponse.SC_FORBIDDEN);
            return false;
        }

        // A role constraint applies: the user must be authenticated.
        if (!authState.authenticated && !request.authenticate(response)) {
            return false; // challenge already sent by authenticate()
        }
        authState.authenticated = true;

        // The user must be a member of at least one permitted role.
        final HttpServletRequest roleRequest = request;
        if (!isRoleAuthorized(sc.authConstraints, new RoleTester() {
            public boolean isUserInRole(String roleName) {
                return roleRequest.isUserInRole(roleName);
            }
        })) {
            // Authenticated but not authorized for this resource.
            response.sendError(HttpServletResponse.SC_FORBIDDEN);
            return false;
        }
        return true;
    }

    /**
     * The effective authorization requirement of a single matched security
     * constraint, independent of any request I/O.
     */
    enum ConstraintRequirement {
        /** The constraint imposes no role restriction (access permitted). */
        NONE,
        /** The constraint denies access to all users (empty auth-constraint). */
        DENY_ALL,
        /** The user must be a member of one of the permitted roles. */
        ROLE
    }

    /**
     * Determines the authorization requirement of a security constraint.
     *
     * <p>A constraint with at least one non-empty role requires role
     * membership. A constraint with no permitted roles denies all access when
     * its empty-role semantic is {@code DENY} (an empty {@code
     * <auth-constraint/>}), otherwise it imposes no restriction (the default
     * when no auth-constraint element is present).
     *
     * @param sc the security constraint
     * @return the requirement
     */
    static ConstraintRequirement requirementOf(SecurityConstraint sc) {
        for (String roleName : sc.authConstraints) {
            if (roleName != null && !roleName.isEmpty()) {
                return ConstraintRequirement.ROLE;
            }
        }
        return (sc.emptyRoleSemantic == ServletSecurity.EmptyRoleSemantic.DENY)
                ? ConstraintRequirement.DENY_ALL
                : ConstraintRequirement.NONE;
    }

    /**
     * Tests whether the current user is a member of a named role.
     */
    interface RoleTester {
        boolean isUserInRole(String roleName);
    }

    /**
     * Returns whether an authenticated user is authorized by an
     * auth-constraint listing the given roles.
     *
     * <p>The special role names {@code "*"} and {@code "**"} match any
     * authenticated user (Servlet 3.1 section 13.8). Null and empty role names
     * are ignored.
     *
     * @param allowedRoles the roles permitted by the constraint
     * @param roleTester tests whether the current user is in a named role
     * @return true if the user is authorized
     */
    static boolean isRoleAuthorized(Iterable<String> allowedRoles,
            RoleTester roleTester) {
        for (String roleName : allowedRoles) {
            if (roleName == null || roleName.isEmpty()) {
                continue;
            }
            if ("*".equals(roleName) || "**".equals(roleName)
                    || roleTester.isUserInRole(roleName)) {
                return true;
            }
        }
        return false;
    }

    public String toString() {
        StringBuffer buf = new StringBuffer(getClass().getName());
        buf.append("[servletPath=");
        buf.append(match.servletPath);
        if (match.pathInfo != null) {
            buf.append(",pathInfo=");
            buf.append(match.pathInfo);
        }
        if (queryString != null) {
            buf.append(",queryString=");
            buf.append(queryString);
        }
        buf.append("]");
        for (FilterMatch filterMatch : filterMatches) {
            buf.append("\n\t");
            buf.append(filterMatch.toString());
        }
        return buf.toString();
    }


    /**
     * Presents the Extended CONNECT WebSocket handshake to
     * {@link HttpServlet#service} as the {@code GET} it is the HTTP/2 and
     * HTTP/3 form of. Only the first {@code getMethod()} call, which is the
     * one {@code HttpServlet} makes to pick its {@code doXxx} method, says
     * {@code GET}; the application's own calls see the wire method.
     */
    private static final class ExtendedConnectRequest extends HttpServletRequestWrapper {
        private boolean dispatched;

        ExtendedConnectRequest(HttpServletRequest request) {
            super(request);
        }

        @Override
        public String getMethod() {
            if (!dispatched) {
                dispatched = true;
                return "GET";
            }
            return super.getMethod();
        }
    }
}
