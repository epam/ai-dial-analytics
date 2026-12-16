package com.epam.aidial.analytics.service.pipeline;

import com.epam.aidial.analytics.service.query.model.StructuredQuery;
import com.epam.aidial.analytics.service.query.sql.SqlInsertPlan;
import com.epam.aidial.analytics.service.query.sql.SqlQueryFrontEnd;
import com.epam.aidial.analytics.service.query.sql.SqlTranslation;
import com.epam.aidial.analytics.service.table.TableDefinitionRepository;
import com.epam.aidial.analytics.web.security.Privilege;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** The best-effort read of an aggregate's input table asks at the query bar, so a reader without TABLE_GET is served. */
class AggregateSqlReaderTest {

    private static final String SQL = "INSERT INTO rollup (n) SELECT count() FROM source_table";

    @Test
    void inputTableOfPlansAtTheReadBar() {
        final SqlQueryFrontEnd frontEnd = mock(SqlQueryFrontEnd.class);
        final TableDefinitionRepository definitions = mock(TableDefinitionRepository.class);
        final StructuredQuery query = mock(StructuredQuery.class);
        when(query.entity()).thenReturn("source_table");
        when(frontEnd.planInsert(SQL, Privilege.TABLE_READ))
                .thenReturn(new SqlInsertPlan("rollup", List.of("n"), new SqlTranslation(query, List.of(), false)));
        when(definitions.existsById("source_table")).thenReturn(true);

        assertThat(new AggregateSqlReader(frontEnd, definitions).inputTableOf(SQL)).contains("source_table");
        verify(frontEnd, never()).planInsert(any(), eq(Privilege.TABLE_GET));
    }
}
