/*
 * Copyright (c) 2024 Hal Hildebrand. All rights reserved.
 */

package com.hellblazer.luciferase.esvo.dag.metrics;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Test-first implementation of FileMetricsExporter - CSV/JSON export functionality.
 *
 * @author hal.hildebrand
 */
class MetricsExporterTest {

    @TempDir
    Path tempDir;

    @Test
    void testCSVExportCompressionMetrics() throws Exception {
        var outputFile = tempDir.resolve("compression_metrics.csv");
        var exporter = new FileMetricsExporter(outputFile, FileMetricsExporter.Format.CSV);

        var metrics = new CompressionMetrics(100, 500, 10, 50, Duration.ofMillis(123), 0L);
        exporter.exportCompression(metrics);
        exporter.close();

        assertTrue(Files.exists(outputFile));
        var lines = Files.readAllLines(outputFile);

        // CSV header + 1 data line
        assertEquals(2, lines.size());
        assertTrue(lines.get(0).contains("timestamp"));
        assertTrue(lines.get(0).contains("sourceNodeCount"));
        assertTrue(lines.get(0).contains("compressedNodeCount"));

        var dataLine = lines.get(1);
        var columns = dataLine.split(",");
        assertEquals("500", columns[1]); // sourceNodeCount
        assertEquals("100", columns[2]); // compressedNodeCount
    }

    @Test
    void testCSVExportCacheMetrics() throws Exception {
        var outputFile = tempDir.resolve("cache_metrics.csv");
        var exporter = new FileMetricsExporter(outputFile, FileMetricsExporter.Format.CSV);

        var collector = new CacheMetricsCollector();
        collector.recordHit();
        collector.recordHit();
        collector.recordMiss();

        exporter.exportCache(collector.getMetrics());
        exporter.close();

        assertTrue(Files.exists(outputFile));
        var lines = Files.readAllLines(outputFile);

        assertEquals(2, lines.size());
        assertTrue(lines.get(0).contains("hitCount"));
        assertTrue(lines.get(0).contains("missCount"));

        var dataLine = lines.get(1);
        assertTrue(dataLine.contains("2")); // hitCount
        assertTrue(dataLine.contains("1")); // missCount
    }

    @Test
    void testJSONExportCompressionMetrics() throws Exception {
        var outputFile = tempDir.resolve("compression_metrics.json");
        var exporter = new FileMetricsExporter(outputFile, FileMetricsExporter.Format.JSON);

        var metrics = new CompressionMetrics(100, 500, 10, 50, Duration.ofMillis(123), 0L);
        exporter.exportCompression(metrics);
        exporter.close();

        assertTrue(Files.exists(outputFile));
        var content = Files.readString(outputFile);

        assertTrue(content.contains("\"sourceNodeCount\": 500"));
        assertTrue(content.contains("\"compressedNodeCount\": 100"));
        assertTrue(content.contains("\"compressionRatio\":"));
    }

    @Test
    void testJSONExportCacheMetrics() throws Exception {
        var outputFile = tempDir.resolve("cache_metrics.json");
        var exporter = new FileMetricsExporter(outputFile, FileMetricsExporter.Format.JSON);

        var collector = new CacheMetricsCollector();
        collector.recordHit();
        collector.recordMiss();

        exporter.exportCache(collector.getMetrics());
        exporter.close();

        assertTrue(Files.exists(outputFile));
        var content = Files.readString(outputFile);

        assertTrue(content.contains("\"hitCount\": 1"));
        assertTrue(content.contains("\"missCount\": 1"));
        assertTrue(content.contains("\"hitRate\":"));
    }

    @Test
    void testAppendModeCSV() throws Exception {
        var outputFile = tempDir.resolve("append_test.csv");
        var exporter = new FileMetricsExporter(outputFile, FileMetricsExporter.Format.CSV);

        var metrics1 = new CompressionMetrics(100, 500, 10, 50, Duration.ofMillis(123), 0L);
        var metrics2 = new CompressionMetrics(200, 600, 20, 60, Duration.ofMillis(456), 0L);

        exporter.exportCompression(metrics1);
        exporter.exportCompression(metrics2);
        exporter.close();

        var lines = Files.readAllLines(outputFile);
        assertEquals(3, lines.size()); // Header + 2 data lines
        assertTrue(lines.get(1).contains("100"));
        assertTrue(lines.get(2).contains("200"));
    }

