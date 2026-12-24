package com.epam.aidial.analytics.service.pull;

import com.epam.aidial.analytics.exception.ClickHouseUnavailableException;
import com.epam.aidial.analytics.exception.PayloadTooLargeException;
import com.epam.aidial.analytics.exception.PipelineAccessDeniedException;
import com.epam.aidial.analytics.exception.PipelineConflictException;
import com.epam.aidial.analytics.exception.PipelineValidationException;
import com.epam.aidial.analytics.exception.PullDeclarationChangedException;
import com.epam.aidial.analytics.exception.PullInProgressException;
import com.epam.aidial.analytics.exception.SnapshotRejectedException;
import com.epam.aidial.analytics.exception.SystemTableException;
import com.epam.aidial.analytics.service.enrichment.support.PipelineAuthorizer;
import com.epam.aidial.analytics.service.pipeline.PipelineEntity;
import com.epam.aidial.analytics.service.pipeline.PipelineKind;
import com.epam.aidial.analytics.service.pipeline.PipelineService;
import com.epam.aidial.analytics.service.pipeline.PipelineSpecCodec;
import com.epam.aidial.analytics.service.pipeline.PipelineStateWriter;
import com.epam.aidial.analytics.service.pipeline.model.PullSpec;
import com.epam.aidial.analytics.service.security.SecurityClaimsExtractor;
import com.epam.aidial.analytics.web.security.Privilege;
import com.epam.aidial.analytics.web.security.SecurityModeResolver;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * Runs a {@code pull} pipeline over one posted snapshot: checks it, compares it with the target and, once a second fetch
 * has confirmed the change, writes it. Specified in {@code openspec/specs/pull-pipeline/spec.md}.
 *
 * <p>One run of a pipeline at a time, over all instances, held by a PostgreSQL advisory lock for the length of the
 * comparison and the write. The registry state is written after the lock is released, so that a run never needs a second
 * database connection while it holds the first.
 */
@Slf4j
@Service
public class PullRunService {

    private static final String TRY_LOCK_SQL = "SELECT pg_try_advisory_xact_lock(hashtext('pull_run'), hashtext(?))";

    private final PipelineService pipelines;
    private final PipelineSpecCodec specCodec;
    private final PipelineAuthorizer authorizer;
    private final PullSpecValidator validator;
    private final PullSnapshotReader snapshots;
    private final PullStore store;
    private final PipelineStateWriter stateWriter;
    private final PullMetrics metrics;
    private final SecurityClaimsExtractor claims;
    private final SecurityModeResolver securityMode;
    private final JsonMapper jsonMapper;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;

    public PullRunService(PipelineService pipelines, PipelineSpecCodec specCodec, PipelineAuthorizer authorizer,
            PullSpecValidator validator, PullSnapshotReader snapshots, PullStore store, PipelineStateWriter stateWriter,
            PullMetrics metrics, SecurityClaimsExtractor claims, SecurityModeResolver securityMode, JsonMapper jsonMapper,
            JdbcTemplate jdbc, PlatformTransactionManager transactionManager) {
        this.pipelines = pipelines;
        this.specCodec = specCodec;
        this.authorizer = authorizer;
        this.validator = validator;
        this.snapshots = snapshots;
        this.store = store;
        this.stateWriter = stateWriter;
        this.metrics = metrics;
        this.claims = claims;
        this.securityMode = securityMode;
        this.jsonMapper = jsonMapper;
        this.jdbc = jdbc;
        this.transactions = new TransactionTemplate(transactionManager);
    }

    /**
     * @param confirmDigest the digest of the answer this snapshot confirms, or {@code null} for a first fetch
     * @param approveHeld   write the confirmed change in spite of the guards
     */
    public PullRun post(String name, long generation, Map<String, Object> document, String confirmDigest, boolean approveHeld) {
        final PipelineEntity pipeline = pipelines.get(name);
        try {
            authorizer.authorize(null, pipeline.getTarget());
            if (approveHeld && securityMode.isEnforced() && !claims.hasPrivilege(Privilege.REGISTRY_ADMIN)) {
                throw new AccessDeniedException("approving a held pull run requires REGISTRY_ADMIN");
            }
            requirePull(pipeline);
            if (!pipeline.isEnabled()) {
                throw new PipelineConflictException("pipeline '" + name + "' is disabled and writes nothing");
            }
            requireGeneration(pipeline, generation);
            final PullRun run = recordingFailure(name,
                    () -> locked(name, () -> run(pipeline, document, confirmDigest, approveHeld)));
            recordOutcome(name, run);
            return run;
        } catch (RuntimeException ex) {
            metrics.recordRefusal(name, code(ex));
            throw ex;
        }
    }

