package com.epam.aidial.analytics.web.controller.query;

import com.epam.aidial.analytics.service.query.StructuredQueryService;
import com.epam.aidial.analytics.service.query.model.StructuredQuery;
import com.epam.aidial.analytics.service.query.repository.QueryResultPage;
import com.epam.aidial.analytics.service.query.sql.SqlCompositeTranslation;
import com.epam.aidial.analytics.service.query.sql.SqlExecutableStatement;
import com.epam.aidial.analytics.service.query.sql.SqlStatementPlan;
import com.epam.aidial.analytics.service.query.sql.SqlTranslation;
import com.epam.aidial.analytics.web.dto.query.SqlQueryRequestDto;
import com.epam.aidial.analytics.web.openapi.ApiPreview;
import com.epam.aidial.analytics.web.security.Privilege;
import com.epam.aidial.analytics.web.security.RequiresPrivilege;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.headers.Header;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.util.Optional;

/**
 * The CSV response form of {@link StructuredQueryController} and {@link SqlQueryController}: the same
 * request bodies, run through the same service calls — so the same governance, limits and errors — with
 * the result written as an RFC 4180 attachment by {@link CsvResultWriter} instead of the JSON envelope.
 *
 * <p>The response's {@code Content-Type} is set explicitly, which bypasses content negotiation: the CSV is
 * returned whatever the request's {@code Accept} says. A failure still leaves as the {@code ErrorView} JSON
 * of the matching {@code DefaultExceptionHandler} method.
 *
 * <p>That is capped mode. With {@code query.csv.streaming=true} a {@link CsvStreamer} is present and both endpoints
 * stream instead: no default or maximum limit, rows written as ClickHouse produces them, and a failure after the first
 * byte ends the response incomplete rather than as an {@code ErrorView}. A catalog statement is answered as in capped
 * mode, without a slot.
 */
@RestController
@RequiredArgsConstructor
@Tag(name = QueryApiTag.NAME, description = QueryApiTag.DESCRIPTION)
@ApiPreview
public class QueryCsvController {

    static final String EXECUTE_CSV_PATH = "/v1/queries/execute-csv";
    static final String EXECUTE_SQL_CSV_PATH = "/v1/queries/execute-sql-csv";
    static final MediaType TEXT_CSV = new MediaType("text", "csv", StandardCharsets.UTF_8);
    static final String TOTAL_COUNT_HEADER = "X-Total-Count";

    static final String CONTENT_DISPOSITION =
            ContentDisposition.attachment().filename("result.csv").build().toString();

    private static final String STREAMING_LIMITS = " With `QUERY_CSV_STREAMING=true` (streaming mode) there is no default"
            + " or maximum limit: a request with no limit returns every row, a stated limit runs as written, rows are"
            + " written as they are produced with no `Content-Length`, and a failure after the first byte ends the"
            + " connection without completing the response, so a transfer that did not complete is an incomplete export.";

    private final StructuredQueryService queryService;
    private final SqlStatementRunner sqlStatementRunner;
    private final CsvResultWriter csvResultWriter;
    /** Present in streaming mode only. */
    private final Optional<CsvStreamer> streamer;