    @Test
    void testAppendModeJSON() throws Exception {
        var outputFile = tempDir.resolve("append_test.json");
        var exporter = new FileMetricsExporter(outputFile, FileMetricsExporter.Format.JSON);

        var metrics1 = new CompressionMetrics(100, 500, 10, 50, Duration.ofMillis(123), 0L);
        var metrics2 = new CompressionMetrics(200, 600, 20, 60, Duration.ofMillis(456), 0L);

        exporter.exportCompression(metrics1);
        exporter.exportCompression(metrics2);
        exporter.close();

        var content = Files.readString(outputFile);
        assertTrue(content.contains("\"sourceNodeCount\": 500"));
        assertTrue(content.contains("\"sourceNodeCount\": 600"));
    }

    @Test
    void testParentDirectoryCreation() throws Exception {
        var nestedPath = tempDir.resolve("deeply/nested/path/metrics.csv");
        var exporter = new FileMetricsExporter(nestedPath, FileMetricsExporter.Format.CSV);

        var metrics = new CompressionMetrics(100, 500, 10, 50, Duration.ofMillis(123), 0L);
        exporter.exportCompression(metrics);
        exporter.close();

        assertTrue(Files.exists(nestedPath));
        assertTrue(Files.isDirectory(nestedPath.getParent()));
    }

    @Test
    void testCloseIdempotence() throws Exception {
        var outputFile = tempDir.resolve("close_test.csv");
        var exporter = new FileMetricsExporter(outputFile, FileMetricsExporter.Format.CSV);

        exporter.close();
        exporter.close(); // Should not throw
        exporter.close(); // Should not throw
    }

    @Test
    void testExportAfterCloseThrows() throws Exception {
        var outputFile = tempDir.resolve("closed_export.csv");
        var exporter = new FileMetricsExporter(outputFile, FileMetricsExporter.Format.CSV);
        exporter.close();

        var metrics = new CompressionMetrics(100, 500, 10, 50, Duration.ofMillis(123), 0L);
        assertThrows(IllegalStateException.class, () -> {
            exporter.exportCompression(metrics);
        });
    }

