/*
 * FilterRequest.java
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

import org.bluezoo.gumdrop.util.IteratorEnumeration;

import java.security.Principal;
import java.util.Collections;
import java.util.Enumeration;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import jakarta.servlet.DispatcherType;
import jakarta.servlet.ServletContext;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletRequestWrapper;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpSession;

/**
 * A wrapper request used to wrap requests during forward and include.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
class FilterRequest extends HttpServletRequestWrapper {

    final String uri;
    final String contextPath;
    final ServletMatch match;
    final String queryString;
    final Map<String,Object> attrs;
    final DispatcherType dispatcherType;
    Map<String,String[]> parameters;
    boolean parametersParsed;
    // The application dispatched to, if it is not the request's own
    private Context foreign;
    // The container's request, once the dispatch has left its application
    private Request home;

    FilterRequest(HttpServletRequest request, String uri, String contextPath, ServletMatch match, String queryString, Map<String,Object> attrs, DispatcherType dispatcherType) {
        super(request);
        this.uri = uri;
        this.contextPath = contextPath;
        this.match = match;
        this.queryString = queryString;
        this.attrs = attrs;
        parameters = new LinkedHashMap<String,String[]>();
        this.dispatcherType = dispatcherType;
    }

    /**
     * Notes the application dispatched to. Users, roles and sessions belong
     * to one application, so another is not shown those of the request.
     */
    void dispatchedTo(Context target) {
        boolean leftHome = false;
        ServletRequest current = getRequest();
        while (current instanceof ServletRequestWrapper) {
            if (current instanceof FilterRequest && ((FilterRequest) current).foreign != null) {
                leftHome = true;
            }
            current = ((ServletRequestWrapper) current).getRequest();
        }
        if (current instanceof Request) {
            Request request = (Request) current;
            if (request.context != target) {
                foreign = target;
                home = request;
            } else if (leftHome) {
                home = request;
            }
        }
    }

    @Override public ServletContext getServletContext() {
        if (foreign != null) {
            return foreign;
        }
        return home != null ? home.getServletContext() : super.getServletContext();
    }

    @Override public HttpSession getSession(boolean create) {
        if (foreign != null) {
            return home.getSession(foreign, create);
        }
        return home != null ? home.getSession(create) : super.getSession(create);
    }

    @Override public HttpSession getSession() {
        return getSession(true);
    }

    @Override public String changeSessionId() {
        if (foreign == null) {
            return home != null ? home.changeSessionId() : super.changeSessionId();
        }
        HttpSession session = home.getSession(foreign, false);
        if (session == null) {
            throw new IllegalStateException("No session associated with request");
        }
        return home.changeSessionId(foreign, session.getId());
    }

    @Override public boolean isRequestedSessionIdValid() {
        if (foreign == null) {
            return home != null ? home.isRequestedSessionIdValid() : super.isRequestedSessionIdValid();
        }
        String id = getRequestedSessionId();
        return id != null && foreign.getSessionManager().getSession(id) != null;
    }

    @Override public String getRemoteUser() {
        if (foreign != null) {
            return null;
        }
        return home != null ? home.getRemoteUser() : super.getRemoteUser();
    }

    @Override public Principal getUserPrincipal() {
        if (foreign != null) {
            return null;
        }
        return home != null ? home.getUserPrincipal() : super.getUserPrincipal();
    }

    @Override public boolean isUserInRole(String role) {
        if (foreign != null) {
            return false;
        }
        return home != null ? home.isUserInRole(role) : super.isUserInRole(role);
    }

    @Override public String getAuthType() {
        if (foreign != null) {
            return null;
        }
        return home != null ? home.getAuthType() : super.getAuthType();
    }

    @Override public String getRequestURI() {
        return uri;
    }

    @Override public String getContextPath() {
        return contextPath;
    }

    @Override public String getServletPath() {
        return match.servletPath;
    }

    @Override public String getPathInfo() {
        return match.pathInfo;
    }

    @Override public String getQueryString() {
        return queryString;
    }

    @Override public Object getAttribute(String name) {
        Object ret = super.getAttribute(name);
        if (ret == null) {
            ret = attrs.get(name);
        }
        return ret;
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
        return new IteratorEnumeration<String>(parameters.keySet());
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
        return parameters;
    }

    /**
     * Parse the request parameters (SRV.4.1, SRV.8.1.1).
     */
    private void parseParameters() {
        // Accumulate into Lists first rather than growing a String[] by one
        // element per repeated value (O(k^2) for k values of one name) -
        // see issue #142. Converted to the String[]-valued map the Servlet
        // API contract requires once, below.
        Map<String,List<String>> accum = new LinkedHashMap<>();
        // Parameters specified in query-string
        if (queryString != null) {
            Request.addEncodedParameters(accum, queryString, "UTF-8");
        }
        // Parameters specified in original request
        Map<String,String[]> originalParameters = super.getParameterMap();
        for (Iterator<Map.Entry<String,String[]>> i = originalParameters.entrySet().iterator(); i.hasNext(); ) {
            Map.Entry<String,String[]> entry = i.next();
            String key = entry.getKey();
            String[] values = entry.getValue();
            for (int j = 0; j < values.length; j++) {
                Request.addParameter(accum, key, values[j]);
            }
        }
        Map<String,String[]> built = new LinkedHashMap<>();
        for (Map.Entry<String,List<String>> entry : accum.entrySet()) {
            built.put(entry.getKey(), entry.getValue().toArray(new String[0]));
        }
        parameters = Collections.unmodifiableMap(built);
        parametersParsed = true;
    }

    @Override public DispatcherType getDispatcherType() {
        return dispatcherType;
    }

}
