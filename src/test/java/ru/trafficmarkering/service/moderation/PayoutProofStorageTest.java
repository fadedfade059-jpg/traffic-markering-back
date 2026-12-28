package ru.trafficmarkering.service.moderation;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import ru.trafficmarkering.service.studio.StudioStorage;
import ru.trafficmarkering.service.studio.telegram.TelegramClient;

import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.HexFormat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class PayoutProofStorageTest {

    private static final long LIMIT = 8L * 1024 * 1024;
    private final ObjectMapper json = new ObjectMapper();
    private final ModerationTelegram telegram = mock(ModerationTelegram.class);
    private final TelegramClient client = mock(TelegramClient.class);
    private final StudioStorage storage = mock(StudioStorage.class);
    private final PayoutProofStorage proofs = new PayoutProofStorage(telegram, storage);

    PayoutProofStorageTest() {
        when(telegram.client()).thenReturn(client);
    }

    @Test
    void selectsLargestPhotoFromTelegramSizes() throws Exception {
        JsonNode message = json.readTree("""
                {"photo":[{"file_id":"proof_1-A","width":1200,"height":800},
                          {"file_id":"thumb","width":200,"height":100}]}
                """);
        checkUpload(message, "image/jpeg", "jpg", "ffd8ffe0ffd9");
    }

    @ParameterizedTest
    @CsvSource({"image/jpeg,jpg,ffd8ffe0ffd9", "image/png,png,89504e470d0a1a0a0000000d", "application/pdf,pdf,255044462d312e37"})
    void acceptsSupportedFilesAndIgnoresUntrustedNameAndPath(String mime, String ext, String hex) throws Exception {
        JsonNode message = json.readTree("""
                {"document":{"file_id":"proof_1-A","mime_type":"%s","file_name":"../../evil.html",
                             "file_path":"http://127.0.0.1/","file_size":8388608}}
                """.formatted(mime));
        checkUpload(message, mime, ext, hex);
    }

    private void checkUpload(JsonNode message, String mime, String ext, String hex) {
        byte[] bytes = HexFormat.of().parseHex(hex);
        doAnswer(call -> Files.write(call.<Path>getArgument(1), bytes))
                .when(client).download(eq("proof_1-A"), any(Path.class), eq(LIMIT));
        doAnswer(call -> {
            assertThat(Files.readAllBytes(call.getArgument(0))).isEqualTo(bytes);
            return null;
        }).when(storage).upload(any(Path.class), anyString(), eq(mime));
        String key = proofs.store(message);
        assertThat(key).matches("transfer-proofs/[a-f0-9-]{36}[.]" + ext);
        verify(storage).upload(any(Path.class), eq(key), eq(mime));
        verifyCleanup();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{}", "{\"photo\":[]}", "{\"photo\":[{}]}", "{\"text\":\"https://example.com/receipt.pdf\"}",
            "{\"photo\":[{\"file_id\":\"x\"}],\"media_group_id\":\"album\"}",
            "{\"photo\":[{\"file_id\":\"x\"}],\"document\":{}}",
            "{\"document\":{\"mime_type\":\"image/png\",\"file_id\":\"file:///etc/passwd\"}}",
            "{\"document\":{\"mime_type\":\"image/svg+xml\",\"file_id\":\"x\"}}"
    })
    void rejectsUnsupportedInputBeforeDownload(String body) throws Exception {
        expectFailure(json.readTree(body), HttpStatus.BAD_REQUEST);
        verifyNoInteractions(client);
    }

    @Test
    void rejectsDeclaredOversizeBeforeDownload() throws Exception {
        expectFailure(json.readTree("""
                {"photo":[{"file_id":"x","file_size":8388609}]}
                """), HttpStatus.PAYLOAD_TOO_LARGE);
        verifyNoInteractions(client);
    }

    @Test
    void rejectsUndeclaredOversizeBeforeUpload() throws Exception {
        doAnswer(call -> {
            try (var file = Files.newByteChannel(call.<Path>getArgument(1), StandardOpenOption.WRITE)) {
                file.position(LIMIT).write(ByteBuffer.wrap(new byte[1]));
            }
            return null;
        }).when(client).download(eq("x"), any(Path.class), eq(LIMIT));
        expectFailure(photo(), HttpStatus.PAYLOAD_TOO_LARGE);
        verifyCleanup();
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "ffd8", "255044462d312e37", "3c68746d6c3e"})
    void rejectsEmptyTruncatedAndMismatchedContents(String hex) throws Exception {
        doAnswer(call -> Files.write(call.<Path>getArgument(1), HexFormat.of().parseHex(hex)))
                .when(client).download(eq("x"), any(Path.class), eq(LIMIT));
        expectFailure(photo(), HttpStatus.BAD_REQUEST);
        verifyCleanup();
    }

    @ParameterizedTest
    @ValueSource(ints = {413, 500})
    void doesNotLeakTelegramErrors(int code) throws Exception {
        doThrow(new TelegramClient.TelegramException(code, "SECRET"))
                .when(client).download(eq("x"), any(Path.class), eq(LIMIT));
        expectFailure(photo(), code == 413 ? HttpStatus.PAYLOAD_TOO_LARGE : HttpStatus.BAD_GATEWAY);
        verifyCleanup();
    }

    @Test
    void cleansUpWhenUploadFails() throws Exception {
        doAnswer(call -> Files.write(call.<Path>getArgument(1), HexFormat.of().parseHex("ffd8ffe0ffd9")))
                .when(client).download(eq("x"), any(Path.class), eq(LIMIT));
        doThrow(new IllegalStateException("SECRET")).when(storage).upload(any(Path.class), anyString(), anyString());
        var error = assertThrows(ResponseStatusException.class, () -> proofs.store(photo()));
        assertThat(error.getStatusCode()).isEqualTo(HttpStatus.BAD_GATEWAY);
        assertThat(error).hasNoCause().hasMessageNotContaining("SECRET");
        verifyCleanup();
    }

    private JsonNode photo() throws Exception {
        return json.readTree("{\"photo\":[{\"file_id\":\"x\"}]}");
    }

    private void expectFailure(JsonNode message, HttpStatus status) {
        var error = assertThrows(ResponseStatusException.class, () -> proofs.store(message));
        assertThat(error.getStatusCode()).isEqualTo(status);
        assertThat(error).hasNoCause().hasMessageNotContaining("SECRET");
        verifyNoInteractions(storage);
    }

    private void verifyCleanup() {
        var temp = ArgumentCaptor.forClass(Path.class);
        verify(client).download(anyString(), temp.capture(), eq(LIMIT));
        assertThat(temp.getValue()).doesNotExist();
    }
}
