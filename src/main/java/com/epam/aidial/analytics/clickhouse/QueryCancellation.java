package com.epam.aidial.analytics.clickhouse;

import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * A caller's way to stop the ClickHouse statements one thread runs for it. A transport that learns its caller went
 * away (the Arrow Flight endpoint) binds one around the call. {@link ClickHouseClientWrapper} then registers every
 * statement it issues on that thread while the statement is in flight, and refuses to start another once
 * {@link #cancel} was called, so the row statement, a count and each request-body rebuild statement all stop with
 * the call. Unbound, a statement runs as it always did.
 *
 * <p>A thread-local, like {@code ReplicaScope}: the statements of one call all run on the thread that serves it.
 */
public final class QueryCancellation {

    private static final ThreadLocal<QueryCancellation> CURRENT = new ThreadLocal<>();

    private final Set<Runnable> inFlight = ConcurrentHashMap.newKeySet();
    private volatile boolean cancelled;

    /** The cancellation bound to the current thread, if any. */
    public static Optional<QueryCancellation> current() {
        return Optional.ofNullable(CURRENT.get());
    }

    /** Runs {@code body} with {@code cancellation} bound, restoring whatever was bound before. */
    public static <T> T within(QueryCancellation cancellation, Supplier<T> body) {
        final QueryCancellation previous = CURRENT.get();
        CURRENT.set(cancellation);
        try {
            return body.get();
        } finally {
            if (previous == null) {
                CURRENT.remove();
            } else {
                CURRENT.set(previous);
            }
        }
    }

    /**
     * Stops the statements in flight and refuses any later one. Callable from any thread and more than once; it never
     * blocks, because each kill is a round trip to ClickHouse and runs on a thread of its own.
     */
    public void cancel() {
        cancelled = true;
        inFlight.forEach(kill -> Thread.ofVirtual().name("clickhouse-kill").start(kill));
    }

    /** Whether {@link #cancel} was called. */
    public boolean cancelled() {
        return cancelled;
    }

    /**
     * Registers a statement about to be sent, with the action that stops it. The caller always pairs this with
     * {@link #finished}, also when it throws.
     *
     * @throws Cancelled when the caller already cancelled: the statement must not be sent
     */
    void started(Runnable kill) {
        // Registered before the check, so a cancel racing this either finds the statement or is seen here.
        inFlight.add(kill);
        if (cancelled) {
            throw new Cancelled();
        }
    }

    void finished(Runnable kill) {
        inFlight.remove(kill);
    }

    /** A statement was not started, or was abandoned, because its caller cancelled. */
    public static final class Cancelled extends RuntimeException {
        Cancelled() {
            super("the caller cancelled the statement", null, false, false);
        }
    }
}
