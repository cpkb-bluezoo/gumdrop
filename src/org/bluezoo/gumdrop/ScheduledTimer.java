/*
 * ScheduledTimer.java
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

package org.bluezoo.gumdrop;

import org.bluezoo.gumdrop.telemetry.EventLogger;
import org.bluezoo.gumdrop.telemetry.TelemetryConfig;

import java.util.ArrayList;
import java.util.List;
import java.util.PriorityQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.ResourceBundle;
/**
 * Timer service for scheduling callbacks on SelectorLoop threads.
 *
 * <p>This utility allows servers and clients to schedule delayed callbacks
 * that will be executed on their assigned SelectorLoop thread, ensuring
 * thread safety for I/O operations.
 *
 * <p>Common use cases include:
 * <ul>
 * <li>Periodic keep-alive or ping messages</li>
 * <li>Connection/request timeouts</li>
 * <li>Delayed cleanup or retry operations</li>
 * </ul>
 *
 * <p>The timer runs in its own thread but dispatches callbacks through
 * the SelectorLoop's pending queue, ensuring all callbacks execute on
 * the correct thread.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public final class ScheduledTimer implements Runnable {

    private static final ResourceBundle L10N =
            ResourceBundle.getBundle("org.bluezoo.gumdrop.L10N");

    private static final Logger LOGGER = Logger.getLogger(ScheduledTimer.class.getName());

    private static final AtomicLong TIMER_ID_GENERATOR = new AtomicLong(0);

    /**
     * Number of accumulated cancellations that must build up before the timer
     * thread sweeps cancelled entries out of the middle of the queue. Cancelling
     * a timer is O(1) and leaves a tombstone behind; this bounds the number of
     * tombstones that can accumulate between sweeps.
     */
    private static final int PURGE_THRESHOLD = 64;

    private final PriorityQueue<TimerEntry> queue;
    private final Lock lock;
    private final Condition condition;

    /**
     * Approximate count of cancelled-but-still-queued entries since the last
     * sweep. Maintained lock-free so that {@link TimerHandle#cancel()} does not
     * contend on the timer lock; used only as a heuristic to trigger a sweep.
     */
    private final AtomicInteger deadCount = new AtomicInteger();

    // How often scheduling a timer has woken the timer thread; guarded by lock
    private long wakeups;

    private Thread thread;
    private volatile boolean active;
    private final String name;

    public ScheduledTimer() {
        this("ScheduledTimer");
    }

    public ScheduledTimer(String name) {
        this.name = name;
        this.queue = new PriorityQueue<TimerEntry>();
        this.lock = new ReentrantLock();
        this.condition = lock.newCondition();
    }

    /**
     * Starts this ScheduledTimer.
     * Creates a new thread if needed and starts processing.
     */
    public void start() {
        if (thread != null && thread.isAlive()) {
            return; // Already running
        }
        // Armed here, not in run(): a shutdown() issued before the new
        // thread has been scheduled must not be overwritten by the thread
        // starting up, or the thread would run (and join() would block)
        // forever after being told to stop.
        active = true;
        thread = new Thread(this, name);
        thread.setDaemon(true);
        thread.start();
    }

    /**
     * Returns whether this ScheduledTimer is currently running.
     *
     * @return true if the thread is alive
     */
    public boolean isRunning() {
        return thread != null && thread.isAlive();
    }

    @Override
    public void run() {
        TimerEntry toDispatch = null;

        while (active) {
            lock.lock();
            try {
                // Reclaim cancelled entries buried in the queue. This keeps the
                // queue bounded to roughly the number of live timers even when
                // callers cancel-and-reschedule on every request/connection.
                purgeCancelledIfNeeded();

                // Wait for next timer or new entry
                while (active && queue.isEmpty()) {
                    condition.await();
                }

                if (!active) {
                    break;
                }

                // Drop any cancelled entries at the head so we neither wait on
                // them nor hold their memory until their original fire time.
                TimerEntry next = queue.peek();
                while (next != null && next.cancelled) {
                    queue.poll();
                    next = queue.peek();
                }
                if (next == null) {
                    continue;
                }

                long now = System.currentTimeMillis();
                long delay = next.fireTime - now;

                if (delay <= 0) {
                    // Timer has fired - remove now, but dispatch after the
                    // lock is released below: dispatchTimer ultimately calls
                    // Selector.wakeup(), a syscall, and must not run while
                    // holding the lock that schedule()/cancel() need.
                    queue.poll();
                    toDispatch = next;
                } else {
                    // Wait until fire time (or new entry)
                    condition.awaitNanos(delay * 1_000_000);
                }
            } catch (InterruptedException e) {
                // Check if we should continue
                if (!active) {
                    break;
                }
            } finally {
                lock.unlock();
            }

            if (toDispatch != null) {
                // A callback that throws must not take this timer's whole
                // thread down with it -- every other pending/future timer
                // on this loop would silently stop firing, and (via the
                // ChannelHandler.scheduleTimer fallback) so would every
                // future scheduleTimer() call on this loop degrade to the
                // shared Gumdrop-wide timer instead.
                try {
                    dispatchTimer(toDispatch);
                } catch (RuntimeException e) {
                    events(toDispatch).warn("log.uncaught_exception_from_timer_callback").thrown(e).emit();
                }
                toDispatch = null;
            }
        }

        if (LOGGER.isLoggable(Level.FINE)) {
            LOGGER.fine(L10N.getString("log.scheduledtimer_shutdown"));
        }
    }

    // Events go where the callback's loop sends its own; a callback
    // with no loop, as in tests, gets this timer's own configuration.
    private synchronized EventLogger events(TimerEntry entry) {
        SelectorLoop loop = entry.handler != null ? entry.handler.getSelectorLoop() : null;
        TelemetryConfig telemetry;
        if (loop != null) {
            telemetry = loop.getTelemetryConfig();
        } else {
            if (standaloneTelemetry == null) {
                standaloneTelemetry = new TelemetryConfig();
            }
            telemetry = standaloneTelemetry;
        }
        return telemetry.getLogger(ScheduledTimer.class, L10N);
    }

    private TelemetryConfig standaloneTelemetry;

    /**
     * Dispatches a timer callback to the handler's SelectorLoop.
     */
    private void dispatchTimer(TimerEntry entry) {
        if (entry.cancelled) {
            return;
        }

        ChannelHandler handler = entry.handler;
        if (handler == null) {
            entry.callback.run();
            return;
        }

        SelectorLoop loop = handler.getSelectorLoop();
        if (loop != null) {
            loop.dispatchTimer(entry);
        }
    }

    /**
     * Schedules a timer callback.
     *
     * @param handler the handler that will receive the callback
     * @param delayMs delay in milliseconds
     * @param callback the callback to execute
     * @return a TimerHandle that can be used to cancel the timer
     */
    public TimerHandle schedule(ChannelHandler handler, long delayMs, Runnable callback) {
        long fireTime = System.currentTimeMillis() + delayMs;
        TimerEntry entry = new TimerEntry(
                this,
                TIMER_ID_GENERATOR.incrementAndGet(),
                fireTime,
                handler,
                callback
        );

        lock.lock();
        try {
            queue.offer(entry);
            // The thread is waiting for the earliest entry. Only a new
            // earliest one changes how long it should wait, and waking it
            // costs a system call on each side
            if (queue.peek() == entry) {
                wakeups++;
                condition.signal();
            }
        } finally {
            lock.unlock();
        }

        return entry;
    }

    /**
     * Cancels a scheduled timer.
     *
     * @param handle the timer handle returned from schedule()
     */
    void cancel(TimerHandle handle) {
        if (handle != null) {
            handle.cancel();
        }
    }

    /**
     * Called (lock-free) when an entry is cancelled. Wakes the timer thread to
     * sweep tombstones once enough have accumulated so that cancelled timers do
     * not linger in the queue until their original fire time.
     */
    private void onEntryCancelled() {
        if (deadCount.incrementAndGet() == PURGE_THRESHOLD) {
            lock.lock();
            try {
                condition.signal();
            } finally {
                lock.unlock();
            }
        }
    }

    /**
     * Sweeps cancelled entries out of the queue when enough have accumulated.
     * Must be called with {@link #lock} held.
     */
    private void purgeCancelledIfNeeded() {
        if (deadCount.get() >= PURGE_THRESHOLD) {
            // A single-pass filter-and-rebuild, not repeated
            // PriorityQueue.iterator().remove() calls: each of those is
            // itself O(n) (it has to re-sift the heap), so a loop of them
            // over a queue with many tombstones is O(n^2). Draining into a
            // list and re-offering only the live entries is O(n log n).
            List<TimerEntry> live = new ArrayList<TimerEntry>(queue.size());
            for (TimerEntry entry : queue) {
                if (!entry.isCancelled()) {
                    live.add(entry);
                }
            }
            if (live.size() != queue.size()) {
                queue.clear();
                queue.addAll(live);
            }
            deadCount.set(0);
        }
    }

    /**
     * Sweeps cancelled entries out of the queue now if enough have
     * accumulated, as the timer thread does when it wakes. Intended for tests.
     */
    void sweepCancelled() {
        lock.lock();
        try {
            purgeCancelledIfNeeded();
        } finally {
            lock.unlock();
        }
    }

    /**
     * Returns how many times scheduling a timer has woken the timer thread.
     * Intended for tests.
     *
     * @return the number of wakeups
     */
    long wakeupCount() {
        lock.lock();
        try {
            return wakeups;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Returns the number of entries currently held in the queue, including any
     * cancelled entries not yet swept. Intended for diagnostics and tests.
     *
     * @return the current queue depth
     */
    int pendingCount() {
        lock.lock();
        try {
            return queue.size();
        } finally {
            lock.unlock();
        }
    }

    /**
     * Returns a snapshot of the entries currently held in the queue, in no
     * particular order, including any cancelled entries not yet swept, so a
     * test that never starts the timer thread can find a timer it armed and
     * fire its callback by hand.
     *
     * @return the queued entries
     */
    List<TimerEntry> pendingEntries() {
        lock.lock();
        try {
            return new ArrayList<TimerEntry>(queue);
        } finally {
            lock.unlock();
        }
    }

    /**
     * Shuts down the timer thread.
     */
    public void shutdown() {
        active = false;
        lock.lock();
        try {
            condition.signalAll();
        } finally {
            lock.unlock();
        }
    }

    /**
     * Waits for this ScheduledTimer's thread to terminate.
     *
     * @throws InterruptedException if interrupted while waiting
     */
    public void join() throws InterruptedException {
        if (thread != null) {
            thread.join();
        }
    }

    /**
     * Timer entry in the priority queue.
     */
    static final class TimerEntry implements TimerHandle, Comparable<TimerEntry> {
        private final ScheduledTimer owner;
        final long id;
        final long fireTime;
        final ChannelHandler handler;
        final Runnable callback;
        volatile boolean cancelled;

        TimerEntry(ScheduledTimer owner, long id, long fireTime, ChannelHandler handler, Runnable callback) {
            this.owner = owner;
            this.id = id;
            this.fireTime = fireTime;
            this.handler = handler;
            this.callback = callback;
        }

        @Override
        public int compareTo(TimerEntry other) {
            int cmp = Long.compare(this.fireTime, other.fireTime);
            if (cmp == 0) {
                cmp = Long.compare(this.id, other.id);
            }
            return cmp;
        }

        @Override
        public void cancel() {
            // Guard against the benign double-cancel race over-counting; the
            // queue itself is swept by the timer thread, so cancel() stays O(1)
            // and lock-free.
            if (!cancelled) {
                cancelled = true;
                if (owner != null) {
                    owner.onEntryCancelled();
                }
            }
        }

        @Override
        public boolean isCancelled() {
            return cancelled;
        }
    }

}
