package com.jujin.freeway.http.body;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.Test;

import com.jujin.freeway.http.body.MultipartForm;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MultipartFormTest {
    @Test
    void parsesFieldsAndFiles() throws Exception {
        String boundary = "----FreewayBoundary";
        byte[] body = (
            "--" + boundary + "\r\n"
                + "Content-Disposition: form-data; name=\"title\"\r\n"
                + "\r\n"
                + "avatar\r\n"
                + "--" + boundary + "\r\n"
                + "Content-Disposition: form-data; name=\"file\"; filename=\"hello.txt\"\r\n"
                + "Content-Type: text/plain; charset=utf-8\r\n"
                + "\r\n"
                + "hello world\r\n"
                + "--" + boundary + "--\r\n"
        ).getBytes(StandardCharsets.ISO_8859_1);

        MultipartForm form = MultipartForm.parse("multipart/form-data; boundary=" + boundary, body);

        assertEquals("avatar", form.value("title").orElse(null));
        assertEquals(1, form.parts("file").size());
        MultipartForm.Part file = form.file("file").orElseThrow();
        assertTrue(file.isFile());
        assertEquals("hello.txt", file.filename());
        assertEquals("hello world", file.text());
        assertEquals(11, file.size());
    }

    @Test
    void parsesFilenameWithSemicolonInQuotedString() throws Exception {
        String boundary = "boundary123";
        byte[] body = (
                "--" + boundary + "\r\n"
                + "Content-Disposition: form-data; name=\"file\"; filename=\"a;b.txt\"\r\n"
                + "Content-Type: text/plain\r\n"
                + "\r\n"
                + "data\r\n"
                + "--" + boundary + "--\r\n"
        ).getBytes(StandardCharsets.ISO_8859_1);

        MultipartForm form = MultipartForm.parse(
                "multipart/form-data; boundary=" + boundary, body);
        MultipartForm.Part file = form.file("file").orElseThrow();

        assertEquals("a;b.txt", file.filename(),
                "semicolons inside quoted strings must not split tokens");
    }

    @Test
    void rejectsTruncatedFormWithoutClosingBoundary() {
        String boundary = "b";
        byte[] truncated = (
                "--" + boundary + "\r\n"
                + "Content-Disposition: form-data; name=\"a\"\r\n"
                + "\r\n"
                + "value\r\n"
                + "--" + boundary + "\r\n"
        ).getBytes(StandardCharsets.ISO_8859_1);
        byte[] markerOnly = ("--" + boundary + "\r\n")
            .getBytes(StandardCharsets.ISO_8859_1);

        assertThrows(IOException.class, () -> MultipartForm.parse(
            "multipart/form-data; boundary=" + boundary, truncated));
        assertThrows(IOException.class, () -> MultipartForm.parse(
            "multipart/form-data; boundary=" + boundary, markerOnly));
    }

    @Test
    void parsesEscapedQuoteBeforeAnotherDispositionParameter() throws Exception {
        String boundary = "boundary123";
        byte[] body = (
                "--" + boundary + "\r\n"
                + "Content-Disposition: form-data; name=\"file\"; filename=\"a\\\"b.txt\"; extra=\"x\"\r\n"
                + "Content-Type: text/plain\r\n"
                + "\r\n"
                + "data\r\n"
                + "--" + boundary + "--\r\n"
        ).getBytes(StandardCharsets.ISO_8859_1);

        MultipartForm form = MultipartForm.parse(
            "multipart/form-data; boundary=" + boundary, body);
        MultipartForm.Part file = form.file("file").orElseThrow();

        assertEquals("a\"b.txt", file.filename(),
            "an escaped quote inside a quoted value must not end that value");
    }
}
