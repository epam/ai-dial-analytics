#!/usr/bin/env python3
"""Example pandas client for the ADAS Arrow Flight SQL endpoint.

Shows how an analytical consumer queries ADAS with plain SQL over the ADBC
Flight SQL driver and lands results directly in typed pandas DataFrames.
Noteworthy behaviors demonstrated along the way:

- The ADBC driver internally tries to PREPARE every statement; ADAS is
  statement-only and answers UNIMPLEMENTED, and the driver transparently
  falls back to ad-hoc execution -- so plain cursor.execute() just works.
- Results arrive typed: timestamps come back as tz-aware datetime64 columns,
  no epoch-millis parsing needed.
- The row ceiling is the server's. By default (FLIGHT_MAX_ROWS=-1) every row
  is streamed and a LIMIT runs as written. Under a positive cap, a LIMIT above
  it is clamped, and the call fails only when the result truly exceeds it.
- Governance is enforced server-side: SQL the structured-query DSL cannot
  express and write statements are rejected with INVALID_ARGUMENT.
- Columns come from the entity itself (SELECT * and its Arrow schema), so
  --entity works for any entity or user table.
- An optional ADAS_API_KEY is forwarded as the `api-key` gRPC call header, so
  the same example runs unchanged against an oidc-secured endpoint; without it
  the connection is open, matching the default security.mode=none.

Prerequisites: see README.md. Exits non-zero if a query that must be rejected
is accepted or rejected for another reason, if the row-ceiling step fails for
any reason other than the row maximum, or if the server rejects the GROUP BY
column.

Usage:
    python arrow_client.py
    python arrow_client.py --flight-uri grpc://host:port
    ADAS_API_KEY=dial_xxx python arrow_client.py       # security.mode=oidc
"""

from __future__ import annotations

import argparse
import os
import sys

import adbc_driver_flightsql.dbapi as flight_sql
import pandas as pd
import pyarrow as pa

DEFAULT_FLIGHT_URI = "grpc://localhost:32010"
DEFAULT_ENTITY = "dial_usage_log"
PREFERRED_GROUP_KEY = "event_kind"
# The server's refusal of a result larger than FLIGHT_MAX_ROWS ("the result exceeds the maximum of N rows ...").
ROW_CEILING_MESSAGE = "the result exceeds the maximum of"
# The governance refusals steps 5 and 6 demonstrate; any other error means the step showed something else.
UNEXPRESSIBLE_MESSAGE = "cannot be expressed in the structured query DSL"
WRITE_REJECTED_MESSAGE = "only SELECT statements are supported"


def connect(uri: str, api_key: str | None):
    """Opens the Flight SQL connection, forwarding the API key when one is set.

    The ADBC Flight SQL driver attaches arbitrary per-RPC gRPC headers via
    `adbc.flight.sql.rpc.call_header.<name>` database options; setting the
    `api-key` header lets ADAS introspect the DIAL key on every call (both the
    getFlightInfo translate and the doGet execute). Absent a key the connection
    is open, matching the default security.mode=none.

    autocommit=True: ADAS is read-only and statement-only (no transactions), so
    opting out up front avoids a DB-API autocommit compliance warning.
    """
    db_kwargs = {"adbc.flight.sql.rpc.call_header.api-key": api_key} if api_key else {}
    return flight_sql.connect(uri, db_kwargs=db_kwargs, autocommit=True)


def query_arrow(conn, sql: str) -> pa.Table:
    with conn.cursor() as cursor:
        cursor.execute(sql)
        return cursor.fetch_arrow_table()


def query(conn, sql: str) -> pd.DataFrame:
    return query_arrow(conn, sql).to_pandas()


def quote(name: str) -> str:
    """Double-quotes a column name, so dotted enrichment columns and reserved words work too."""
    return '"' + name.replace('"', '""') + '"'


def is_plain_text(values: pd.Series) -> bool:
    """True when the sample holds at least one value and not every value is a JSON object or array.

    An `object` column travels as Arrow text, exactly like a string column, but it is projection-only:
    grouping on it is rejected. Only its values tell the two apart, so a column with no sampled value
    (all null, or an empty table) is not chosen either: nothing shows it is not JSON.
    """
    sample = values.dropna()
    return len(sample) > 0 and not sample.astype(str).str.lstrip().str[:1].isin(["{", "["]).all()


def qualified(name: str) -> str:
    """Quotes each dot-separated part of an entity name: `adas.value` becomes `"adas"."value"`.

    Quoting keeps a table named after a reserved word working; quoting part by part keeps a
    schema-qualified name resolving.
    """
    return ".".join(quote(part) for part in name.split("."))


def first_line(message: str) -> str:
    return message.splitlines()[0] if message else ""


def plain_text_columns(extract: pa.Table) -> list[str]:
    """The extract's text columns holding plain (non-JSON) values, fewest distinct sampled values first.

    Ordering by distinct values puts a category-like column (a kind, a region) ahead of an id or UUID
    column, whose groups would each hold one row. Ties keep the entity's column order.
    """
    sample = extract.to_pandas()
    columns = [field.name for field in extract.schema
               if (pa.types.is_string(field.type) or pa.types.is_large_string(field.type))
               and is_plain_text(sample[field.name])]
    return sorted(columns, key=lambda name: sample[name].nunique())