    @Test
    void testConcurrentExportsCSV() throws Exception {
        var outputFile = tempDir.resolve("concurrent.csv");
        var exporter = new FileMetricsExporter(outputFile, FileMetricsExporter.Format.CSV);
        var executor = Executors.newFixedThreadPool(10);
        var latch = new CountDownLatch(50);

        for (int i = 0; i < 50; i++) {
            final int index = i;
            executor.submit(() -> {
                try {
                    var metrics = new CompressionMetrics(index, index * 5, 1, 1,
                                                          Duration.ofMillis(index), 0L);
                    exporter.exportCompression(metrics);
                } catch (Exception e) {
                    fail("Export failed: " + e.getMessage());
                } finally {
                    latch.countDown();
                }
            });
        }

        assertTrue(latch.await(10, TimeUnit.SECONDS));
        executor.shutdown();
        assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS));
        exporter.close();

        var lines = Files.readAllLines(outputFile);
        assertEquals(51, lines.size()); // Header + 50 data lines
    }

    @Test
    void testGracefulErrorHandling() throws Exception {
        // a directory where the file should be: the write fails
        var target = tempDir.resolve("blocked.csv");
        Files.createDirectory(target);
        var exporter = new FileMetricsExporter(target, FileMetricsExporter.Format.CSV);
        var metrics = new CompressionMetrics(100, 500, 10, 50, Duration.ofMillis(123), 0L);

        // Should log warning but not throw
        assertDoesNotThrow(() -> exporter.exportCompression(metrics));

        // the failure does not stick: with the path free, the next export writes the header and its line
        Files.delete(target);
        exporter.exportCompression(metrics);
        exporter.close();

        var lines = Files.readAllLines(target);
        assertEquals(2, lines.size());
        assertTrue(lines.get(0).startsWith("timestamp,sourceNodeCount"), lines.get(0));
        var columns = lines.get(1).split(",");
        assertEquals("500", columns[1]); // sourceNodeCount
        assertEquals("100", columns[2]); // compressedNodeCount
    }

    @Test
    void testNullMetricsHandling() throws Exception {
        var outputFile = tempDir.resolve("null_test.csv");
        var exporter = new FileMetricsExporter(outputFile, FileMetricsExporter.Format.CSV);

        assertThrows(NullPointerException.class, () -> {
            exporter.exportCompression(null);
        });

        assertThrows(NullPointerException.class, () -> {
            exporter.exportCache(null);
        });
    }

    @Test
    void testCSVHeaderOnlyWrittenOnce() throws Exception {
        var outputFile = tempDir.resolve("header_test.csv");
        var exporter = new FileMetricsExporter(outputFile, FileMetricsExporter.Format.CSV);

        for (int i = 0; i < 5; i++) {
            var metrics = new CompressionMetrics(i, i * 5, 1, 1, Duration.ofMillis(i), 0L);
            exporter.exportCompression(metrics);
        }
        exporter.close();

        var lines = Files.readAllLines(outputFile);
        var headerCount = lines.stream().filter(line -> line.contains("timestamp")).count();
        assertEquals(1, headerCount); // Header written only once
    }

    @Test
    void testJSONArrayFormatting() throws Exception {
        var outputFile = tempDir.resolve("json_array.json");
        var exporter = new FileMetricsExporter(outputFile, FileMetricsExporter.Format.JSON);

        var metrics1 = new CompressionMetrics(100, 500, 10, 50, Duration.ofMillis(123), 0L);
        var metrics2 = new CompressionMetrics(200, 600, 20, 60, Duration.ofMillis(456), 0L);

        exporter.exportCompression(metrics1);
        exporter.exportCompression(metrics2);
        exporter.close();

        var content = Files.readString(outputFile);
        assertTrue(content.startsWith("[")); // JSON array
        assertTrue(content.endsWith("]"));
        assertTrue(content.contains(",")); // Comma between entries
    }

    @Test
    void testMixedMetricsExport() throws Exception {
        var outputFile = tempDir.resolve("mixed_metrics.csv");
        var exporter = new FileMetricsExporter(outputFile, FileMetricsExporter.Format.CSV);

        var compressionMetrics = new CompressionMetrics(100, 500, 10, 50, Duration.ofMillis(123), 0L);
        var collector = new CacheMetricsCollector();
        collector.recordHit();
        collector.recordMiss();

        exporter.exportCompression(compressionMetrics);
        exporter.exportCache(collector.getMetrics());
        exporter.close();

        assertTrue(Files.exists(outputFile));
        var lines = Files.readAllLines(outputFile);
        assertTrue(lines.size() >= 2); // At least some data
    }

    @Test
    void testFileOverwrite() throws Exception {
        var outputFile = tempDir.resolve("overwrite_test.csv");

        // First export
        var exporter1 = new FileMetricsExporter(outputFile, FileMetricsExporter.Format.CSV);
        var metrics1 = new CompressionMetrics(100, 500, 10, 50, Duration.ofMillis(123), 0L);
        exporter1.exportCompression(metrics1);
        exporter1.close();

        // Second export (should overwrite)
        var exporter2 = new FileMetricsExporter(outputFile, FileMetricsExporter.Format.CSV);
        var metrics2 = new CompressionMetrics(200, 600, 20, 60, Duration.ofMillis(456), 0L);
        exporter2.exportCompression(metrics2);
        exporter2.close();

        var lines = Files.readAllLines(outputFile);
        assertEquals(2, lines.size()); // Header + 1 data line (overwritten)
        assertTrue(lines.get(1).contains("200")); // New data
        assertFalse(lines.get(1).contains("100")); // Old data gone
    }
    /** CSV and JSON numbers have a decimal point whatever the default locale is. */
    @Test
    void testExportsUseADecimalPointUnderACommaLocale() throws Exception {
        var compression = new CompressionMetrics(100, 500, 10, 50, Duration.ofMillis(123), 0L);
        var collector = new CacheMetricsCollector();
        collector.recordHit();
        collector.recordHit();
        collector.recordMiss();

        var written = new java.util.HashMap<String, String>();
        var previous = java.util.Locale.getDefault();
        try {
            java.util.Locale.setDefault(java.util.Locale.GERMANY);
            for (var format : FileMetricsExporter.Format.values()) {
                var compressionFile = tempDir.resolve("compression." + format);
                var exporter = new FileMetricsExporter(compressionFile, format);
                exporter.exportCompression(compression);
                exporter.close();
                written.put("compression " + format, Files.readString(compressionFile));

                var cacheFile = tempDir.resolve("cache." + format);
                exporter = new FileMetricsExporter(cacheFile, format);
                exporter.exportCache(collector.getMetrics());
                exporter.close();
                written.put("cache " + format, Files.readString(cacheFile));
            }
        } finally {
            java.util.Locale.setDefault(previous);
        }

        assertEquals("0,500,100,10,50,5.00,80.00,3200,123", written.get("compression CSV").split("\n")[1]);
        assertEquals("2,1,0,0.6667", written.get("cache CSV").split("\n")[1]);
        var json = written.get("compression JSON");
        assertTrue(json.contains("\"compressionRatio\": 5.00,"), json);
        assertTrue(json.contains("\"compressionPercent\": 80.00,"), json);
        assertTrue(written.get("cache JSON").contains("\"hitRate\": 0.6667"), written.get("cache JSON"));
    }
}
