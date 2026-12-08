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
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletRequestWrapper;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;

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
    // Whether the target is another application than the request's own
    private boolean foreign;
    // The request to ask who the user is, or null for the wrapped one
    private Request userSource;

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
     * Notes the application dispatched to. A user and their roles belong to
     * the application that authenticated them, so another one sees none.
     */
    void dispatchedTo(Context target) {
        boolean leftHome = false;
        ServletRequest current = getRequest();
        while (current instanceof ServletRequestWrapper) {
            if (current instanceof FilterRequest && ((FilterRequest) current).foreign) {
                leftHome = true;
            }
            current = ((ServletRequestWrapper) current).getRequest();
        }
        if (current instanceof Request) {
            Request home = (Request) current;
            foreign = home.context != target;
            if (!foreign && leftHome) {
                userSource = home;
            }
        }
    }

    @Override public String getRemoteUser() {
        if (foreign) {
            return null;
        }
        return userSource != null ? userSource.getRemoteUser() : super.getRemoteUser();
    }

    @Override public Principal getUserPrincipal() {
        if (foreign) {
            return null;
        }
        return userSource != null ? userSource.getUserPrincipal() : super.getUserPrincipal();
    }

    @Override public boolean isUserInRole(String role) {
        if (foreign) {
            return false;
        }
        return userSource != null ? userSource.isUserInRole(role) : super.isUserInRole(role);
    }

    @Override public String getAuthType() {
        if (foreign) {
            return null;
        }
        return userSource != null ? userSource.getAuthType() : super.getAuthType();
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