def pick_group_key(extract: pa.Table, requested: str | None) -> str:
    """The column steps 3 and 4 group on and project: the requested one, else `event_kind`, else a text column.

    The fallback reads the extract's own Arrow schema and sample, so the example runs against any entity
    rather than assuming `dial_usage_log`'s columns; it is only a guess, and `--group-by` names the column a
    user table is best grouped by. A requested column is passed through as is: `SELECT *` lists only an
    entity's non-heavy source columns, so a valid enrichment column (`deployment_ref.display_name`) is not in
    the extract, and the server is the one to say whether a name resolves.
    """
    if requested:
        return requested
    names = extract.schema.names
    if PREFERRED_GROUP_KEY in names:
        return PREFERRED_GROUP_KEY
    candidates = plain_text_columns(extract)
    if candidates:
        return candidates[0]
    sys.exit("no text column with plain (non-JSON) values in the first rows to group on; "
             f"pass --group-by (columns: {', '.join(names)})")


def pick_text_column(extract: pa.Table, key: str) -> str | None:
    """The column step 5 applies `length` to: the group key when the extract shows it is plain text, else
    another plain text column, else None.

    `length` takes text only, so a number or a timestamp could get the statement refused for its operand
    rather than for the construct the step demonstrates.
    """
    candidates = plain_text_columns(extract)
    if key in candidates:
        return key
    return candidates[0] if candidates else None


def expect_rejected(conn, sql: str, reason: str) -> None:
    """Runs SQL that must fail server-side for the given reason and prints the rejection."""
    try:
        query(conn, sql)
    except Exception as exc:
        message = str(exc)
        if reason not in message:
            sys.exit(f"FAIL: expected a rejection containing {reason!r}, got: {first_line(message)}")
        print(f"   rejected as expected: {first_line(message)}\n")
        return
    sys.exit(f"FAIL: expected a rejection but the query was accepted: {sql}")


def group_by(conn, entity: str, key: str) -> pd.DataFrame:
    """The step-3 aggregate; a column the server rejects ends the example with its reason, not a traceback."""
    column = quote(key)
    try:
        return query(conn, f"SELECT {column}, count(*) AS n FROM {entity} "
                           f"GROUP BY {column} ORDER BY n DESC LIMIT 10")
    except Exception as exc:
        sys.exit(f"FAIL: cannot group on {key!r} (pass another --group-by): {first_line(str(exc))}")


def show_row_ceiling(conn, sql: str) -> None:
    """Runs a statement with a large LIMIT, which a positive FLIGHT_MAX_ROWS (capped mode) clamps.

    By default (FLIGHT_MAX_ROWS=-1) the LIMIT runs as written. In capped mode the literal is still never
    rejected: the statement runs clamped to the maximum and fails only if the
    result really holds more rows than that, so a truncated page is never returned. Which of the two
    happens depends on the entity's size, and both are the expected behaviour. Any other failure is not,
    and stops the example.
    """
    try:
        rows = query_arrow(conn, sql).num_rows
    except Exception as exc:
        message = str(exc)
        if ROW_CEILING_MESSAGE not in message:
            sys.exit(f"FAIL: expected the row-maximum refusal or a result, got: {first_line(message)}")
        print(f"   result exceeds the row maximum, rejected: {first_line(message)}\n")
        return
    print(f"   accepted: {rows} rows, the whole result up to the LIMIT, no truncated page\n")


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__,
                                     formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--flight-uri", default=os.environ.get("ADAS_FLIGHT_URI", DEFAULT_FLIGHT_URI),
                        help=f"Flight SQL endpoint (default {DEFAULT_FLIGHT_URI}, env ADAS_FLIGHT_URI)")
    parser.add_argument("--api-key", default=os.environ.get("ADAS_API_KEY"),
                        help="DIAL API key for the `api-key` call header (env ADAS_API_KEY); only "
                             "needed when ADAS runs with security.mode=oidc")
    parser.add_argument("--entity", default=DEFAULT_ENTITY,
                        help=f"entity to query (default {DEFAULT_ENTITY}); any queryable entity or table works")
    parser.add_argument("--group-by", default=None,
                        help=f"column for the GROUP BY and row-ceiling steps, enrichment columns included (default "
                             f"{PREFERRED_GROUP_KEY} when the entity has it, else the non-JSON text column with the "
                             "fewest distinct values in the first rows)")
    args = parser.parse_args()
    entity = qualified(args.entity)

    print(f"connecting to {args.flight_uri} "
          f"({'with Api-Key' if args.api_key else 'no credentials -- security.mode=none'})\n")
    with connect(args.flight_uri, args.api_key) as conn:
        print(f"1. global aggregate over {args.entity}")
        total = query(conn, f"SELECT count(*) AS n FROM {entity}")
        print(f"   {int(total.iloc[0]['n'])} rows total\n")

        print("2. typed extract (SELECT * expands to the entity's columns server-side)")
        extract = query_arrow(conn, f"SELECT * FROM {entity} LIMIT 100")
        df = extract.to_pandas()
        print(df.head(3).to_string())
        print(f"   dtypes: {dict(df.dtypes.astype(str))}\n")

        key = pick_group_key(extract, args.group_by)
        column = quote(key)

        print(f"3. server-side GROUP BY {key}")
        by_key = group_by(conn, entity, key)
        print(by_key.to_string(index=False) + "\n")

        print("4. row ceiling: a LIMIT runs as written by default; under a cap it is clamped, not rejected")
        show_row_ceiling(conn, f"SELECT {column} FROM {entity} LIMIT 50000")

        print("5. governance: SQL outside the structured-query DSL is rejected")
        text_column = pick_text_column(extract, key)
        if text_column is None:
            print("   skipped: no text column with plain values in the first rows to apply length() to\n")
        else:
            expect_rejected(conn, f"SELECT if(length({quote(text_column)}) > 0, 'a', 'b') FROM {entity}",
                            UNEXPRESSIBLE_MESSAGE)

        print("6. governance: writes are rejected")
        expect_rejected(conn, f"DELETE FROM {entity}", WRITE_REJECTED_MESSAGE)

    print("all examples completed")


if __name__ == "__main__":
    sys.exit(main())
