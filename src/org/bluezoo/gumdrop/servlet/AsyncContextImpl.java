/*
 * AsyncContextImpl.java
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

package org.bluezoo.gumdrop.servlet;

import jakarta.servlet.AsyncContext;
import jakarta.servlet.AsyncEvent;
import jakarta.servlet.AsyncListener;
import jakarta.servlet.ServletContext;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServletRequest;

import org.bluezoo.gumdrop.telemetry.EventLogger;
import org.bluezoo.gumdrop.telemetry.TelemetryConfig;

import java.io.IOException;
import java.text.MessageFormat;
import java.util.ArrayList;
import java.util.List;
import java.util.ResourceBundle;
import java.util.logging.Logger;

/**
 * Implementation of the Servlet 3.0+ AsyncContext interface.
 *
 * <p>This allows servlets to perform asynchronous processing by deferring
 * the response completion until a later time (possibly in a different thread).
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
class AsyncContextImpl implements AsyncContext {

    private static final Logger LOGGER = Logger.getLogger(AsyncContextImpl.class.getName());

    private EventLogger events() {
        TelemetryConfig telemetry = handler != null ? handler.getTelemetryConfig() : new TelemetryConfig();
        return telemetry.getLogger(AsyncContextImpl.class, L10N);
    }
    private static final ResourceBundle L10N =
            ResourceBundle.getBundle("org.bluezoo.gumdrop.servlet.L10N");
    private static final long DEFAULT_TIMEOUT = 30000L; // 30 seconds

    private final ServletHandler handler;
    private final Request request;
    private final Response response;
    private final ServletRequest originalRequest;
    private final ServletResponse originalResponse;
    private final Container container;
    private final List<AsyncListener> listeners = new ArrayList<>();
    
    private long timeout = DEFAULT_TIMEOUT;
    private volatile boolean completed = false;
    private volatile boolean dispatching = false;
    private AsyncTimeoutHandle timeoutHandle;

    AsyncContextImpl(ServletHandler handler, Request request, Response response) {
        this(handler, request, response, request, response);
    }

    AsyncContextImpl(ServletHandler handler, Request request, Response response,
                     ServletRequest originalRequest, ServletResponse originalResponse) {
        this.handler = handler;
        this.request = request;
        this.response = response;
        this.originalRequest = originalRequest;
        this.originalResponse = originalResponse;
        this.container = handler.getContainer();
        
        // Schedule initial timeout
        scheduleTimeout();
    }

    @Override
    public ServletRequest getRequest() {
        return originalRequest;
    }

    @Override
    public ServletResponse getResponse() {
        return originalResponse;
    }

    @Override
    public boolean hasOriginalRequestAndResponse() {
        return originalRequest == request && originalResponse == response;
    }

    @Override
    public void dispatch() {
        // The path within the context, as it was mapped. It is already
        // decoded, so it is not parsed again for a query string.
        HttpServletRequest source = (originalRequest instanceof HttpServletRequest)
                ? (HttpServletRequest) originalRequest : request;
        String path = source.getServletPath();
        String pathInfo = source.getPathInfo();
        if (pathInfo != null) {
            path = path + pathInfo;
        }
        String query = source.getQueryString();
        if (query != null && query.equals(request.getQueryString())) {
            query = null;
        }
        dispatch(request.context, path, false, source.getRequestURI(), query);
    }

    @Override
    public void dispatch(String path) {
        dispatch(request.context, path);
    }

    @Override
    public void dispatch(ServletContext context, String path) {
        dispatch(context, path, true, null, null);
    }

    /**
     * @param parsePath whether the path may carry a query string
     * @param sourceURI the request URI to show, if the path was not given
     * @param sourceQuery the query string to add, if the path was not given
     */
    private void dispatch(final ServletContext context, final String path, final boolean parsePath,
                          final String sourceURI, final String sourceQuery) {
        if (completed) {
            throw new IllegalStateException(L10N.getString("async.already_completed"));
        }
        if (dispatching) {
            throw new IllegalStateException("Already dispatching");
        }
        
        dispatching = true;
        cancelTimeout();
        
        LOGGER.fine(MessageFormat.format(
            L10N.getString("async.dispatching_path"), path));
        
        // Submit dispatch to worker thread pool
        container.getWorkerThreadPool().submit(new Runnable() {
            @Override
            public void run() {
                ClassLoader loader = Thread.currentThread().getContextClassLoader();
                try {
                    // Notify listeners of start
                    notifyListeners(new AsyncEvent(AsyncContextImpl.this, request, response), true);
                    
                    // Get dispatcher for the path
                    Context ctx = (context instanceof Context) ? (Context) context : request.context;
                    ContextRequestDispatcher dispatcher = parsePath
                        ? (ContextRequestDispatcher) ctx.getRequestDispatcher(path)
                        : ctx.getDispatcherForPath(path, null);
                    
                    if (dispatcher != null) {
                        Thread.currentThread().setContextClassLoader(ctx.getContextClassLoader());
                        request.asyncDispatched(ctx,
                                parsePath ? requestURI(ctx, path) : sourceURI,
                                dispatcher.match,
                                parsePath ? dispatcher.queryString : sourceQuery);
                        response.context = ctx;
                        dispatcher.handleAsyncDispatch(request, response);
                    }
                    
                    // Complete after dispatch unless async was started again
                    // (a new AsyncContext replaces this one on the request)
                    if (request.asyncContext == AsyncContextImpl.this) {
                        complete();
                    }
                } catch (Exception e) {
                    events().error("async.error_dispatch").thrown(e).emit();
                    try {
                        notifyError(e);
                    } catch (Exception ex) {
                        events().error("async.error_listener").thrown(ex).emit();
                    }
                } finally {
                    Thread.currentThread().setContextClassLoader(loader);
                }
            }
        });
    }

    private static String requestURI(Context context, String path) {
        int end = 0;
        while (end < path.length() && path.charAt(end) != '?' && path.charAt(end) != '#') {
            end++;
        }
        String contextPath = "/".equals(context.contextPath) ? "" : context.contextPath;
        return contextPath + path.substring(0, end);
    }

    @Override
    public void complete() {
        if (completed) {
            return; // Already completed, ignore
        }
        
        completed = true;
        cancelTimeout();
        
        LOGGER.fine(L10N.getString("async.completing"));
        
        try {
            // Notify listeners
            notifyComplete();
            request.deleteParts();
            
            // Flush and close response
            response.flushBuffer();
            response.endResponse();
            
            LOGGER.fine(L10N.getString("async.completed"));
        } catch (IOException e) {
            events().error("async.error_flush").thrown(e).emit();
        }
    }

    @Override
    public void start(Runnable run) {
        if (completed) {
            throw new IllegalStateException(L10N.getString("async.already_completed"));
        }
        
        // Run the task in the worker thread pool
        container.getWorkerThreadPool().submit(new Runnable() {
            @Override
            public void run() {
                try {
                    run.run();
                } catch (Exception e) {
                    events().error("async.error_task").thrown(e).emit();
                    try {
                        notifyError(e);
                    } catch (Exception ex) {
                        events().error("async.error_listener").thrown(ex).emit();
                    }
                }
            }
        });
    }

    @Override
    public void addListener(AsyncListener listener) {
        listeners.add(listener);
    }

    @Override
    public void addListener(AsyncListener listener, ServletRequest request, ServletResponse response) {
        // Store the request/response with the listener for event creation
        listeners.add(new AsyncListenerWrapper(listener, request, response));
    }

    @Override
    public <T extends AsyncListener> T createListener(Class<T> clazz) throws ServletException {
        try {
            return clazz.getDeclaredConstructor().newInstance();
        } catch (Exception e) {
            throw new ServletException("Cannot create listener", e);
        }
    }

    @Override
    public void setTimeout(long timeout) {
        this.timeout = timeout;
        LOGGER.fine(MessageFormat.format(
            L10N.getString("async.set_timeout"), timeout));
        
        // Reschedule timeout with new value
        cancelTimeout();
        if (timeout > 0 && !completed) {
            scheduleTimeout();
        }
    }

    @Override
    public long getTimeout() {
        return timeout;
    }

    boolean isCompleted() {
        return completed;
    }

    private void scheduleTimeout() {
        if (timeout <= 0) {
            return;
        }
        
        AsyncTimeoutScheduler scheduler = container.getAsyncTimeoutScheduler();
        if (scheduler != null) {
            timeoutHandle = scheduler.schedule(timeout, new AsyncTimeoutCallback() {
                @Override
                public void onTimeout() {
                    handleTimeout();
                }
            });
            
            LOGGER.fine(MessageFormat.format(
                L10N.getString("async.scheduled_timeout"), timeout));
        }
    }

    private void cancelTimeout() {
        if (timeoutHandle != null) {
            timeoutHandle.cancel();
            timeoutHandle = null;
            LOGGER.fine(L10N.getString("async.cancelled_timeout"));
        }
    }

    /** Package-private so that tests can fire the timeout without waiting for it. */
    void handleTimeout() {
        if (completed) {
            return;
        }
        
        LOGGER.fine(MessageFormat.format(
            L10N.getString("async.timeout"), timeout));
        
        try {
            // Notify listeners - they may handle the timeout
            boolean handled = notifyTimeout();
            
            if (!handled) {
                // No listener handled the timeout, complete with error
                events().warn("async.timeout_no_handler").emit();
                if (!response.isCommitted()) {
                    response.sendError(500, L10N.getString("async.timeout_error"));
                }
                complete();
            }
        } catch (Exception e) {
            events().error("async.error_timeout").thrown(e).emit();
            complete();
        }
    }

    private void notifyComplete() {
        AsyncEvent event = new AsyncEvent(this, request, response);
        for (AsyncListener listener : listeners) {
            try {
                if (listener instanceof AsyncListenerWrapper) {
                    AsyncListenerWrapper wrapper = (AsyncListenerWrapper) listener;
                    event = new AsyncEvent(this, wrapper.request, wrapper.response);
                    wrapper.listener.onComplete(event);
                } else {
                    listener.onComplete(event);
                }
            } catch (Exception e) {
                events().warn("async.error_listener").thrown(e).emit();
            }
        }
    }

    private boolean notifyTimeout() throws IOException {
        AsyncEvent event = new AsyncEvent(this, request, response);
        boolean handled = false;
        for (AsyncListener listener : listeners) {
            try {
                if (listener instanceof AsyncListenerWrapper) {
                    AsyncListenerWrapper wrapper = (AsyncListenerWrapper) listener;
                    event = new AsyncEvent(this, wrapper.request, wrapper.response);
                    wrapper.listener.onTimeout(event);
                } else {
                    listener.onTimeout(event);
                }
                // If any listener handles the timeout (doesn't throw), consider it handled
                handled = true;
            } catch (Exception e) {
                events().warn("async.error_listener").thrown(e).emit();
            }
        }
        return handled;
    }

    private void notifyError(Throwable t) throws IOException {
        AsyncEvent event = new AsyncEvent(this, request, response, t);
        for (AsyncListener listener : listeners) {
            try {
                if (listener instanceof AsyncListenerWrapper) {
                    AsyncListenerWrapper wrapper = (AsyncListenerWrapper) listener;
                    event = new AsyncEvent(this, wrapper.request, wrapper.response, t);
                    wrapper.listener.onError(event);
                } else {
                    listener.onError(event);
                }
            } catch (Exception e) {
                events().warn("async.error_listener").thrown(e).emit();
            }
        }
    }

    private void notifyListeners(AsyncEvent event, boolean startAsync) throws IOException {
        for (AsyncListener listener : listeners) {
            try {
                if (startAsync) {
                    listener.onStartAsync(event);
                }
            } catch (Exception e) {
                events().warn("async.error_listener").thrown(e).emit();
            }
        }
    }

    /**
     * Wrapper to associate a listener with specific request/response.
     */
    private static class AsyncListenerWrapper implements AsyncListener {
        final AsyncListener listener;
        final ServletRequest request;
        final ServletResponse response;

        AsyncListenerWrapper(AsyncListener listener, ServletRequest request, ServletResponse response) {
            this.listener = listener;
            this.request = request;
            this.response = response;
        }

        @Override
        public void onComplete(AsyncEvent event) throws IOException {
            listener.onComplete(event);
        }

        @Override
        public void onTimeout(AsyncEvent event) throws IOException {
            listener.onTimeout(event);
        }

        @Override
        public void onError(AsyncEvent event) throws IOException {
            listener.onError(event);
        }

        @Override
        public void onStartAsync(AsyncEvent event) throws IOException {
            listener.onStartAsync(event);
        }
    }

}

