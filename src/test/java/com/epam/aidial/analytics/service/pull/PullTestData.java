package com.epam.aidial.analytics.service.pull;

import com.epam.aidial.analytics.configuration.PullProperties;
import com.epam.aidial.analytics.service.pipeline.model.PullSpec;
import com.epam.aidial.analytics.service.table.ColumnMappingEntity;
import com.epam.aidial.analytics.service.table.WriteDateValidator;
import com.epam.aidial.analytics.service.table.WriteNumericRangeValidator;
import com.epam.aidial.analytics.service.table.WriteTimestampNormalizer;
import com.epam.aidial.analytics.service.table.WriteValuePreparer;
import com.epam.aidial.analytics.web.dto.pull.SnapshotRequest;
import com.epam.aidial.analytics.web.dto.query.QueryFieldType;
import org.springframework.util.unit.DataSize;
import tools.jackson.databind.json.JsonMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** A budget declaration and its target, shared by the unit tests of the comparison. */
final class PullTestData {

    static final JsonMapper JSON = JsonMapper.builder().build();
    static final PullValues VALUES = new PullValues(new WriteValuePreparer(new WriteTimestampNormalizer(), new WriteDateValidator(),
            new WriteNumericRangeValidator()), new WriteTimestampNormalizer(), JSON);

    private PullTestData() {
    }

    static PullSnapshotReader reader(int maxRecords) {
        return new PullSnapshotReader(VALUES, new PullProperties(maxRecords, DataSize.ofMegabytes(1)));
    }

    static ColumnMappingEntity column(String name, QueryFieldType type, boolean nullable) {
        final ColumnMappingEntity column = new ColumnMappingEntity();
        column.setName(name);
        column.setSourceName(name);
        column.setType(type);
        column.setNullable(nullable);
        return column;
    }

    static PullTarget target(boolean history, PullTarget.Column... extra) {
        final List<PullTarget.Column> columns = new ArrayList<>(List.of(
                new PullTarget.Column(column("id", QueryFieldType.STRING, false), "id"),
                new PullTarget.Column(column("limit_month", QueryFieldType.DECIMAL, true), "limits.month"),
                new PullTarget.Column(column("edited", QueryFieldType.TIMESTAMP, true), "updatedAt")));
        columns.addAll(List.of(extra));
        return new PullTarget("budgets", columns, List.of(columns.getFirst()),
                history ? new PullTarget.History("valid_from", "valid_to", "valid_from_source") : null);
    }

    static PullSpec spec(boolean history, boolean asOf, Integer maxClosed, Boolean allowEmpty) {
        return new PullSpec(new PullSpec.Source("dial-core", "v1/budgets", "budgets", Map.of("formatVersion", 1),
                asOf ? new PullSpec.AsOf("builtAt", "3m") : null, null), List.of(),
                new PullSpec.Write(history ? "history" : "latest", List.of("id"), history ? "updatedAt" : null),
                new PullSpec.Guards(maxClosed, allowEmpty)).withDefaults();
    }

    /** A document as the endpoint parses it. */
    static Map<String, Object> document(String json) {
        return JSON.readValue("{\"generation\":1,\"document\":" + json + "}", SnapshotRequest.class).document();
    }
}
