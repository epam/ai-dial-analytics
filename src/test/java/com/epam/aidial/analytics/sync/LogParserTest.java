package com.epam.aidial.analytics.sync;

import com.epam.aidial.analytics.configuration.SyncProperties;
import io.airlift.compress.v3.zstd.ZstdJavaOutputStream;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.SequenceInputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.zip.GZIPOutputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LogParserTest {

    private final LogParser parser = new LogParser(JsonMapper.builder().build(), SyncProperties.DEFAULT_MAX_LINE_BYTES);

    @Test
    void parsesValidGzippedNdjsonRecords() throws Exception {
        byte[] gzip = gzip("""
                {"apiType":"DialOpenAI","project":{"id":"a"}}
                {"apiType":"DialOpenAI","project":{"id":"b"}}
                """);

        List<JsonNode> records = new ArrayList<>();
        long skipped = parser.parse(new ByteArrayInputStream(gzip), "test.log.gz", records::add);

        assertThat(skipped).isZero();
        assertThat(records).hasSize(2);
        assertThat(records.getFirst().path("project").path("id").asString("")).isEqualTo("a");
    }

    @Test
    void skipsMalformedLinesAndCountsThemWithoutFailing() throws Exception {
        byte[] gzip = gzip("""
                {"apiType":"DialOpenAI"}
                this is not json
                {"apiType":"DialOpenAI"}
                """);

        List<JsonNode> records = new ArrayList<>();
        long skipped = parser.parse(new ByteArrayInputStream(gzip), "test.log.gz", records::add);

        assertThat(skipped).isEqualTo(1);
        assertThat(records).hasSize(2);
    }

    @Test
    void reportsLineNumbersCountingBlankLinesAndCrlf() throws Exception {
        LogParser capped = new LogParser(JsonMapper.builder().build(), 1024);
        String oversized = "{\"apiType\":\"" + "a".repeat(5_000) + "\"}";
        byte[] gzip = gzip("{\"n\":1}\r\n\r\nnot json\r\n" + oversized + "\n{\"n\":5}\n");

        List<Long> recordLines = new ArrayList<>();
        List<String> skips = new ArrayList<>();
        long skipped = capped.parse(new ByteArrayInputStream(gzip), "test.log.gz", (line, node) -> recordLines.add(line),
                new LogParser.SkipListener() {
                    @Override
                    public void malformed(long line) {
                        skips.add("malformed@" + line);
                    }

                    @Override
                    public void oversized(long line) {
                        skips.add("oversized@" + line);
                    }
                });

        assertThat(skipped).isEqualTo(2);
        assertThat(recordLines).containsExactly(1L, 5L);
        assertThat(skips).containsExactly("malformed@3", "oversized@4");
    }

    @Test
    void ignoresBlankLines() throws Exception {
        byte[] gzip = gzip("{\"apiType\":\"DialOpenAI\"}\n\n\n");

        List<JsonNode> records = new ArrayList<>();
        long skipped = parser.parse(new ByteArrayInputStream(gzip), "test.log.gz", records::add);

        assertThat(skipped).isZero();
        assertThat(records).hasSize(1);
    }

    @Test
    void skipsLineLongerThanTheCapAndKeepsParsingTheRest() throws Exception {
        LogParser capped = new LogParser(JsonMapper.builder().build(), 1024);
        String oversized = "{\"apiType\":\"" + "a".repeat(200_000) + "\"}";
        byte[] gzip = gzip("{\"project\":{\"id\":\"a\"}}\n" + oversized + "\n{\"project\":{\"id\":\"b\"}}\n");

        List<JsonNode> records = new ArrayList<>();
        long skipped = capped.parse(new ByteArrayInputStream(gzip), "test.log.gz", records::add);

        assertThat(skipped).isEqualTo(1);
        assertThat(records).extracting(r -> r.path("project").path("id").asString("")).containsExactly("a", "b");
    }

    @Test
    void skipsOversizedLineWithNoTrailingNewline() throws Exception {
        LogParser capped = new LogParser(JsonMapper.builder().build(), 1024);
        // Valid JSON, so only the cap can reject it.
        byte[] gzip = gzip("{\"project\":{\"id\":\"a\"}}\n{\"project\":{\"id\":\"" + "x".repeat(300_000) + "\"}}");

        List<JsonNode> records = new ArrayList<>();
        long skipped = capped.parse(new ByteArrayInputStream(gzip), "test.log.gz", records::add);

        assertThat(skipped).isEqualTo(1);
        assertThat(records).hasSize(1);
    }

    @Test
    void acceptsLineSpanningReadChunksUpToTheCap() throws Exception {
        String value = "é".repeat(100_000);
        String line = "{\"apiType\":\"" + value + "\"}";
        LogParser capped = new LogParser(JsonMapper.builder().build(), line.getBytes(StandardCharsets.UTF_8).length);
        byte[] gzip = gzip(line + "\r\n{\"apiType\":\"b\"}");

        List<JsonNode> records = new ArrayList<>();
        long skipped = capped.parse(new ByteArrayInputStream(gzip), "test.log.gz", records::add);

        assertThat(skipped).isZero();
        assertThat(records).extracting(r -> r.path("apiType").asString("")).containsExactly(value, "b");
    }

    @Test
    void lineOneByteOverTheCapIsSkipped() throws Exception {
        String line = "{\"apiType\":\"" + "a".repeat(1000) + "\"}";
        LogParser capped = new LogParser(JsonMapper.builder().build(), line.length() - 1);

        List<JsonNode> records = new ArrayList<>();
        long skipped = capped.parse(new ByteArrayInputStream(gzip(line + "\r\n")), "test.log.gz", records::add);

        assertThat(skipped).isEqualTo(1);
        assertThat(records).isEmpty();
    }

    @Test
    void countsOversizedLinesSeparatelyFromMalformedOnes() throws Exception {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        LogParser capped = new LogParser(JsonMapper.builder().build(), 1024, registry);
        String oversized = "{\"apiType\":\"" + "a".repeat(5_000) + "\"}";
        byte[] gzip = gzip(oversized + "\nthis is not json\n" + oversized + "\n{\"apiType\":\"b\"}\n");

        List<JsonNode> records = new ArrayList<>();
        long skipped = capped.parse(new ByteArrayInputStream(gzip), "test.log.gz", records::add);

        assertThat(skipped).isEqualTo(3);
        assertThat(registry.counter(LogParser.OVERSIZED_LINES_METRIC).count()).isEqualTo(2.0);
        assertThat(records).hasSize(1);
    }

    @Test
    void parsesShortLinesAfterOneLineGrewTheBuffer() throws Exception {
        String big = "{\"apiType\":\"" + "a".repeat(3_000_000) + "\"}";
        LogParser capped = new LogParser(JsonMapper.builder().build(), big.length());
        byte[] gzip = gzip(big + "\n{\"apiType\":\"b\"}\n{\"apiType\":\"c\"}");

        List<JsonNode> records = new ArrayList<>();
        long skipped = capped.parse(new ByteArrayInputStream(gzip), "test.log.gz", records::add);

        assertThat(skipped).isZero();
        assertThat(records).extracting(r -> r.path("apiType").asString("").length()).containsExactly(3_000_000, 1, 1);
    }

    @Test
    void parsesZstdRecordsLikeTheSameContentInGzip() throws Exception {
        String content = """
                {"apiType":"DialOpenAI","project":{"id":"a"}}
                not json
                {"apiType":"DialOpenAI","project":{"id":"b"}}
                """;
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        LogParser counted = new LogParser(JsonMapper.builder().build(), SyncProperties.DEFAULT_MAX_LINE_BYTES, registry);

        List<JsonNode> fromZstd = new ArrayList<>();
        long zstdSkipped = counted.parse(new ByteArrayInputStream(zstd(content)), "test.log.zst", fromZstd::add);
        List<JsonNode> fromGzip = new ArrayList<>();
        long gzipSkipped = counted.parse(new ByteArrayInputStream(gzip(content)), "test.log.gz", fromGzip::add);

        assertThat(fromZstd).isEqualTo(fromGzip).hasSize(2);
        assertThat(zstdSkipped).isEqualTo(gzipSkipped).isEqualTo(1);
        assertThat(formatCount(registry, "zstd")).isEqualTo(1.0);
        assertThat(formatCount(registry, "gzip")).isEqualTo(1.0);
        assertThat(formatCount(registry, "unsupported")).isZero();
    }

    @Test
    void picksTheDecoderFromTheBytesNotTheName() throws Exception {
        List<JsonNode> records = new ArrayList<>();
        parser.parse(new ByteArrayInputStream(zstd("{\"n\":1}\n")), "test.log.gz", records::add);

        assertThat(records).hasSize(1);
    }

    @Test
    void readsConcatenatedZstdFramesAsOneStreamWithContinuingLineNumbers() throws Exception {
        byte[] blob = concat(zstd("{\"n\":1}\n{\"n\":2}\n"), zstd("{\"n\":3}\n"));

        List<Long> lines = new ArrayList<>();
        parser.parse(new ByteArrayInputStream(blob), "test.log.zst", (line, node) -> lines.add(line), LogParser.SkipListener.NONE);

        assertThat(lines).containsExactly(1L, 2L, 3L);
    }

    @Test
    void readsConcatenatedGzipMembersAsOneStream() throws Exception {
        byte[] blob = concat(gzip("{\"n\":1}\n"), gzip("{\"n\":2}\n"));

        List<JsonNode> records = new ArrayList<>();
        parser.parse(new ByteArrayInputStream(blob), "test.log.gz", records::add);

        assertThat(records).hasSize(2);
    }

    @Test
    void blobEndingBeforeItsFormatIsDecidedIsAnEarlyEndAndIsNotCounted() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        LogParser counted = new LogParser(JsonMapper.builder().build(), SyncProperties.DEFAULT_MAX_LINE_BYTES, registry);

        for (byte[] blob : List.of(new byte[0], new byte[] {0x1F}, new byte[] {0x28, (byte) 0xB5, 0x2F})) {
            assertThatThrownBy(() -> counted.parse(new ByteArrayInputStream(blob), "test.log", node -> { }))
                    .isExactlyInstanceOf(EOFException.class);
        }
        assertThat(registry.find(LogParser.BLOB_FORMAT_METRIC).counters())
                .allSatisfy(counter -> assertThat(counter.count()).isZero());
    }

    @Test
    void cutOffZstdStreamIsAnEarlyEnd() throws Exception {
        byte[] zstd = zstd(manyLines(2_000));

        for (int cut : new int[] {6, zstd.length / 2, zstd.length - 1}) {
            assertThatThrownBy(() -> parser.parse(new ByteArrayInputStream(Arrays.copyOf(zstd, cut)), "test.log.zst", node -> { }))
                    .isInstanceOf(EOFException.class);
        }
    }

    @Test
    void damagedZstdBlockIsCorrupt() throws Exception {
        byte[] zstd = zstd(manyLines(2_000));
        for (int i = zstd.length / 2; i < zstd.length / 2 + 8; i++) {
            zstd[i] ^= 0x5A;
        }

        assertThatThrownBy(() -> parser.parse(new ByteArrayInputStream(zstd), "test.log.zst", node -> { }))
                .isInstanceOf(CorruptZstdException.class);
    }

    @Test
    void badZstdChecksumIsCorrupt() throws Exception {
        byte[] zstd = zstd(manyLines(2_000));
        zstd[zstd.length - 1] ^= 0x5A;

        assertThatThrownBy(() -> parser.parse(new ByteArrayInputStream(zstd), "test.log.zst", node -> { }))
                .isInstanceOf(CorruptZstdException.class);
    }

    @Test
    void blobInNeitherFormatIsUnsupportedAndCounted() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        LogParser counted = new LogParser(JsonMapper.builder().build(), SyncProperties.DEFAULT_MAX_LINE_BYTES, registry);
        byte[] plain = "{\"n\":1}\n".getBytes(StandardCharsets.UTF_8);

        assertThatThrownBy(() -> counted.parse(new ByteArrayInputStream(plain), "test.log", node -> { }))
                .isInstanceOf(UnsupportedBlobFormatException.class)
                .hasMessageEndingWith("starts with 7B 22 6E 22");
        assertThat(formatCount(registry, "unsupported")).isEqualTo(1.0);
    }

    @Test
    void shortBlobAgreeingWithNeitherMagicIsUnsupportedNotAnEarlyEnd() {
        assertThatThrownBy(() -> parser.parse(new ByteArrayInputStream(new byte[] {0x1F, 0x00}), "test.log", node -> { }))
                .isInstanceOf(UnsupportedBlobFormatException.class)
                .hasMessageEndingWith("starts with 1F 00");
    }

    @Test
    void failedBlobReadInsideZstdStreamIsNeitherCorruptNorAnEarlyEnd() throws Exception {
        byte[] zstd = zstd(manyLines(2_000));
        InputStream failing = new SequenceInputStream(new ByteArrayInputStream(Arrays.copyOf(zstd, zstd.length / 2)), new InputStream() {
            @Override
            public int read() throws IOException {
                throw new IOException("connection reset");
            }
        });

        assertThatThrownBy(() -> parser.parse(failing, "test.log.zst", node -> { }))
                .isExactlyInstanceOf(IOException.class)
                .hasMessage("connection reset");
    }

    @Test
    void skipsOversizedZstdLineAndKeepsParsing() throws Exception {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        LogParser capped = new LogParser(JsonMapper.builder().build(), 1024, registry);
        byte[] zstd = zstd("{\"n\":1}\n{\"a\":\"" + "x".repeat(5_000) + "\"}\n{\"n\":3}\n");

        List<JsonNode> records = new ArrayList<>();
        long skipped = capped.parse(new ByteArrayInputStream(zstd), "test.log.zst", records::add);

        assertThat(skipped).isEqualTo(1);
        assertThat(records).hasSize(2);
        assertThat(registry.counter(LogParser.OVERSIZED_LINES_METRIC).count()).isEqualTo(1.0);
    }

    @Test
    void largeDeclaredWindowDoesNotPreventDecodingSmallFrame() throws Exception {
        // One frame declaring a 1 GiB window (window log 30) and holding a single raw block of one line. The decoder
        // sizes its window by the output it produces, not by the declaration.
        byte[] content = "{\"n\":1}\n".getBytes(StandardCharsets.UTF_8);
        int blockHeader = 1 | content.length << 3;
        byte[] header = {0x28, (byte) 0xB5, 0x2F, (byte) 0xFD, 0x00, (byte) ((30 - 10) << 3),
            (byte) blockHeader, (byte) (blockHeader >>> 8), (byte) (blockHeader >>> 16)};
        byte[] frame = concat(header, content);

        List<JsonNode> records = new ArrayList<>();
        parser.parse(new ByteArrayInputStream(frame), "test.log.zst", records::add);

        assertThat(records).hasSize(1);
    }

    private static double formatCount(SimpleMeterRegistry registry, String format) {
        return registry.counter(LogParser.BLOB_FORMAT_METRIC, "format", format).count();
    }

    private static String manyLines(int count) {
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < count; i++) {
            text.append("{\"n\":").append(i).append(",\"t\":\"line ").append(i % 37).append("\"}\n");
        }
        return text.toString();
    }

    private static byte[] concat(byte[] first, byte[] second) {
        byte[] both = Arrays.copyOf(first, first.length + second.length);
        System.arraycopy(second, 0, both, first.length, second.length);
        return both;
    }

    private static byte[] zstd(String content) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ZstdJavaOutputStream zstd = new ZstdJavaOutputStream(out)) {
            zstd.write(content.getBytes(StandardCharsets.UTF_8));
        }
        return out.toByteArray();
    }

    private static byte[] gzip(String content) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (GZIPOutputStream gzip = new GZIPOutputStream(out)) {
            gzip.write(content.getBytes(StandardCharsets.UTF_8));
        }
        return out.toByteArray();
    }
}
