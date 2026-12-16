package com.epam.aidial.analytics.service.query;

import com.epam.aidial.analytics.service.query.model.StructuredQuery;
import com.epam.aidial.analytics.web.security.Privilege;
import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** A pipeline preview's portable rendering resolves the entity at the query bar, never the management one. */
class PortableQueryRendererTest {

    @Test
    void tryRenderResolvesTheEntityAtTheReadBar() {
        final CatalogQueryService catalog = mock(CatalogQueryService.class);
        final StructuredQuery query = mock(StructuredQuery.class);
        when(query.entity()).thenReturn("source_table");
        when(catalog.findModel("source_table", Privilege.TABLE_READ)).thenReturn(Optional.empty());

        final PortableQueryRenderer.Portable portable = new PortableQueryRenderer(catalog, null, null, null, null).tryRender(query);

        assertThat(portable.refusal()).isEqualTo("entity 'source_table' is not queryable by the caller");
        verify(catalog).findModel("source_table", Privilege.TABLE_READ);
        verify(catalog, never()).findModel(anyString(), eq(Privilege.TABLE_GET));
    }
}
