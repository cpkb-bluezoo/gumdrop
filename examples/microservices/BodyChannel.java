/*
 * BodyChannel.java
 * Writes to the body of an HTTP response or request as it is produced.
 */

import java.nio.ByteBuffer;
import java.nio.channels.WritableByteChannel;
import java.util.ArrayDeque;

import org.bluezoo.gumdrop.http.client.HttpRequest;
import org.bluezoo.gumdrop.http.server.HttpResponse;
import org.bluezoo.gumdrop.mime.ContentType;

/**
 * A {@link WritableByteChannel} whose writes are the body of an HTTP response
 * or request, so that a streaming writer such as Gonzalez's {@code XMLWriter}
 * or jsonparser's {@code JSONWriter} sends its output as it writes, not after
 * building a whole document in memory.
 *
 * <p>{@code bodyContent} takes only as much as there is room for. Those
 * writers expect all of it to be taken, so the channel keeps the rest and
 * sends it from {@code onWritable}. While it {@link #isBackedUp is backed up},
 * produce no more; and end the message {@link #whenDrained when it has
 * drained}, or what is held is lost.
 */
@SuppressWarnings("removal") // uses value classes that are deprecated for removal
final class BodyChannel implements WritableByteChannel {

    private final HttpResponse response;
    private final HttpRequest request;
    private final ArrayDeque<ByteBuffer> held = new ArrayDeque<ByteBuffer>();
    private ContentType contentType;
    private Runnable whenDrained;
    private boolean started;
    private boolean waiting;
    private boolean open = true;

    /** A channel to the body of a response. */
    BodyChannel(HttpResponse response) {
        this.response = response;
        this.request = null;
    }

    /**
     * A channel to the body of a successful response, which sends the status
     * and content type just before the first bytes. Until then the response
     * can still be an error.
     */
    BodyChannel(HttpResponse response, ContentType contentType) {
        this(response);
        this.contentType = contentType;
    }

    /** A channel to the body of a request. */
    BodyChannel(HttpRequest request) {
        this.response = null;
        this.request = request;
    }

    @Override
    public int write(ByteBuffer src) {
        int n = src.remaining();
        if (n == 0) {
            return 0;
        }
        if (contentType != null && !started) {
            response.status(200);
            response.contentType(contentType);
        }
        started = true;
        if (held.isEmpty()) {
            send(src);
        }
        if (src.hasRemaining()) {
            // the writer will reuse its buffer: copy what was not taken
            ByteBuffer rest = ByteBuffer.allocate(src.remaining());
            rest.put(src).flip();
            held.add(rest);
            await();
        }
        return n;
    }

    private void send(ByteBuffer data) {
        if (response != null) {
            response.bodyContent(data);
        } else {
            request.bodyContent(data);
        }
    }

    private void await() {
        if (waiting) {
            return;
        }
        waiting = true;
        Runnable resume = new Runnable() {
            @Override
            public void run() {
                waiting = false;
                drain();
            }
        };
        if (response != null) {
            response.onWritable(resume);
        } else {
            request.onWritable(resume);
        }
    }

    private void drain() {
        while (!held.isEmpty()) {
            ByteBuffer next = held.peek();
            send(next);
            if (next.hasRemaining()) {
                await();
                return;
            }
            held.remove();
        }
        if (whenDrained != null) {
            Runnable task = whenDrained;
            whenDrained = null;
            task.run();
        }
    }

    /** Whether anything written is still waiting to be sent. */
    boolean isBackedUp() {
        return !held.isEmpty();
    }

    /**
     * Runs a task once everything written has been sent: now, if nothing is
     * waiting. A later call replaces the task of an earlier one.
     */
    void whenDrained(Runnable task) {
        if (held.isEmpty()) {
            task.run();
        } else {
            whenDrained = task;
        }
    }

    /** Whether any of the body has been written. */
    boolean hasWritten() {
        return started;
    }

    @Override
    public boolean isOpen() {
        return open;
    }

    @Override
    public void close() {
        open = false;
    }

}
