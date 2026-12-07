package com.epam.aidial.analytics.clickhouse.replication;

import com.clickhouse.client.api.Client;
import com.clickhouse.client.api.ServerException;
import com.clickhouse.client.api.query.QuerySettings;
import com.epam.aidial.analytics.clickhouse.ClickHouseClientWrapper;
import com.epam.aidial.analytics.clickhouse.ClickHouseFailures;
import com.epam.aidial.analytics.clickhouse.ClickHouseWriterClient;
import com.epam.aidial.analytics.configuration.ClickHouseProperties;
import com.epam.aidial.analytics.configuration.ClickHouseReplicasProperties;
import com.epam.aidial.analytics.configuration.ClickHouseRoutingProperties;
import com.epam.aidial.analytics.configuration.ClickHouseWriterProperties;
import com.epam.aidial.analytics.exception.ClickHouseQueryException;
import com.epam.aidial.analytics.exception.ClickHouseUnavailableException;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.net.ConnectException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;

/** Which replica each unit of work is routed to; see the clickhouse-replication spec. */
class ReplicaRouterTest {

    private static final ClickHouseProperties CONNECTION = new ClickHouseProperties("chi-0", 8123, "adas", "reader", "");

    private final ReplicaMeters meters = new ReplicaMeters(new SimpleMeterRegistry());
    private final ClickHouseTopology topology = new ClickHouseTopology(CONNECTION, new ClickHouseWriterProperties("writer", ""),
            ClickHouseReplicasProperties.defaults(), mock(ClickHouseWriterClient.class), mock(ClickHouseClientWrapper.class),
            meters, new ReplicaHttp(), ReplicaAddressing.REPORTED, host -> List.of());

    private ReplicaRouter router(ClickHouseRoutingProperties routing) {
        return new ReplicaRouter(topology, routing, ClickHouseReplicasProperties.defaults(), CONNECTION, meters);
    }

    private static Replica replica(String name, boolean primary, boolean healthy) {
        return new Replica(name, name + ".hosts", primary, true, healthy);
    }

    @Test
    void beforeAnyDiscoveryEveryRouteIsThePrimary() {
        final ReplicaRouter router = router(ClickHouseRoutingProperties.defaults());
        assertThat(router.home("sessions_rollup").primary()).isTrue();
        assertThat(router.queryTarget().primary()).isTrue();
    }

    @Test
    void singleReplicaRoutesEverythingToItself() {
        topology.seed("chi-0", List.of(replica("chi-0", true, true)));
        final ReplicaRouter router = router(ClickHouseRoutingProperties.defaults());
        assertThat(router.home("sessions_rollup").name()).isEqualTo("chi-0");
        assertThat(router.queryTarget().name()).isEqualTo("chi-0");
    }

    @Test
    void homesAreStableAndOffThePrimary() {
        topology.seed("chi-0", List.of(replica("chi-0", true, true), replica("chi-1", false, true),
                replica("chi-2", false, true)));
        final ReplicaRouter router = router(ClickHouseRoutingProperties.defaults());
        final Set<String> homes = new HashSet<>();
        for (int i = 0; i < 50; i++) {
            final String pipeline = "pipeline-" + i;
            final String home = router.home(pipeline).name();
            assertThat(router.home(pipeline).name()).isEqualTo(home);
            homes.add(home);
        }
        assertThat(homes).containsExactlyInAnyOrder("chi-1", "chi-2");
    }

    /** Rendezvous hashing: removing a replica moves only the pipelines whose home it was. */
    @Test
    void replicaLeavingMovesOnlyItsOwnPipelines() {
        topology.seed("chi-0", List.of(replica("chi-0", true, true), replica("chi-1", false, true),
                replica("chi-2", false, true), replica("chi-3", false, true)));
        final ReplicaRouter router = router(ClickHouseRoutingProperties.defaults());
        final List<String> before = new ArrayList<>();
        for (int i = 0; i < 60; i++) {
            before.add(router.home("p" + i).name());
        }
        topology.seed("chi-0", List.of(replica("chi-0", true, true), replica("chi-1", false, true),
                replica("chi-3", false, true)));
        for (int i = 0; i < 60; i++) {
            if (!before.get(i).equals("chi-2")) {
                assertThat(router.home("p" + i).name()).isEqualTo(before.get(i));
            }
        }
    }

