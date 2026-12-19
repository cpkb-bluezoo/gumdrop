/*
 * RecordingStubEndpoint.java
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

package org.bluezoo.gumdrop.testsupport;

import org.bluezoo.gumdrop.Endpoint;
import org.bluezoo.gumdrop.SecurityInfo;
import org.bluezoo.gumdrop.SelectorLoop;
import org.bluezoo.gumdrop.TimerHandle;
import org.bluezoo.gumdrop.telemetry.TelemetryConfig;
import org.bluezoo.gumdrop.telemetry.Trace;

import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;

/**
 * Test {@link Endpoint} that records outbound protocol lines and signals
 * waiters when a matching line arrives. Used instead of polling
 * {@code Thread.sleep} loops over {@link #getResponses()}.
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public class RecordingStubEndpoint implements Endpoint {

    /**
     * Optional transform applied to outbound bytes before line recording
     * (for example RFC 4978 DEFLATE decompression in tests).
     */
    public interface SendFilter {
        /**
         * @param outbound bytes the protocol handler sent
         * @return bytes to decode as US-ASCII lines
         */
        byte[] filter(byte[] outbound);
    }

    private enum MatchKind {
        STARTS_WITH, CONTAINS, EQUALS
    }

    private static final class LineWaiter {
        final String pattern;
        final MatchKind kind;
        final CountDownLatch latch = new CountDownLatch(1);
        volatile String matchedLine;

        LineWaiter(String pattern, MatchKind kind) {
            this.pattern = pattern;
            this.kind = kind;
        }

        boolean matches(String line) {
            switch (kind) {
                case STARTS_WITH:
                    return line.startsWith(pattern);
                case CONTAINS:
                    return line.contains(pattern);
                case EQUALS:
                    return pattern.equals(line);
                default:
                    return false;
            }
        }
    }

    private final int localPort;
    private final Object lock = new Object();
    private final List<String> lines = new ArrayList<String>();
    private final List<LineWaiter> waiters = new ArrayList<LineWaiter>();
    private boolean open = true;
    private boolean secure;
    private SelectorLoop selectorLoop;
    private SecurityInfo securityInfo;
    private SendFilter sendFilter;
    private final List<TimerHandle> timers = new ArrayList<TimerHandle>();
    private final Map<TimerHandle, Runnable> pendingTimerCallbacks =
            new IdentityHashMap<TimerHandle, Runnable>();

    public RecordingStubEndpoint() {
        this(0);
    }

    public RecordingStubEndpoint(int localPort) {
        this.localPort = localPort;
    }

    public void setSecure(boolean secure) {
        this.secure = secure;
    }

    /**
     * Sets the TLS session details this endpoint reports (null by default).
     *
     * @param securityInfo the mock security info to report
     */
    public void setSecurityInfo(SecurityInfo securityInfo) {
        this.securityInfo = securityInfo;
    }

    /**
     * Wires this stub to a real {@link SelectorLoop} (and, through it, a
     * live {@link org.bluezoo.gumdrop.Gumdrop}) so protocol handlers using
     * this endpoint reach the test's own runtime -- e.g. {@code
     * StorageExecutor}/{@code CryptoExecutor} offload -- instead of having
     * nothing to reach at all. Tests that don't care about that offload
     * never call this and get {@code null}, which is the correct
     * "no runtime available" state.
     *
     * @param selectorLoop the loop backing this endpoint's owning runtime
     */
    public void setSelectorLoop(SelectorLoop selectorLoop) {
        this.selectorLoop = selectorLoop;
    }

    /**
     * Sets a filter for outbound data (cleared with {@code null}).
     *
     * @param sendFilter transform to apply before recording lines
     */
    public void setSendFilter(SendFilter sendFilter) {
        this.sendFilter = sendFilter;
    }

    @Override
    public void send(ByteBuffer data) {
        byte[] bytes = new byte[data.remaining()];
        data.get(bytes);
        if (sendFilter != null) {
            bytes = sendFilter.filter(bytes);
        }
        String payload = new String(bytes, StandardCharsets.US_ASCII);
        synchronized (lock) {
            for (String line : payload.split("\r\n", -1)) {
                if (!line.isEmpty()) {
                    onLine(line);
                }
            }
        }
    }

    private void onLine(String line) {
        lines.add(line);
        Iterator<LineWaiter> i = waiters.iterator();
        while (i.hasNext()) {
            LineWaiter waiter = i.next();
            if (waiter.matches(line)) {
                waiter.matchedLine = line;
                waiter.latch.countDown();
                i.remove();
            }
        }
    }

    /**
     * Clears recorded lines. Call between protocol steps once the
     * previous step's awaited line has been received.
     */
    public void clearResponses() {
        synchronized (lock) {
            lines.clear();
        }
    }

    public List<String> getResponses() {
        synchronized (lock) {
            return new ArrayList<String>(lines);
        }
    }

    public String findLineStartingWith(String prefix) {
        synchronized (lock) {
            for (String line : lines) {
                if (line.startsWith(prefix)) {
                    return line;
                }
            }
        }
        return null;
    }

    public String findLineContaining(String fragment) {
        synchronized (lock) {
            for (String line : lines) {
                if (line.contains(fragment)) {
                    return line;
                }
            }
        }
        return null;
    }

    public String awaitLineStartingWith(String prefix) throws InterruptedException {
        return awaitLine(prefix, MatchKind.STARTS_WITH);
    }

    public String awaitLineContaining(String fragment) throws InterruptedException {
        return awaitLine(fragment, MatchKind.CONTAINS);
    }

    public String awaitLineEquals(String exact) throws InterruptedException {
        return awaitLine(exact, MatchKind.EQUALS);
    }

    private String awaitLine(String pattern, MatchKind kind)
            throws InterruptedException {
        LineWaiter waiter;
        synchronized (lock) {
            for (String line : lines) {
                if (matches(line, pattern, kind)) {
                    return line;
                }
            }
            waiter = new LineWaiter(pattern, kind);
            waiters.add(waiter);
        }
        waiter.latch.await();
        if (waiter.matchedLine != null) {
            return waiter.matchedLine;
        }
        throw new AssertionError("line waiter released without a match");
    }

    private static boolean matches(String line, String pattern, MatchKind kind) {
        switch (kind) {
            case STARTS_WITH:
                return line.startsWith(pattern);
            case CONTAINS:
                return line.contains(pattern);
            case EQUALS:
                return pattern.equals(line);
            default:
                return false;
        }
    }

    @Override public boolean isOpen() { return open; }
    @Override public boolean isClosing() { return false; }
    @Override public void close() { open = false; }
    @Override public SocketAddress getLocalAddress() {
        return new InetSocketAddress("127.0.0.1", localPort);
    }
    @Override public SocketAddress getRemoteAddress() {
        return new InetSocketAddress("127.0.0.1", 54321);
    }
    @Override public boolean isSecure() { return secure; }
    @Override public SecurityInfo getSecurityInfo() { return securityInfo; }
    @Override public void startTLS() { }
    @Override public SelectorLoop getSelectorLoop() { return selectorLoop; }
    @Override public void execute(Runnable task) {
        if (held == null) {
            runInTurn(task);
        } else {
            held.add(task);
        }
    }

    private final Object turn = new Object();
    private final java.util.Queue<Runnable> waiting = new java.util.ArrayDeque<Runnable>();
    private Thread running;

    /**
     * Runs a task with no other task of this endpoint running, as its event
     * loop would: at once on an idle endpoint, or from within a task, and
     * otherwise after the running one, on its thread. Like posting to a
     * loop, it never waits. A test that feeds input to a handler which also
     * completes work on another thread does so through this, or the input
     * can arrive while a completion is half done.
     */
    public void runInTurn(Runnable task) {
        Thread current = Thread.currentThread();
        boolean nested;
        synchronized (turn) {
            if (running != null && running != current) {
                waiting.add(task);
                return;
            }
            nested = running == current;
            running = current;
        }
        if (nested) {
            task.run();
            return;
        }
        for (Runnable next = task; next != null;) {
            boolean done = false;
            try {
                next.run();
                done = true;
            } finally {
                synchronized (turn) {
                    next = done ? waiting.poll() : null;
                    if (next == null) {
                        running = null;
                    }
                }
            }
        }
    }

    private List<Runnable> held;

    /** From now on, holds what is given to {@link #execute} until {@link #runHeld}. */
    public void holdTasks() {
        held = new java.util.ArrayList<Runnable>();
    }

    /** Runs the held tasks, as the event loop would, and stops holding. */
    public void runHeld() {
        List<Runnable> due = held;
        held = null;
        for (Runnable task : due) {
            task.run();
        }
    }

    private long idleTimeoutMs;
    private Endpoint.IdleHandler idleHandler;

    @Override
    public void setIdleTimeout(long timeoutMs, Endpoint.IdleHandler handler) {
        this.idleTimeoutMs = timeoutMs;
        this.idleHandler = handler;
    }

    /** The idle timeout the protocol set, or 0. */
    public long getIdleTimeoutMs() {
        return idleTimeoutMs;
    }

    /**
     * Runs out the idle timeout, as the real endpoint does when the whole of
     * it has passed with no activity: nothing happens if the protocol says
     * the connection is busy, and otherwise it is closed, or the protocol's
     * own goodbye runs.
     */
    public void expireIdle() {
        if (idleTimeoutMs <= 0) {
            return;
        }
        if (idleHandler == null) {
            close();
        } else if (!idleHandler.isBusy()) {
            idleHandler.idleExpired();
        }
    }
    @Override public TimerHandle scheduleTimer(long delayMs, Runnable cb) {
        final Runnable callback = cb;
        TimerHandle handle = new TimerHandle() {
            private volatile boolean cancelled;
            @Override public void cancel() {
                cancelled = true;
                synchronized (timers) {
                    Iterator<TimerHandle> it = timers.iterator();
                    while (it.hasNext()) {
                        if (it.next() == this) {
                            it.remove();
                        }
                    }
                    pendingTimerCallbacks.remove(this);
                }
            }
            @Override public boolean isCancelled() { return cancelled; }
        };
        synchronized (timers) {
            timers.add(handle);
            pendingTimerCallbacks.put(handle, callback);
        }
        return handle;
    }

    /**
     * Runs every timer scheduled so far that has not been cancelled, once.
     * Timers are never fired by the passage of time, so tests drive them
     * explicitly and deterministically. Timers re-armed by a callback wait
     * for the next call.
     *
     * @return the number of timers fired
     */
    public int fireTimers() {
        List<Runnable> due = new ArrayList<Runnable>();
        synchronized (timers) {
            Iterator<TimerHandle> it = timers.iterator();
            while (it.hasNext()) {
                TimerHandle handle = it.next();
                Runnable callback = pendingTimerCallbacks.remove(handle);
                if (callback != null) {
                    due.add(callback);
                }
            }
            timers.clear();
        }
        for (Runnable callback : due) {
            callback.run();
        }
        return due.size();
    }
    private Trace trace;
    private TelemetryConfig telemetryConfig;

    /**
     * Enables telemetry on this endpoint with the given configuration (or
     * disables it again with {@code null}), so protocol handlers create
     * their connection traces.
     */
    public void setTelemetryConfig(TelemetryConfig config) {
        this.telemetryConfig = config;
    }

    @Override public Trace getTrace() { return trace; }
    @Override public void setTrace(Trace trace) { this.trace = trace; }
    @Override public TelemetryConfig getTelemetryConfig() {
        return telemetryConfig != null ? telemetryConfig : StubTelemetry.CONFIG;
    }
    @Override public void pauseRead() { }
    @Override public void resumeRead() { }
    @Override public void onWriteReady(Runnable callback) {
        if (callback != null) {
            callback.run();
        }
    }
}
