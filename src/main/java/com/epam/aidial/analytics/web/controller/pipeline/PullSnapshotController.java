package com.epam.aidial.analytics.web.controller.pipeline;

import com.epam.aidial.analytics.service.enrichment.support.RunnerContract;
import com.epam.aidial.analytics.service.pull.PullRunService;
import com.epam.aidial.analytics.web.dto.pull.SnapshotPreviewRequest;
import com.epam.aidial.analytics.web.dto.pull.SnapshotRequest;
import com.epam.aidial.analytics.web.dto.pull.SnapshotResponses.SnapshotPreviewResponse;
import com.epam.aidial.analytics.web.dto.pull.SnapshotResponses.SnapshotResponse;
import com.epam.aidial.analytics.web.mapper.pipeline.PullRunMapper;
import com.epam.aidial.analytics.web.openapi.ApiInternal;
import com.epam.aidial.analytics.web.security.Privilege;
import com.epam.aidial.analytics.web.security.RequiresPrivilege;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.enums.ParameterIn;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Where the Enrichment Runner posts what it fetched for a {@code pull} pipeline (capability {@code pull-pipeline}). */
@RestController
@RequestMapping("/v1/pipelines/{name}/snapshot")
@RequiredArgsConstructor
@Tag(name = "Pipelines", description = "Declare and operate pipelines: in-DB rollups and enrichments.")
public class PullSnapshotController {

    private static final String CONTRACT_HEADER_DOC = "The ADAS <-> Enrichment Runner contract version the caller was built against";

    private final PullRunService runs;
    private final PullRunMapper mapper;

    @PostMapping
    @ApiInternal
    @RequiresPrivilege(value = Privilege.TABLE_WRITE, deferred = true)
    @Parameter(in = ParameterIn.HEADER, name = RunnerContract.HEADER, required = true,
            description = CONTRACT_HEADER_DOC, example = RunnerContract.VERSION_VALUE, schema = @Schema(type = "string"))
    @ApiResponse(responseCode = "200", description = "The decision: `unchanged`, `pending`, `applied`, `mismatched` or `held`")
    @ApiResponse(responseCode = "400", description = "A malformed body, a missing `generation` or `document`, or `approve_held` "
            + "without `confirm_digest` (`bad_request`)")
    @ApiResponse(responseCode = "403", description = "No `write` on the target (`pipeline_access_denied`), or `approve_held` "
            + "without `REGISTRY_ADMIN` (`forbidden`)")
    @ApiResponse(responseCode = "404", description = "No such pipeline (`unknown_pipeline`)")
    @ApiResponse(responseCode = "409", description = "Contract version missing or different (`runner_contract_required`, "
            + "`runner_contract_mismatch`); the pipeline is disabled (`pipeline_conflict`); the snapshot was fetched under "
            + "another generation (`pull_declaration_changed`); or another run is in progress (`pull_in_progress`)")
    @ApiResponse(responseCode = "413", description = "The body or its record count is over the limit (`payload_too_large`)")
    @ApiResponse(responseCode = "422", description = "The declaration would not arm (`pipeline_validation_failed`), or the "
            + "snapshot is refused whole (`snapshot_format_unsupported`, `snapshot_stale`, `snapshot_invalid`)")
    @ApiResponse(responseCode = "503", description = "ClickHouse is unavailable; the same body may be posted again "
            + "(`clickhouse_unavailable`)")
    @Operation(operationId = "writePipelineSnapshot",
            summary = "Compare a fetched snapshot with a pull pipeline's table and write the difference",
            description = "Validates the whole snapshot and compares it with the target. A change is written only when a "
                    + "second fetch, posted with the first answer's `digest` as `confirm_digest`, shows the same change. "
                    + "Posting the same body again is safe.")
    public SnapshotResponse post(@Parameter(description = "Pipeline name") @PathVariable String name,
            @RequestBody SnapshotRequest request) {
        return mapper.toResponse(runs.post(name, request.generation(), request.document(), request.confirmDigest(),
                Boolean.TRUE.equals(request.approveHeld())));
    }

    @PostMapping("/preview")
    @ApiInternal
    @RequiresPrivilege(Privilege.REGISTRY_ADMIN)
    @Parameter(in = ParameterIn.HEADER, name = RunnerContract.HEADER, required = true,
            description = CONTRACT_HEADER_DOC, example = RunnerContract.VERSION_VALUE, schema = @Schema(type = "string"))
    @ApiResponse(responseCode = "200", description = "What a confirmed run would do; nothing was written")
    @ApiResponse(responseCode = "400", description = "A malformed body, or a missing `generation` or `document` (`bad_request`)")
    @ApiResponse(responseCode = "403", description = "No `REGISTRY_ADMIN` (`forbidden`), no `read` or `write` on the target "
            + "(`pipeline_access_denied`), or a row-confined caller (`row_policy_confined`)")
    @ApiResponse(responseCode = "404", description = "No such pipeline (`unknown_pipeline`)")
    @ApiResponse(responseCode = "409", description = "Contract version missing or different (`runner_contract_required`, "
            + "`runner_contract_mismatch`), or another generation (`pull_declaration_changed`)")
    @ApiResponse(responseCode = "413", description = "The body or its record count is over the limit (`payload_too_large`)")
    @ApiResponse(responseCode = "422", description = "As for a run")
    @Operation(operationId = "previewPipelineSnapshot",
            summary = "Try a fetched snapshot against a pull pipeline's table",
            description = "Runs every check and the comparison of a run and returns up to 100 changes with their values. "
                    + "Writes nothing, and serves a disabled pipeline. The runner forwards the credential of the person who "
                    + "asked for the dry run.")
    public SnapshotPreviewResponse preview(@Parameter(description = "Pipeline name") @PathVariable String name,
            @RequestBody SnapshotPreviewRequest request) {
        return mapper.toPreviewResponse(runs.preview(name, request.generation(), request.document()));
    }
}