    /** A lagging replica would have its runs wait out the sync timeout; it is no pipeline's home until it is healthy. */
    @Test
    void homesSkipUnhealthyReplicasAndFallBackToThePrimary() {
        topology.seed("chi-0", List.of(replica("chi-0", true, true), replica("chi-1", false, true),
                replica("chi-2", false, false)));
        final ReplicaRouter router = router(ClickHouseRoutingProperties.defaults());
        for (int i = 0; i < 30; i++) {
            assertThat(router.home("p" + i).name()).isEqualTo("chi-1");
        }
        topology.seed("chi-0", List.of(replica("chi-0", true, true), replica("chi-1", false, false)));
        assertThat(router.home("sessions_rollup").primary()).isTrue();
    }

    @Test
    void pipelinesPinnedToThePrimaryStayThere() {
        topology.seed("chi-0", List.of(replica("chi-0", true, true), replica("chi-1", false, true)));
        final ReplicaRouter router = router(new ClickHouseRoutingProperties(ClickHouseRoutingProperties.Route.REPLICAS,
                ClickHouseRoutingProperties.Route.PRIMARY));
        assertThat(router.home("sessions_rollup").primary()).isTrue();
    }

    @Test
    void withTwoOrMoreHealthyNonPrimaryReplicasQueriesStayOffThePrimary() {
        topology.seed("chi-0", List.of(replica("chi-0", true, true), replica("chi-1", false, true),
                replica("chi-2", false, true), replica("chi-3", false, false)));
        final ReplicaRouter router = router(ClickHouseRoutingProperties.defaults());
        final Set<String> served = new HashSet<>();
        for (int i = 0; i < 20; i++) {
            served.add(router.queryTarget().name());
        }
        assertThat(served).containsExactlyInAnyOrder("chi-1", "chi-2");
    }

    @Test
    void withExactlyOneNonPrimaryReplicaThePrimarySharesQueries() {
        topology.seed("chi-0", List.of(replica("chi-0", true, true), replica("chi-1", false, true)));
        final ReplicaRouter router = router(ClickHouseRoutingProperties.defaults());
        final Set<String> served = new HashSet<>();
        for (int i = 0; i < 20; i++) {
            served.add(router.queryTarget().name());
        }
        assertThat(served).containsExactlyInAnyOrder("chi-0", "chi-1");
    }

    @Test
    void unreachableReplicaFallsBackToThePrimaryAndIsExcluded() {
        topology.seed("chi-0", List.of(replica("chi-0", true, true), replica("chi-1", false, true),
                replica("chi-2", false, true)));
        final ReplicaRouter router = router(ClickHouseRoutingProperties.defaults());
        final List<String> ran = new ArrayList<>();
        final String answer = router.query(() -> {
            final ReplicaTarget bound = ReplicaScope.current().orElseThrow();
            ran.add(bound.name());
            if (!bound.primary()) {
                throw new RuntimeException(new ConnectException("refused"));
            }
            return "from " + bound.name();
        });
        assertThat(answer).isEqualTo("from chi-0");
        assertThat(ran).hasSize(2);
        assertThat(topology.candidates()).extracting(Replica::name).doesNotContain(ran.getFirst());
    }

