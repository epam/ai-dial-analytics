package com.epam.aidial.analytics.clickhouse;

import com.clickhouse.client.api.ClientFaultCause;
import com.clickhouse.client.api.ServerException;

import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;

/**
 * The one place that decides whether a ClickHouse failure means <em>ClickHouse could not serve this</em>
 * (503, worth retrying) or <em>ClickHouse rejected this statement</em> (4xx, not worth retrying).
 *
 * <p>The distinction has to be drawn identically whatever statement failed — a read, a row insert, an
 * {@code INSERT … SELECT}, a DDL, a usage-log batch — because it is what tells every caller whether to back
 * off or to give up. It was previously drawn by four byte-identical private copies plus one public one; this
 * class is those five folded into one, which is the only way a code added here reaches every path.
 *
 * <h2>Two kinds of "could not serve this"</h2>
 *
 * <p><b>Transport.</b> The statement never got an answer: the socket was refused, timed out, or the host did
 * not resolve. This half is unchanged from the copies it replaces, including the deliberately loose
 * class-name check — the driver wraps its own timeouts in types that do not extend the JDK's socket
 * exceptions, so matching on the name is what keeps a driver upgrade from silently reclassifying a timeout
 * as a statement defect.
 *
 * <p><b>Server-side resource exhaustion.</b> The statement reached ClickHouse and ClickHouse gave up on it:
 * out of memory, out of disk, out of query slots, too many parts, cancelled. These arrive as a
 * {@link ServerException} carrying a numeric code, and they were previously classified as statement
 * rejections — so a read killed by memory pressure was reported as {@code 400 bad_request} with the message
 * "check field/function/type compatibility", about a statement whose fields and types were fine. That
 * mislabels the failure twice over: it sends an operator to debug a correct statement, and it tells a
 * first-party caller the work is non-retryable, so the caller discards it — valid enrichment rows lost
 * because ClickHouse was out of memory and the runner was told the rows were bad.
 *
 * <h2>Why match on the code and not the message</h2>
 *
 * <p>Codes are stable across versions and locales; message text is neither. Anything unrecognised stays a
 * statement rejection, so a driver or server change that stops these codes being reported costs the specific
 * classification and nothing else — the failure still surfaces, just as a 4xx. That is the same trade
 * {@link ClickHouseBudget} makes for the two codes it translates, and it is the conservative direction: a
 * statement defect misreported as an outage would have every caller retry a query that can never succeed.
 *
 * <h2>Relationship to the budgets</h2>
 *
 * <p>{@code MEMORY_LIMIT_EXCEEDED} and {@code TIMEOUT_EXCEEDED} appear both here and in
 * {@link ClickHouseBudget}. That is not a conflict, because the two answer different questions and run in a
 * fixed order. This class assigns the 503 from the code alone. A call site that attached a budget then
 * catches that and asks {@code ClickHouseBudget} to re-read the cause chain, which downgrades it to the
 * budget's own 422 <b>only</b> where the server's message attributes the exhaustion to that statement's own
 * ceiling — see {@code ClickHouseBudget.ownCeiling}. A ceiling something else set (the node's, the
 * account's) keeps the 503 this class assigned, because the identical statement succeeds once that load
 * clears. Read the pair as: this class asks <em>did ClickHouse run out of something</em>; the budget asks
 * <em>was it our something</em>.
 *
 * <h2>Keeper and replication failures</h2>
 *
 * <p>On replicated storage a statement can also fail because the cluster's coordination is impaired: Keeper is
 * unreachable or the session expired ({@code NO_ZOOKEEPER}, {@code KEEPER_EXCEPTION}), a replica lost its Keeper
 * connection and turned read-only ({@code TABLE_IS_READ_ONLY}), or an insert's commit could not be confirmed
 * ({@code UNKNOWN_STATUS_OF_INSERT}). They are 503 too, even the rare persistent cases (a replica whose Keeper
 * metadata was lost stays read-only until an operator restores it): the same statement succeeds once the cluster
 * is repaired, and a 4xx would make a first-party caller discard valid work. Classified by code alone, like the
 * rest; see {@code openspec/specs/clickhouse-replication/spec.md}.
 */
public final class ClickHouseFailures {

    /** {@code UNEXPECTED_END_OF_FILE} — a part vanished under the read, typically a merge completing. */
    private static final int UNEXPECTED_END_OF_FILE = 3;

    /** {@code FILE_DOESNT_EXIST} — same race as above, seen from the filesystem side. */
    private static final int FILE_DOESNT_EXIST = 107;

    /** {@code TIMEOUT_EXCEEDED} — the server's own wall-clock ceiling, whoever set it. */
    private static final int TIMEOUT_EXCEEDED = 159;

    /** {@code CANNOT_ALLOCATE_MEMORY} — the allocator refused, below the accounted ceiling. */
    private static final int CANNOT_ALLOCATE_MEMORY = 173;

    /** {@code TOO_MANY_SIMULTANEOUS_QUERIES} — the concurrency slot pool is full. */
    private static final int TOO_MANY_SIMULTANEOUS_QUERIES = 202;

