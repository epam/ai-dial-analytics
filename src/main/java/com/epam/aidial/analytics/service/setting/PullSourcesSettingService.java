package com.epam.aidial.analytics.service.setting;

import com.epam.aidial.analytics.exception.PullSourceInUseException;
import com.epam.aidial.analytics.exception.SettingNotFoundException;
import com.epam.aidial.analytics.service.pipeline.PipelineEntity;
import com.epam.aidial.analytics.service.pipeline.PipelineKind;
import com.epam.aidial.analytics.service.pipeline.PipelineRepository;
import com.epam.aidial.analytics.service.pipeline.PipelineSpecCodec;
import com.epam.aidial.analytics.service.pipeline.model.PullSpec;
import com.epam.aidial.analytics.service.security.SecurityClaimsExtractor;
import com.epam.aidial.analytics.web.security.SecurityModeResolver;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;

/**
 * Reads and replaces the pull-sources setting. Every <b>enabled</b> {@code pull} pipeline's source is listed: arming
 * ({@link #allowsLocked}) and {@link #replace} check that under one transaction-scoped advisory lock, as
 * {@link AppRoutesSettingService} does for application routes.
 */
@Slf4j
@Service
public class PullSourcesSettingService {

    private static final String NAME = InstanceSettingName.PULL_SOURCES.wireName();
    private static final String LOCK_SQL = "SELECT pg_advisory_xact_lock(hashtext('instance_setting'), hashtext('" + NAME + "'))";

    private final InstanceSettingRepository repository;
    private final PipelineRepository pipelines;
    private final PipelineSpecCodec specCodec;
    private final SecurityClaimsExtractor claims;
    private final JsonMapper jsonMapper;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final boolean securityEnabled;

    public PullSourcesSettingService(
            InstanceSettingRepository repository,
            PipelineRepository pipelines,
            PipelineSpecCodec specCodec,
            SecurityClaimsExtractor claims,
            JsonMapper jsonMapper,
            JdbcTemplate jdbc,
            PlatformTransactionManager transactionManager,
            SecurityModeResolver securityMode) {
        this.repository = repository;
        this.pipelines = pipelines;
        this.specCodec = specCodec;
        this.claims = claims;
        this.jsonMapper = jsonMapper;
        this.jdbc = jdbc;
        this.transactions = new TransactionTemplate(transactionManager);
        this.securityEnabled = securityMode.isEnforced();
    }

    public StoredPullSourcesSetting get() {
        return repository.findById(NAME)
                .map(this::toStored)
                .orElseThrow(() -> new SettingNotFoundException("The pull-sources setting is not configured"));
    }

    public StoredPullSourcesSetting replace(PullSourcesSetting setting) {
        PullSourcesValidator.validate(setting);
        final String value = write(setting);
        final String author = securityEnabled ? claims.getAuthor() : null;
        return transactions.execute(status -> store(setting, value, author));
    }

    /** Whether the source is listed. An absent setting lists none. */
    public boolean allows(String connection, String path) {
        return repository.findById(NAME)
                .map(this::toStored)
                .map(stored -> stored.setting().allows(connection, path))
                .orElse(false);
    }

    /** {@link #allows}, holding the setting's lock to the end of the caller's transaction. */
    public boolean allowsLocked(String connection, String path) {
        lock();
        return allows(connection, path);
    }

    private StoredPullSourcesSetting store(PullSourcesSetting setting, String value, String author) {
        lock();
        requireNoEnabledPipelineLosesItsSource(setting);
        final InstanceSettingEntity entity = repository.findById(NAME).orElseGet(() -> {
            final InstanceSettingEntity created = new InstanceSettingEntity();
            created.setName(NAME);
            return created;
        });
        entity.setValue(value);
        // PostgreSQL keeps microseconds; truncating here makes the response equal to every later read.
        entity.setUpdatedAt(Instant.now().truncatedTo(ChronoUnit.MICROS));
        entity.setUpdatedBy(author);
        return toStored(repository.saveAndFlush(entity));
    }

    private void requireNoEnabledPipelineLosesItsSource(PullSourcesSetting setting) {
        final List<String> losing = new ArrayList<>();
        for (final PipelineEntity pipeline : pipelines.list(null, PipelineKind.PULL, true, null)) {
            final PullSpec.Source source = sourceOf(pipeline);
            if (source != null && !setting.allows(source.connection(), source.path())) {
                losing.add(pipeline.getName() + " (" + source.connection() + ", " + source.path() + ")");
            }
        }
        if (!losing.isEmpty()) {
            throw new PullSourceInUseException("the new '" + NAME + "' setting drops a source that an enabled pipeline"
                    + " reads: " + String.join(", ", losing) + "; disable the pipeline first");
        }
    }

    private PullSpec.Source sourceOf(PipelineEntity pipeline) {
        try {
            return specCodec.readPull(pipeline).source();
        } catch (IllegalStateException ex) {
            log.warn("pipeline '{}' is skipped by the pull-sources in-use check: its declaration is unreadable: {}",
                    pipeline.getName(), ex.getMessage());
            return null;
        }
    }

    private void lock() {
        jdbc.execute(LOCK_SQL);
    }

    private StoredPullSourcesSetting toStored(InstanceSettingEntity entity) {
        try {
            return new StoredPullSourcesSetting(jsonMapper.readValue(entity.getValue(), PullSourcesSetting.class),
                    entity.getUpdatedAt(), entity.getUpdatedBy());
        } catch (JacksonException e) {
            // Written by this same mapper, so an unreadable row is a server fault, not a client error.
            throw new IllegalStateException("The stored pull-sources setting cannot be read", e);
        }
    }

    private String write(PullSourcesSetting setting) {
        try {
            return jsonMapper.writeValueAsString(setting);
        } catch (JacksonException e) {
            throw new IllegalStateException("The pull-sources setting cannot be serialized", e);
        }
    }
}