    /** What a confirmed run over {@code document} would do; writes nothing and serves a disabled pipeline. */
    public PullRun preview(String name, long generation, Map<String, Object> document) {
        final PipelineEntity pipeline = pipelines.get(name);
        authorizer.authorize(pipeline.getTarget(), pipeline.getTarget());
        requirePull(pipeline);
        requireGeneration(pipeline, generation);
        final PullRun compared = compare(pipeline, document, now(), false);
        final PullOutcome outcome;
        if (!compared.plan().needsConfirmation()) {
            outcome = PullOutcome.UNCHANGED;
        } else {
            outcome = compared.plan().heldBy().isEmpty() ? PullOutcome.PENDING : PullOutcome.HELD;
        }
        return new PullRun(outcome, compared.target(), compared.plan(), compared.asOf(), null, compared.confirmAfterSeconds());
    }

    private PullRun run(PipelineEntity pipeline, Map<String, Object> document, String confirmDigest, boolean approveHeld) {
        final Instant started = now();
        final PullRun compared = compare(pipeline, document, started, true);
        final PullPlan plan = compared.plan();
        final PullOutcome outcome = decide(plan, confirmDigest, approveHeld);
        final boolean recorded = outcome != PullOutcome.PENDING && outcome != PullOutcome.MISMATCHED;
        final PullRun run = new PullRun(outcome, compared.target(), plan, compared.asOf(),
                recorded ? UUID.randomUUID().toString() : null, compared.confirmAfterSeconds());
        if (outcome == PullOutcome.APPLIED && plan.rowsToWrite() > 0) {
            store.write(run.target(), plan);
        }
        if (recorded) {
            final boolean approved = outcome == PullOutcome.APPLIED && approveHeld && !plan.heldBy().isEmpty();
            store.writeRun(record(pipeline, run, started, approved && securityMode.isEnforced() ? claims.getAuthor() : null));
        }
        return run;
    }

    private static PullOutcome decide(PullPlan plan, String confirmDigest, boolean approveHeld) {
        if (!plan.needsConfirmation()) {
            return PullOutcome.UNCHANGED;
        }
        if (confirmDigest == null) {
            return PullOutcome.PENDING;
        }
        if (!confirmDigest.equals(plan.digest())) {
            return PullOutcome.MISMATCHED;
        }
        return plan.heldBy().isEmpty() || approveHeld ? PullOutcome.APPLIED : PullOutcome.HELD;
    }

    private PullRun compare(PipelineEntity pipeline, Map<String, Object> document, Instant now, boolean records) {
        final PullSpec declared = specCodec.readPull(pipeline);
        final PullTarget target = validator.validate(pipeline.getTarget(), declared, pipeline.getTriggerCron());
        final PullSpec spec = declared.withDefaults();
        final PullSnapshot snapshot = snapshots.read(spec, target, document, now);
        if (records) {
            store.requireRunsTable();
        }
        final PullPlan plan = PullComparison.plan(spec, pipeline.getGeneration(), target, snapshot,
                store.read(target, snapshot), now, jsonMapper);
        return new PullRun(null, target, plan, snapshot.asOf(), null,
                PullDuration.parse(spec.source().confirmAfter()).orElseThrow().toSeconds());
    }

    private <T> T locked(String name, Supplier<T> body) {
        return transactions.execute(status -> {
            if (!Boolean.TRUE.equals(jdbc.queryForObject(TRY_LOCK_SQL, Boolean.class, name))) {
                throw new PullInProgressException("another run of pipeline '" + name + "' is in progress");
            }
            return body.get();
        });
    }

    private PullRun recordingFailure(String name, Supplier<PullRun> run) {
        try {
            return run.get();
        } catch (PullInProgressException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            recordState(name, () -> stateWriter.recordFailure(name, describe(ex)));
            throw ex;
        }
    }

