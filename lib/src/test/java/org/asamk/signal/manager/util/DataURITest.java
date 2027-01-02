package org.asamk.signal.manager.util;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class DataURITest {

    @Test
    void parsesDefaultMediaTypeAndPercentEncodedData() {
        final var uri = DataURI.of("data:,Hello%2C%20World%21");

        assertEquals(MimeUtils.PLAIN_TEXT, uri.mediaType());
        assertEquals(Map.of(), uri.parameter());
        assertEquals("Hello, World!", new String(uri.data(), StandardCharsets.UTF_8));
    }

    @Test
    void parsesMultipleParameters() {
        final var uri = DataURI.of("data:text/plain;charset=utf-8;filename=hello.txt,abc");

        assertEquals("text/plain", uri.mediaType());
        assertEquals(Map.of("charset", "utf-8", "filename", "hello.txt"), uri.parameter());
        assertEquals("abc", new String(uri.data(), StandardCharsets.UTF_8));
    }

    @Test
    void parsesMultipleParametersWithBase64AndUppercaseScheme() {
        final var uri = DataURI.of("DATA:image/png;charset=utf-8;filename=pic.png;role=thumb;BASE64,SGVsbG8=");

        assertEquals("image/png", uri.mediaType());
        assertEquals(Map.of("charset", "utf-8", "filename", "pic.png", "role", "thumb"), uri.parameter());
        assertEquals("Hello", new String(uri.data(), StandardCharsets.UTF_8));
    }

    @Test
    void parsesParametersWithoutMediaTypeEvenWhenValueContainsSlashOrEquals() {
        final var uri = DataURI.of("data:;charset=utf-8;filename=dir/a=b.txt,ok");

        assertEquals(MimeUtils.PLAIN_TEXT, uri.mediaType());
        assertEquals(Map.of("charset", "utf-8", "filename", "dir/a=b.txt"), uri.parameter());
        assertEquals("ok", new String(uri.data(), StandardCharsets.UTF_8));
    }

    @Test
    void exposesFilenameWhenMultipleParametersArePresent() {
        final var pair = Utils.createStreamDetailsFromDataURI(
                "data:text/plain;charset=utf-8;filename=report.txt;base64,SGVsbG8=");

        assertEquals("text/plain", pair.first().getContentType());
        assertEquals(5, pair.first().getLength());
        assertEquals(Optional.of("report.txt"), pair.second());
    }

    @Test
    void acceptsEmptyPayload() {
        final var defaultEmpty = DataURI.of("data:,");
        assertEquals(MimeUtils.PLAIN_TEXT, defaultEmpty.mediaType());
        assertEquals(Map.of(), defaultEmpty.parameter());
        assertArrayEquals(new byte[0], defaultEmpty.data());

        final var base64Empty = DataURI.of("data:application/octet-stream;filename=empty.bin;base64,");
        assertEquals("application/octet-stream", base64Empty.mediaType());
        assertEquals(Map.of("filename", "empty.bin"), base64Empty.parameter());
        assertArrayEquals(new byte[0], base64Empty.data());
    }

    @Test
    void acceptsMultilineTextAndBase64Payloads() {
        final var multilineText = DataURI.of("data:text/plain,line1\nline2\r\nline3\n");
        assertEquals("text/plain", multilineText.mediaType());
        assertEquals("line1\nline2\r\nline3\n", new String(multilineText.data(), StandardCharsets.UTF_8));

        final var multilineBase64Lf = DataURI.of("data:text/plain;base64,SGVs\nbG8=");
        assertEquals("Hello", new String(multilineBase64Lf.data(), StandardCharsets.UTF_8));

        final var multilineBase64CrLf = DataURI.of("data:text/plain;base64,SGVs\r\nbG8=");
        assertEquals("Hello", new String(multilineBase64CrLf.data(), StandardCharsets.UTF_8));
    }

    @Test
    void preservesLiteralPlusInPayloadAndParameterValues() {
        final var uri = DataURI.of("data:text/plain;filename=c++%20notes%2B1.txt,1+1=2%20and%20a%2Bb");

        assertEquals("text/plain", uri.mediaType());
        assertEquals(Map.of("filename", "c++ notes+1.txt"), uri.parameter());
        assertEquals("1+1=2 and a+b", new String(uri.data(), StandardCharsets.UTF_8));
    }

    @Test
    void decodesRawPercentEncodedBytesAndPercentEncodedBase64() {
        final var rawBytes = DataURI.of("data:application/octet-stream,%80%FF%00%01");
        assertArrayEquals(new byte[]{(byte) 0x80, (byte) 0xFF, 0x00, 0x01}, rawBytes.data());

        final var utf8 = DataURI.of("data:text/plain,%E4%BD%A0%E5%A5%BD");
        assertEquals("你好", new String(utf8.data(), StandardCharsets.UTF_8));

        final var encodedBase64 = DataURI.of("data:text/plain;base64,SGVs%0AbG8%3D");
        assertEquals("Hello", new String(encodedBase64.data(), StandardCharsets.UTF_8));
    }

    @Test
    void rejectsNullInput() {
        assertThrows(IllegalArgumentException.class, () -> DataURI.of(null));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "",
            "not-a-data-uri",
            "data:text/plain",
            "data:invalid,abc",
            "data:a/b/c,abc",
            "data:text/plain;flag,abc",
            "data:text/plain;=value,abc",
            "data:text/plain;base64;filename=a.txt,SGVsbG8=",
            "data:text/plain;base64,SGVsbG8=!",
            "data:text/plain;base64,SGVs\nbG8=!",
            "data:text/plain,%2",
            "data:text/plain,%ZZ",
            "data:text/plain;filename=%ZZ,abc",
            "data:text/plain\n,abc",
    })
    void rejectsInvalidDataUris(final String invalidUri) {
        assertThrows(IllegalArgumentException.class, () -> DataURI.of(invalidUri));
    }
}
