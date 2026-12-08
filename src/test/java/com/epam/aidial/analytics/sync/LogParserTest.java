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
import java.util.stream.IntStream;
import java.util.stream.LongStream;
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
    void readsOneStreamedFrameOfManyBlocksPastTheWindowSize() throws Exception {
        // Over 8 MiB of content in one streamed frame: the frame guard follows every block header and the checksum.
        int count = 300_000;
        List<JsonNode> records = new ArrayList<>();
        parser.parse(new ByteArrayInputStream(zstd(manyLines(count))), "test.log.zst", records::add);

        assertThat(records).hasSize(count);
        assertThat(records.getLast().path("n").asInt()).isEqualTo(count - 1);
    }

    @Test
    void frameDeclaringExactly8MibWindowIsRead() throws Exception {
        List<JsonNode> records = new ArrayList<>();
        parser.parse(new ByteArrayInputStream(rawBlockFrame(windowDescriptor(23, 0))), "test.log.zst", records::add);

        assertThat(records).hasSize(1);
    }

    @Test
    void frameDeclaringWindowOver8MibIsUnsupportedEvenWithRawBlocksOnly() {
        // The decoder checks its window limit only for a compressed block; the frame header is refused before any.
        for (byte descriptor : new byte[] {windowDescriptor(23, 1), windowDescriptor(30, 0), windowDescriptor(31, 0), windowDescriptor(41, 7)}) {
            assertThatThrownBy(() -> parser.parse(new ByteArrayInputStream(rawBlockFrame(descriptor)), "test.log.zst", node -> { }))
                    .isExactlyInstanceOf(UnsupportedBlobFormatException.class)
                    .hasMessageContaining("over the 8 MiB the decoder supports");
        }
    }

    @Test
    void singleSegmentFrameOver8MibIsUnsupportedAndCountedAsSuch() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        LogParser counted = new LogParser(JsonMapper.builder().build(), SyncProperties.DEFAULT_MAX_LINE_BYTES, registry);
        // Single_Segment flag, a 4-byte Frame_Content_Size of 8 MiB + 1 and no Window_Descriptor. The header alone decides.
        int contentSize = (8 << 20) + 1;
        byte[] header = {0x28, (byte) 0xB5, 0x2F, (byte) 0xFD, (byte) 0b1010_0000,
            (byte) contentSize, (byte) (contentSize >>> 8), (byte) (contentSize >>> 16), (byte) (contentSize >>> 24)};

        assertThatThrownBy(() -> counted.parse(new ByteArrayInputStream(header), "test.log.zst", node -> { }))
                .isExactlyInstanceOf(UnsupportedBlobFormatException.class)
                .hasMessageStartingWith("single-segment zstd frame holds 8388609 bytes");
        assertThat(formatCount(registry, "unsupported")).isEqualTo(1.0);
        assertThat(formatCount(registry, "zstd")).isZero();
    }

    @Test
    void blockLargerThanTheFormatAllowsIsCorruptNotAnEarlyEnd() {
        // A raw block claiming 128 KiB + 1, followed by far fewer bytes: an invalid block, not a cut-off read.
        byte[] frame = {0x28, (byte) 0xB5, 0x2F, (byte) 0xFD, 0x00, windowDescriptor(20, 0)};
        int blockHeader = 1 | ((128 << 10) + 1) << 3;
        byte[] blob = concat(concat(frame, new byte[] {(byte) blockHeader, (byte) (blockHeader >>> 8), (byte) (blockHeader >>> 16)}),
                "{\"n\":1}\n".getBytes(StandardCharsets.UTF_8));

        assertThatThrownBy(() -> parser.parse(new ByteArrayInputStream(blob), "test.log.zst", node -> { }))
                .isExactlyInstanceOf(CorruptZstdException.class)
                .hasMessageContaining("block size 131073");
    }

    @Test
    void blobCutInsideItsNextFrameMagicIsAnEarlyEnd() throws Exception {
        byte[] first = zstd("{\"n\":1}\n");
        for (int cut = 1; cut <= 3; cut++) {
            byte[] blob = concat(first, Arrays.copyOf(zstd("{\"n\":2}\n"), cut));
            assertThatThrownBy(() -> parser.parse(new ByteArrayInputStream(blob), "test.log.zst", node -> { }))
                    .isExactlyInstanceOf(EOFException.class);
        }
    }

    @Test
    void failureToCloseAnUndecodableBlobKeepsTheFormatVerdict() {
        InputStream plain = new ByteArrayInputStream("{\"n\":1}\n".getBytes(StandardCharsets.UTF_8)) {
            @Override
            public void close() throws IOException {
                throw new IOException("connection reset");
            }
        };

        assertThatThrownBy(() -> parser.parse(plain, "test.log", node -> { }))
                .isExactlyInstanceOf(UnsupportedBlobFormatException.class)
                .satisfies(ex -> assertThat(ex.getSuppressed()).singleElement().extracting(Throwable::getMessage).isEqualTo("connection reset"));
    }

    /**
     * {@code fixtures/zstd/reference-multiframe.ndjson.zst}, written by the reference {@code zstd} CLI rather than the
     * decoder's own library: a streamed frame (window descriptor, checksum) of lines 0-199, an empty frame, and a
     * single-segment level-19 frame without checksum of lines 200-299.
     */
    @Test
    void readsFramesWrittenByTheReferenceEncoder() throws Exception {
        List<Long> lines = new ArrayList<>();
        List<JsonNode> records = new ArrayList<>();
        long skipped = parser.parse(fixture("reference-multiframe.ndjson.zst"), "reference-multiframe.ndjson.zst", (line, node) -> {
            lines.add(line);
            records.add(node);
        }, LogParser.SkipListener.NONE);

        assertThat(skipped).isZero();
        assertThat(records).extracting(node -> node.path("n").asInt()).containsExactlyElementsOf(IntStream.range(0, 300).boxed().toList());
        assertThat(records.get(299).path("project").path("id").asString()).isEqualTo("p4");
        assertThat(lines).containsExactlyElementsOf(LongStream.rangeClosed(1, 300).boxed().toList());
    }

    /**
     * {@code fixtures/zstd/reference-window-16m.ndjson.zst}: the reference CLI streaming with {@code --long=24}, so the
     * frame declares a 16 MiB window. The pure-Java decoder supports windows up to 8 MiB, the size the zstd format
     * recommends every decoder support. The stream is valid, so the blob is unsupported, not corrupt, and it counts
     * as unsupported rather than zstd. Levels 1-19 without {@code --long} stay within 8 MiB.
     */
    @Test
    void zstdFrameDeclaringWindowOver8MibIsUnsupportedNotCorrupt() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        LogParser counted = new LogParser(JsonMapper.builder().build(), SyncProperties.DEFAULT_MAX_LINE_BYTES, registry);

        assertThatThrownBy(() -> counted.parse(fixture("reference-window-16m.ndjson.zst"), "reference-window-16m.ndjson.zst", node -> { }))
                .isExactlyInstanceOf(UnsupportedBlobFormatException.class)
                .hasMessage("zstd frame declares a 16777216-byte window, over the 8 MiB the decoder supports");
        assertThat(formatCount(registry, "unsupported")).isEqualTo(1.0);
        assertThat(formatCount(registry, "zstd")).isZero();
    }

    private InputStream fixture(String name) {
        return getClass().getResourceAsStream("/fixtures/zstd/" + name);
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

    /** A Window_Descriptor for a window of {@code (1 << windowLog) * (1 + mantissa / 8)} bytes. */
    private static byte windowDescriptor(int windowLog, int mantissa) {
        return (byte) ((windowLog - 10) << 3 | mantissa);
    }

    /** One frame with the given Window_Descriptor, no checksum, and a single raw block holding one line. */
    private static byte[] rawBlockFrame(byte windowDescriptor) {
        byte[] content = "{\"n\":1}\n".getBytes(StandardCharsets.UTF_8);
        int blockHeader = 1 | content.length << 3;
        byte[] header = {0x28, (byte) 0xB5, 0x2F, (byte) 0xFD, 0x00, windowDescriptor,
            (byte) blockHeader, (byte) (blockHeader >>> 8), (byte) (blockHeader >>> 16)};
        return concat(header, content);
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