    /** {@code NO_FREE_CONNECTION} — no connection available to a shard. */
    private static final int NO_FREE_CONNECTION = 203;

    /** {@code SOCKET_TIMEOUT} — the server's own socket gave up (distinct from the client's). */
    private static final int SOCKET_TIMEOUT = 209;

    /** {@code NETWORK_ERROR} — inter-node transport failed mid-statement. */
    private static final int NETWORK_ERROR = 210;

    /** {@code ABORTED} — the server abandoned the statement. */
    private static final int ABORTED = 236;

    /** {@code MEMORY_LIMIT_EXCEEDED} — the memory ceiling, after spilling failed to contain it. */
    private static final int MEMORY_LIMIT_EXCEEDED = 241;

    /** {@code NOT_ENOUGH_SPACE} — out of disk; clears when space is reclaimed, so retryable. */
    private static final int NOT_ENOUGH_SPACE = 243;

    /** {@code TOO_MANY_PARTS} — ingest outran merges; clears as merges catch up. */
    private static final int TOO_MANY_PARTS = 252;

    /** {@code QUERY_WAS_CANCELLED} — cancelled server-side, not by the caller. */
    private static final int QUERY_WAS_CANCELLED = 394;

    /** {@code NO_ZOOKEEPER} — no Keeper is configured or reachable. */
    private static final int NO_ZOOKEEPER = 225;

    /** {@code TABLE_IS_READ_ONLY} — the replica lost its Keeper session; writes and syncs fail, reads work. */
    private static final int TABLE_IS_READ_ONLY = 242;

    /** {@code UNKNOWN_STATUS_OF_INSERT} — the insert's Keeper commit could not be confirmed either way. */
    private static final int UNKNOWN_STATUS_OF_INSERT = 319;

    /** {@code KEEPER_EXCEPTION} — a Keeper operation failed, mostly a lost connection or an expired session. */
    private static final int KEEPER_EXCEPTION = 999;

    /** {@code NO_SUCH_COLUMN_IN_TABLE} — a replica behind on DDL does not know a column yet. */
    private static final int NO_SUCH_COLUMN_IN_TABLE = 16;

    /** {@code UNKNOWN_IDENTIFIER} — likewise, as the analyzer reports it. */
    private static final int UNKNOWN_IDENTIFIER = 47;

    /** {@code UNKNOWN_TABLE} — a replica behind on DDL does not know a table yet. */
    private static final int UNKNOWN_TABLE = 60;

    /** {@code ACCESS_DENIED}: the credential lacks a grant the statement needs. */
    private static final int ACCESS_DENIED = 497;

    /** {@code UNFINISHED}: a synchronous mutation or ALTER finished on the active replicas only. */
    private static final int UNFINISHED = 341;

    /** {@code TABLE_ALREADY_EXISTS}: a {@code CREATE TABLE} found its name taken. */
    private static final int TABLE_ALREADY_EXISTS = 57;

    private ClickHouseFailures() {
    }

    /**
     * The fault causes a ClickHouse client may replay a statement for: the driver's own defaults <b>minus</b>
     * {@code ServerRetryable}.
     *
     * <p>Transport faults are worth replaying — nothing reached the server, or nothing came back, so a
     * second attempt costs one round trip and may well succeed. A <b>server-side refusal is not</b>, and the
     * driver's default set includes it: {@code ServerException#isRetryable()} answers true for every code in
     * {@link #isResourceExhaustion}, so out of the box a statement ClickHouse refused for lack of memory is
     * re-executed up to {@code retry=3} more times.
     *
     * <p>That is the opposite of what a resource refusal calls for, on both halves of the split this class
     * draws. Where the ceiling is the service's own, the refusal is deterministic — the replays are three
     * more executions of a statement that cannot succeed. Where it is the node's, the node is already out of
     * memory and the replays are three more heavy statements aimed at it, which is how a refusal meant to
     * protect a node becomes a way of finishing it off. Either way the attempts happen below this service,
     * so they are invisible to {@code ClickHouseBudget}'s wall-clock accounting: a budget that believes it
     * spent one statement's time has spent four.
     *
     * <p>Returned fresh rather than held as a constant because the driver takes a varargs array, and a
     * shared array is caller-mutable.
     */
    public static ClientFaultCause[] transportFaults() {
        return new ClientFaultCause[] {
            ClientFaultCause.NoHttpResponse,
            ClientFaultCause.ConnectTimeout,
            ClientFaultCause.ConnectionRequestTimeout,
        };
    }

