package org.example.duobaan.controller;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/**
 * LlmController 入口校验单元测试：空/超长消息直接 400，不进入模型调用。
 */
@DisplayName("LlmController.validateMessage 入口校验")
class LlmControllerValidationTest {

    @Test
    @DisplayName("null / 空串 / 纯空白 → 400")
    void blankMessageRejected() {
        assertAll400(null);
        assertAll400("");
        assertAll400("   \t\n ");
    }

    private static void assertAll400(String msg) {
        ResponseStatusException ex = assertThrows(ResponseStatusException.class,
                () -> LlmController.validateMessage(msg));
        assertEquals(HttpStatus.BAD_REQUEST, ex.getStatusCode());
    }

    @Test
    @DisplayName("超过 MAX_MESSAGE_LEN（4000）字符 → 400，等于上限通过")
    void tooLongMessageRejected() {
        String ok = "a".repeat(LlmController.MAX_MESSAGE_LEN);
        assertEquals(ok, LlmController.validateMessage(ok));

        String tooLong = "a".repeat(LlmController.MAX_MESSAGE_LEN + 1);
        ResponseStatusException ex = assertThrows(ResponseStatusException.class,
                () -> LlmController.validateMessage(tooLong));
        assertEquals(HttpStatus.BAD_REQUEST, ex.getStatusCode());
        assertTrue(ex.getReason() != null && ex.getReason().contains("过长"));
    }

    @Test
    @DisplayName("合法消息原样返回（不偷偷 trim，保持用户输入）")
    void validMessageReturned() {
        assertEquals(" 你好 ", LlmController.validateMessage(" 你好 "));
    }
}