    /** A streaming body that already handed rows to its caller must not be re-run: the caller would see them twice. */
    @Test
    void streamingBodyIsNotReRunOnceItHasSentRows() {
        topology.seed("chi-0", List.of(replica("chi-0", true, true), replica("chi-1", false, true),
                replica("chi-2", false, true)));
        final ReplicaRouter router = router(ClickHouseRoutingProperties.defaults());
        final List<String> ran = new ArrayList<>();
        final RuntimeException refused = new RuntimeException(new ConnectException("refused"));

        assertThatThrownBy(() -> router.queryWithin(spent -> {
            ran.add(ReplicaScope.current().orElseThrow().name());
            throw refused;
        }, () -> false)).isSameAs(refused);
        assertThat(ran).hasSize(1);
    }

    /** Before it has sent anything, a streaming body falls back to the primary like any other user query. */
    @Test
    void streamingBodyIsReRunOnThePrimaryWhileNothingWasSent() {
        topology.seed("chi-0", List.of(replica("chi-0", true, true), replica("chi-1", false, true),
                replica("chi-2", false, true)));
        final ReplicaRouter router = router(ClickHouseRoutingProperties.defaults());

        final String answer = router.queryWithin(spent -> {
            final ReplicaTarget bound = ReplicaScope.current().orElseThrow();
            if (!bound.primary()) {
                throw new RuntimeException(new ConnectException("refused"));
            }
            return "from " + bound.name();
        }, () -> true);
        assertThat(answer).isEqualTo("from chi-0");
    }

    @Test
    void replicaBehindOnDdlFallsBackToThePrimary() {
        topology.seed("chi-0", List.of(replica("chi-0", true, true), replica("chi-1", false, true),
                replica("chi-2", false, true)));
        final ReplicaRouter router = router(ClickHouseRoutingProperties.defaults());
        final String answer = router.query(() -> {
            if (!ReplicaScope.current().orElseThrow().primary()) {
                throw new ClickHouseQueryException("rejected", new ServerException(47, "unknown", 404, "q"));
            }
            return "primary";
        });
        assertThat(answer).isEqualTo("primary");
        assertThat(topology.candidates()).hasSize(3);
    }

    /** The re-run is told what the failed attempt spent, so it runs under what is left of the request's ceiling. */
    @Test
    void reRunOnThePrimaryIsToldWhatTheFailedAttemptSpent() {
        topology.seed("chi-0", List.of(replica("chi-0", true, true), replica("chi-1", false, true),
                replica("chi-2", false, true)));
        final ReplicaRouter router = router(ClickHouseRoutingProperties.defaults());
        final List<Duration> spent = new ArrayList<>();
        router.queryWithin(attempt -> {
            spent.add(attempt);
            if (!ReplicaScope.current().orElseThrow().primary()) {
                sleep(20);
                throw new RuntimeException(new ConnectException("refused"));
            }
            return "primary";
        });
        assertThat(spent).hasSize(2);
        assertThat(spent.getFirst()).isZero();
        assertThat(spent.get(1)).isGreaterThanOrEqualTo(Duration.ofMillis(20));
    }

    /** A name unknown on the primary too is the query's own error: it is not counted as DDL lag. */
    @Test
    void nameUnknownOnThePrimaryTooIsNotCountedAsDdlLag() {
        final SimpleMeterRegistry registry = new SimpleMeterRegistry();
        final ReplicaMeters counting = new ReplicaMeters(registry);
        topology.seed("chi-0", List.of(replica("chi-0", true, true), replica("chi-1", false, true),
                replica("chi-2", false, true)));
        final ReplicaRouter router = new ReplicaRouter(topology, ClickHouseRoutingProperties.defaults(),
                ClickHouseReplicasProperties.defaults(), CONNECTION, counting);
        assertThatThrownBy(() -> router.query(() -> {
            throw new ClickHouseQueryException("rejected", new ServerException(47, "unknown", 404, "q"));
        })).isInstanceOf(ClickHouseQueryException.class);
        assertThat(registry.find(ReplicaMeters.QUERY_FALLBACK).counters()).allSatisfy(c -> assertThat(c.count()).isZero());
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }

    @Test
    void routingQueriesToThePrimaryIgnoresReplicas() {
        topology.seed("chi-0", List.of(replica("chi-0", true, true), replica("chi-1", false, true),
                replica("chi-2", false, true)));
        final ReplicaRouter router = router(new ClickHouseRoutingProperties(ClickHouseRoutingProperties.Route.PRIMARY,
                ClickHouseRoutingProperties.Route.REPLICAS));
        assertThat(router.queryTarget().primary()).isTrue();
    }

    /** A replica dropped from the routing set while a query holds it answers unavailable, and the query re-runs. */
    @Test
    void replicaThatLeftTheRoutingSetFallsBackToThePrimary() {
        topology.seed("chi-0", List.of(replica("chi-0", true, true), replica("chi-1", false, true),
                replica("chi-2", false, true)));
        final ReplicaRouter router = router(ClickHouseRoutingProperties.defaults());
        final List<RuntimeException> failures = new ArrayList<>();
        final String answer = router.query(() -> {
            final ReplicaTarget bound = ReplicaScope.current().orElseThrow();
            if (!bound.primary()) {
                // A refresh closing the replica's clients under the query.
                topology.shutdown();
                try {
                    bound.readClient();
                } catch (RuntimeException ex) {
                    failures.add(ex);
                    throw ex;
                }
            }
            return "from " + bound.name();
        });
        assertThat(answer).isEqualTo("from chi-0");
        assertThat(failures).singleElement().isInstanceOf(ClickHouseUnavailableException.class)
                .satisfies(ex -> assertThat(ClickHouseFailures.isUnavailable(ex)).isTrue());
    }

    /** A table-sync round slower than half the safety lag is repeated, and refused after three. */
    @Test
    void slowSyncRoundsAreRepeatedThenRefused() {
        final AtomicInteger syncs = new AtomicInteger();
        final ReplicaRouter router = routerSyncingIn(Duration.ofMillis(30), syncs);
        final SyncPlan plan = SyncPlan.of(List.of("dial_usage_log"), List.of(), null).withSafetyLag(Duration.ofMillis(20));
        assertThatThrownBy(() -> router.openRun("sessions_rollup", plan)).isInstanceOf(ClickHouseUnavailableException.class)
                .hasMessageContaining("safety lag");
        // One database sync, then one table sync per round.
        assertThat(syncs).hasValue(1 + ReplicaRouter.SYNC_ROUNDS);
    }

    @Test
    void quickSyncRoundIsNotRepeated() {
        final AtomicInteger syncs = new AtomicInteger();
        final ReplicaRouter router = routerSyncingIn(Duration.ZERO, syncs);
        final SyncPlan plan = SyncPlan.of(List.of("dial_usage_log"), List.of(), null).withSafetyLag(Duration.ofSeconds(5));
        try (ReplicaRouter.PipelineRun run = router.openRun("sessions_rollup", plan)) {
            assertThat(run.replica()).isEqualTo("primary");
        }
        assertThat(syncs).hasValue(2);
    }

    private ReplicaRouter routerSyncingIn(Duration each, AtomicInteger syncs) {
        final Client client = mock(Client.class);
        given(client.queryAll(anyString(), any(QuerySettings.class))).willAnswer(call -> {
            syncs.incrementAndGet();
            Thread.sleep(each.toMillis());
            return List.of();
        });
        final ClickHouseWriterClient writer = mock(ClickHouseWriterClient.class);
        given(writer.primaryClient()).willReturn(client);
        final ClickHouseTopology single = new ClickHouseTopology(CONNECTION, new ClickHouseWriterProperties("writer", ""),
                ClickHouseReplicasProperties.defaults(), writer, mock(ClickHouseClientWrapper.class), meters,
                new ReplicaHttp(), ReplicaAddressing.REPORTED, host -> List.of());
        return new ReplicaRouter(single, ClickHouseRoutingProperties.defaults(), ClickHouseReplicasProperties.defaults(),
                CONNECTION, meters);
    }
}