    private void recordOutcome(String name, PullRun run) {
        metrics.recordRun(name, run.outcome());
        final PullPlan.Counts counts = run.plan().counts();
        switch (run.outcome()) {
            case APPLIED, UNCHANGED -> recordState(name, () -> stateWriter.recordCompletion(name));
            case HELD -> recordState(name, () -> stateWriter.recordFailure(name, "the run is held by "
                    + String.join(", ", run.plan().heldBy()) + ": " + counts.removed() + " of " + counts.open()
                    + " records are missing from a snapshot of " + counts.records() + "; nothing was written"));
            case PENDING, MISMATCHED -> {
                // Nothing was decided yet.
            }
            default -> throw new IllegalStateException("unhandled outcome " + run.outcome());
        }
        log.info("Pull pipeline '{}': {} (records={}, open={}, added={}, changed={}, removed={}, deferred={}, rows written={})",
                name, run.outcome().code(), counts.records(), counts.open(), counts.added(), counts.changed(),
                counts.removed(), counts.deferred(), run.rowsWritten());
    }

    /** The rows are already written, or the refusal already decided: a failure to note it must not replace the answer. */
    private static void recordState(String name, Runnable write) {
        try {
            write.run();
        } catch (RuntimeException ex) {
            log.warn("Could not record the run state of pull pipeline '{}' ({})", name, ex.getClass().getSimpleName());
        }
    }

    private static Map<String, Object> record(PipelineEntity pipeline, PullRun run, Instant started, String approvedBy) {
        final PullPlan.Counts counts = run.plan().counts();
        final Map<String, Object> row = new LinkedHashMap<>();
        row.put("run_id", run.runId());
        row.put("pipeline", pipeline.getName());
        row.put("target", pipeline.getTarget());
        row.put("generation", pipeline.getGeneration());
        row.put("outcome", run.outcome().code());
        row.put("started_at", PullValues.storedTime(started));
        row.put("finished_at", PullValues.storedTime(now()));
        row.put("as_of", run.asOf() == null ? null : PullValues.storedTime(run.asOf()));
        row.put("records", counts.records());
        row.put("open_rows", counts.open());
        row.put("added", counts.added());
        row.put("changed", counts.changed());
        row.put("removed", counts.removed());
        row.put("deferred", counts.deferred());
        row.put("rows_written", run.rowsWritten());
        row.put("held_by", run.outcome() == PullOutcome.UNCHANGED ? List.of() : run.plan().heldBy());
        row.put("digest", run.outcome() == PullOutcome.UNCHANGED ? null : run.plan().digest());
        row.put("approved_by", approvedBy);
        return row;
    }

    private static void requirePull(PipelineEntity pipeline) {
        if (pipeline.getKind() != PipelineKind.PULL) {
            throw new PipelineValidationException("pipeline '" + pipeline.getName() + "' is of kind '"
                    + pipeline.getKind().code() + "'; a snapshot is served for the 'pull' kind only");
        }
    }

    private static void requireGeneration(PipelineEntity pipeline, long generation) {
        if (pipeline.getGeneration() != generation) {
            throw new PullDeclarationChangedException("pipeline '" + pipeline.getName() + "' is at generation "
                    + pipeline.getGeneration() + ", and the snapshot was fetched under " + generation
                    + "; read the declaration again");
        }
    }

    /** What {@code last_error} says: our own messages, which carry no value of the document, and otherwise only the type. */
    private static String describe(RuntimeException ex) {
        return switch (ex) {
            case SnapshotRejectedException own -> own.getMessage();
            case PipelineValidationException own -> own.getMessage();
            case PayloadTooLargeException own -> own.getMessage();
            case SystemTableException own -> own.getMessage();
            case ClickHouseUnavailableException ignored -> "ClickHouse is currently unavailable";
            default -> "the run failed (" + ex.getClass().getSimpleName() + ")";
        };
    }

    private static String code(RuntimeException ex) {
        return switch (ex) {
            case SnapshotRejectedException rejected -> rejected.getReason().code();
            case PipelineValidationException ignored -> "pipeline_validation_failed";
            case PayloadTooLargeException ignored -> "payload_too_large";
            case PullInProgressException ignored -> "pull_in_progress";
            case PullDeclarationChangedException ignored -> "pull_declaration_changed";
            case PipelineConflictException ignored -> "pipeline_conflict";
            case PipelineAccessDeniedException ignored -> "pipeline_access_denied";
            case AccessDeniedException ignored -> "forbidden";
            case SystemTableException ignored -> "table_is_system";
            case ClickHouseUnavailableException ignored -> "clickhouse_unavailable";
            default -> "internal_error";
        };
    }

    private static Instant now() {
        return Instant.now().truncatedTo(ChronoUnit.MILLIS);
    }
}
