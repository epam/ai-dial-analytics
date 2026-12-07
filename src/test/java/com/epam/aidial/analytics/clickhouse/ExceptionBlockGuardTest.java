package com.epam.aidial.analytics.clickhouse;

import com.clickhouse.client.api.ServerException;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The block ClickHouse writes into a body it fails partway through, in the wire form measured on 26.8, is never handed
 * to the row reader as data, and is raised with its ClickHouse code; a body without one passes through unchanged.
 */
class ExceptionBlockGuardTest {

    private static final String TAG = "xojvabhbwecsukuh";
    private static final String BLOCK = "\r\n__exception__\r\n" + TAG + "\r\nCode: 159. DB::Exception: Timeout exceeded: elapsed 1.0 seconds,"
            + " maximum: 1. (TIMEOUT_EXCEEDED) (version 26.8.34.13 (official build))\n140 " + TAG + "\r\n__exception__\r\n";

    @Test
    void bodyWithoutBlockPassesThroughWhole() throws IOException {
        final byte[] data = bytes(10_000);

        assertThat(readAll(new ExceptionBlockGuard(new ByteArrayInputStream(data), TAG, "q"), 7)).isEqualTo(data);
    }

    @Test
    void blockIsWithheldAndRaisedWithItsCode() {
        final byte[] data = bytes(5_000);
        final ByteArrayOutputStream delivered = new ByteArrayOutputStream();

        assertThatThrownBy(() -> readInto(guard(data, BLOCK), 13, delivered))
                .isInstanceOf(IOException.class)
                .cause().isInstanceOfSatisfying(ServerException.class, server -> {
                    assertThat(server.getCode()).isEqualTo(159);
                    assertThat(server.getMessage()).contains("Timeout exceeded").doesNotContain(TAG);
                });
        assertThat(delivered.toByteArray()).as("every byte before the block, and none of it").isEqualTo(data);
    }

    /** The opening split across reads, down to one byte at a time, is still recognised before any of it is released. */
    @Test
    void blockSplitAcrossReadsIsStillWithheld() {
        final byte[] data = bytes(100);
        final ByteArrayOutputStream delivered = new ByteArrayOutputStream();
        final InputStream trickle = new ByteArrayInputStream(concat(data, BLOCK.getBytes(StandardCharsets.US_ASCII))) {
            @Override
            public synchronized int read(byte[] b, int off, int len) {
                return super.read(b, off, Math.min(len, 1));
            }
        };

        assertThatThrownBy(() -> readInto(new ExceptionBlockGuard(trickle, TAG, "q"), 3, delivered)).isInstanceOf(IOException.class);
        assertThat(delivered.toByteArray()).isEqualTo(data);
    }

    /** Read a byte at a time, as the row reader takes null flags and lengths, the block is still withheld. */
    @Test
    void blockIsWithheldFromSingleByteReads() {
        // Larger than the guard's window, so most bytes are taken on the single-byte fast path.
        final byte[] data = bytes(200_000);
        final ByteArrayOutputStream delivered = new ByteArrayOutputStream();
        final InputStream guard = guard(data, BLOCK);

        assertThatThrownBy(() -> {
            int next;
            while ((next = guard.read()) >= 0) {
                delivered.write(next);
            }
        }).isInstanceOf(IOException.class);
        assertThat(delivered.toByteArray()).isEqualTo(data);
    }

    @Test
    void messageWithLineBreaksIsKeptWhole() {
        final String block = "\r\n__exception__\r\n" + TAG + "\r\nCode: 27. DB::Exception: Cannot parse input:\nat row 3"
                + " (CANNOT_PARSE_INPUT_ASSERTION_FAILED)\n90 " + TAG + "\r\n__exception__\r\n";

        assertThatThrownBy(() -> readInto(guard(bytes(10), block), 13, new ByteArrayOutputStream()))
                .cause().isInstanceOfSatisfying(ServerException.class, server -> {
                    assertThat(server.getCode()).isEqualTo(27);
                    assertThat(server.getMessage()).contains("at row 3").doesNotContain(TAG);
                });
    }

    /** Data that looks like the marker but carries another tag is data. */
    @Test
    void markerWithAnotherTagIsData() throws IOException {
        final byte[] data = ("row\r\n__exception__\r\nsomeothertagxxxx\r\nnot an error").getBytes(StandardCharsets.US_ASCII);

        assertThat(readAll(new ExceptionBlockGuard(new ByteArrayInputStream(data), TAG, "q"), 4)).isEqualTo(data);
    }

    private static ExceptionBlockGuard guard(byte[] data, String block) {
        return new ExceptionBlockGuard(new ByteArrayInputStream(concat(data, block.getBytes(StandardCharsets.US_ASCII))), TAG, "q");
    }

    private static byte[] readAll(InputStream in, int chunk) throws IOException {
        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        readInto(in, chunk, out);
        return out.toByteArray();
    }

    private static void readInto(InputStream in, int chunk, ByteArrayOutputStream out) throws IOException {
        final byte[] buffer = new byte[chunk];
        int n;
        while ((n = in.read(buffer, 0, chunk)) >= 0) {
            out.write(buffer, 0, n);
        }
    }

    private static byte[] bytes(int count) {
        final byte[] data = new byte[count];
        for (int i = 0; i < count; i++) {
            data[i] = (byte) (i * 31 + 7);
        }
        return data;
    }

    private static byte[] concat(byte[] first, byte[] second) {
        final byte[] all = new byte[first.length + second.length];
        System.arraycopy(first, 0, all, 0, first.length);
        System.arraycopy(second, 0, all, first.length, second.length);
        return all;
    }
}