    /**
     * Whether {@code ex}, or anything in its cause chain, means ClickHouse could not serve the statement —
     * a transport failure or server-side resource exhaustion — as opposed to having rejected it.
     *
     * <p>Callers translate a {@code true} into {@code ClickHouseUnavailableException} (503) and a
     * {@code false} into {@code ClickHouseQueryException} (4xx). The chain walk guards against a
     * self-referential cause, as every copy it replaces did.
     */
    public static boolean isUnavailable(Throwable ex) {
        for (Throwable cause = ex; cause != null && cause != cause.getCause(); cause = cause.getCause()) {
            // SocketException covers a refused connection and one reset or closed while a response was being read.
            if (cause instanceof SocketException
                    || cause instanceof SocketTimeoutException
                    || cause instanceof UnknownHostException) {
                return true;
            }
            if (cause instanceof ServerException server
                    && (isResourceExhaustion(server.getCode()) || isCoordinationFailure(server.getCode()))) {
                return true;
            }
            // "chunk": HttpClient's TruncatedChunkException and MalformedChunkCodingException, a response body that
            // ended before its last chunk, which is how a connection ClickHouse gave up on partway reads.
            final String type = cause.getClass().getSimpleName().toLowerCase();
            if (type.contains("timeout") || type.contains("connect") || type.contains("chunk")) {
                return true;
            }
        }
        return false;
    }

    /**
     * Whether {@code ex}, or anything in its cause chain, means the connection to the server could not be made: the
     * server is down or its name does not resolve, so nothing reached it. Narrower than {@link #isUnavailable}: a
     * read that timed out may have run, a refused connection did not.
     */
    public static boolean isConnectFailure(Throwable ex) {
        for (Throwable cause = ex; cause != null && cause != cause.getCause(); cause = cause.getCause()) {
            if (cause instanceof ConnectException
                    || cause instanceof UnknownHostException
                    || cause instanceof NoRouteToHostException) {
                return true;
            }
            // client-v2's ConnectionInitiationException and HttpClient's ConnectTimeoutException; not a pool lease timeout
            // (ConnectionRequestTimeoutException) or a connection dropped mid-response (ConnectionClosedException), which
            // say nothing about whether the replica is down.
            final String type = cause.getClass().getSimpleName().toLowerCase();
            if (type.contains("connect") && !type.contains("request") && !type.contains("closed")
                    && !(cause instanceof ServerException)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Whether {@code ex} reports a table or column unknown ({@code UNKNOWN_TABLE}, {@code UNKNOWN_IDENTIFIER},
     * {@code NO_SUCH_COLUMN_IN_TABLE}). On a non-primary replica, for a name the catalog has already resolved, that
     * means the replica has not applied a recent DDL yet.
     */
    public static boolean isUnknownName(Throwable ex) {
        return hasServerCode(ex, UNKNOWN_TABLE, UNKNOWN_IDENTIFIER, NO_SUCH_COLUMN_IN_TABLE);
    }

    /** Whether {@code ex} carries {@code ACCESS_DENIED}: the credential lacks a grant the statement needs. */
    public static boolean isAccessDenied(Throwable ex) {
        return hasServerCode(ex, ACCESS_DENIED);
    }

    /**
     * Whether {@code ex} carries {@code UNFINISHED}: a mutation or ALTER waited for on every replica
     * ({@code mutations_sync = 2}) finished on the active ones, and inactive replicas apply it when they recover.
     */
    public static boolean isUnfinished(Throwable ex) {
        return hasServerCode(ex, UNFINISHED);
    }

    /** Whether {@code ex} carries {@code TIMEOUT_EXCEEDED}, the server's own wall-clock ceiling. */
    public static boolean isTimeout(Throwable ex) {
        return hasServerCode(ex, TIMEOUT_EXCEEDED);
    }

    /** Whether {@code ex} carries {@code TABLE_ALREADY_EXISTS}: a {@code CREATE TABLE} found the name taken. */
    public static boolean isTableAlreadyExists(Throwable ex) {
        return hasServerCode(ex, TABLE_ALREADY_EXISTS);
    }

    /** Whether {@code ex}, or anything in its cause chain, is a {@link ServerException} carrying one of {@code codes}. */
    public static boolean hasServerCode(Throwable ex, int... codes) {
        for (Throwable cause = ex; cause != null && cause != cause.getCause(); cause = cause.getCause()) {
            if (cause instanceof ServerException server) {
                for (final int code : codes) {
                    if (server.getCode() == code) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    /** Whether a ClickHouse server error code reports impaired Keeper coordination. */
    private static boolean isCoordinationFailure(int code) {
        return switch (code) {
            case NO_ZOOKEEPER, TABLE_IS_READ_ONLY, UNKNOWN_STATUS_OF_INSERT, KEEPER_EXCEPTION -> true;
            default -> false;
        };
    }

    /** Whether a ClickHouse server error code reports the server running out of a resource. */
    private static boolean isResourceExhaustion(int code) {
        return switch (code) {
            case UNEXPECTED_END_OF_FILE,
                    FILE_DOESNT_EXIST,
                    TIMEOUT_EXCEEDED,
                    CANNOT_ALLOCATE_MEMORY,
                    TOO_MANY_SIMULTANEOUS_QUERIES,
                    NO_FREE_CONNECTION,
                    SOCKET_TIMEOUT,
                    NETWORK_ERROR,
                    ABORTED,
                    MEMORY_LIMIT_EXCEEDED,
                    NOT_ENOUGH_SPACE,
                    TOO_MANY_PARTS,
                    QUERY_WAS_CANCELLED -> true;
            default -> false;
        };
    }
}