    @PostMapping(EXECUTE_CSV_PATH)
    @RequiresPrivilege(value = Privilege.TABLE_READ, deferred = true)
    @Operation(operationId = "executeQueryCsv",
            summary = "Execute a structured query, returning CSV",
            description = "Runs the structured query exactly as `/v1/queries/execute` does — same request body,"
                    + " validation, default limit 100 and maximum limit 1000 (a higher limit is rejected, never"
                    + " clamped), budget and errors — and returns the result as an RFC 4180 CSV attachment: UTF-8"
                    + " without a BOM, CRLF line ends, a header row that is present even when no row matches."
                    + " A null cell is an empty field, the empty string is `\"\"`, arrays and objects are compact"
                    + " JSON text, and nothing is escaped for spreadsheets. `totalCount` (offset paging with"
                    + " `include_total`) is returned in the `X-Total-Count` header. Errors are `ErrorView` JSON."
                    + STREAMING_LIMITS + " `include_total` is then ignored and no `X-Total-Count` is sent.")
    @ApiResponse(
            responseCode = "200",
            description = "Query result as CSV",
            headers = @Header(name = TOTAL_COUNT_HEADER,
                    description = "Total matching rows; only for row-mode offset paging with include_total=true, in capped mode",
                    schema = @Schema(type = "integer")),
            content = @Content(mediaType = "text/csv", schema = @Schema(type = "string")))
    @ApiResponse(responseCode = "400", description = "Unknown entity/field/function or unsupported query feature")
    @ApiResponse(responseCode = "422",
            description = "Query exceeded the configured execution budget (`query_budget_exceeded`).")
    @ApiResponse(responseCode = "429",
            description = "Streaming mode only: every streamed CSV export slot is taken (`csv_stream_limit_reached`); retry later.")
    public ResponseEntity<byte[]> executeCsv(@Valid @RequestBody StructuredQuery query, HttpServletRequest request,
            HttpServletResponse response) {
        if (streamer.isPresent()) {
            streamer.get().export(request, response,
                    (timeout, timeoutProperty, groupRows, sink) -> queryService.stream(query, timeout, timeoutProperty, groupRows, sink));
            return null;
        }
        return csv(queryService.execute(query));
    }

    @PostMapping(EXECUTE_SQL_CSV_PATH)
    @RequiresPrivilege(value = Privilege.TABLE_READ, deferred = true)
    @Operation(operationId = "executeSqlCsv",
            summary = "Execute an ad-hoc SQL SELECT, returning CSV",
            description = "Runs the statement exactly as `/v1/queries/execute-sql` does — same SQL subset,"
                    + " governance, limits, `INFORMATION_SCHEMA` handling and errors — and returns the result as"
                    + " an RFC 4180 CSV attachment in the format `/v1/queries/execute-csv` describes. The header"
                    + " row carries the same column names execute-sql uses as row keys." + STREAMING_LIMITS
                    + " An `INFORMATION_SCHEMA` statement is answered as in capped mode.")
    @ApiResponse(
            responseCode = "200",
            description = "Query result as CSV",
            content = @Content(mediaType = "text/csv", schema = @Schema(type = "string")))
    @ApiResponse(responseCode = "400", description = "SQL parse/validation failure or unsupported SQL construct")
    @ApiResponse(responseCode = "422",
            description = "Query exceeded the configured execution budget (`query_budget_exceeded`).")
    @ApiResponse(responseCode = "429",
            description = "Streaming mode only: every streamed CSV export slot is taken (`csv_stream_limit_reached`); retry later.")
    public ResponseEntity<byte[]> executeSqlCsv(@Valid @RequestBody SqlQueryRequestDto request, HttpServletRequest httpRequest,
            HttpServletResponse response) {
        if (streamer.isEmpty()) {
            return csv(sqlStatementRunner.run(request.sql()));
        }
        // Planned before a slot is taken: planning reads the catalog, never ClickHouse, and a catalog statement takes none.
        final SqlStatementPlan plan = sqlStatementRunner.plan(request.sql());
        if (!(plan instanceof SqlExecutableStatement statement)) {
            return csv(sqlStatementRunner.run(plan));
        }
        streamer.get().export(httpRequest, response, (timeout, timeoutProperty, groupRows, sink) -> {
            switch (statement) {
                case SqlTranslation translation -> queryService.stream(translation.query(), timeout, timeoutProperty, groupRows, sink);
                case SqlCompositeTranslation composite -> queryService.stream(composite.query(), timeout, timeoutProperty, groupRows, sink);
            }
        });
        return null;
    }

    private ResponseEntity<byte[]> csv(QueryResultPage page) {
        final ResponseEntity.BodyBuilder response = ResponseEntity.ok()
                .contentType(TEXT_CSV)
                .header(HttpHeaders.CONTENT_DISPOSITION, CONTENT_DISPOSITION);
        if (page.totalCount() != null) {
            response.header(TOTAL_COUNT_HEADER, page.totalCount().toString());
        }
        return response.body(csvResultWriter.write(page.columns(), page.rows()));
    }
}
