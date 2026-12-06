package ru.sttplatform.analytics.web;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.sttplatform.analytics.export.ItOneTestBank;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.net.URLEncoder;
import java.util.zip.ZipFile;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ExcelReportServiceTest {
    @Test
    void local_export_persists_it_one_workbook_and_keeps_the_existing_download_url(@TempDir Path directory)
            throws Exception {
        var properties = mock(InterviewProperties.class);
        when(properties.reportsDir()).thenReturn(directory.toString());
        when(properties.reportDownload()).thenReturn(true);
        var service = new ExcelReportService(properties);

        var result = service.export(ItOneTestBank.details(1.0));

        assertTrue(Files.isRegularFile(Path.of(result.path())));
        assertEquals("/api/reports/" + URLEncoder.encode(result.fileName(), StandardCharsets.UTF_8).replace("+", "%20"),
                result.downloadUrl());
        assertEquals(Path.of(result.path()), service.find(result.fileName()));
        try (ZipFile workbook = new ZipFile(result.path())) {
            assertNotNull(workbook.getEntry("xl/worksheets/sheet1.xml"));
            assertNotNull(workbook.getEntry("xl/worksheets/sheet2.xml"));
            try (var input = workbook.getInputStream(workbook.getEntry("xl/worksheets/sheet2.xml"))) {
                String questions = new String(input.readAllBytes(), StandardCharsets.UTF_8);
                assertTrue(questions.contains("Тема: Java Core"));
                assertTrue(questions.contains("FRIDA по финальной транскрипции"));
            }
        }
    }
}
