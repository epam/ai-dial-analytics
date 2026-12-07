package com.epam.aidial.analytics.clickhouse;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The read client's pool: client-v2's default of 10, plus two connections for each stream an enabled surface admits,
 * so the reads that are not streams keep their 10 whatever the streams hold.
 */
class ClickHouseClientsTest {

    @Test
    void neitherSurfaceKeepsTheDefaultPool() {
        assertThat(ClickHouseClients.readConnections(false, 4, false, 4)).isEqualTo(10);
    }

    @Test
    void flightAloneAddsTwoPerFlightStream() {
        assertThat(ClickHouseClients.readConnections(true, 4, false, 6)).isEqualTo(18);
    }

    @Test
    void csvStreamingAloneAddsTwoPerCsvStream() {
        assertThat(ClickHouseClients.readConnections(false, 6, true, 4)).isEqualTo(18);
    }

    @Test
    void bothSurfacesAddTwoPerStreamOfEach() {
        assertThat(ClickHouseClients.readConnections(true, 3, true, 5)).isEqualTo(26);
    }
}
