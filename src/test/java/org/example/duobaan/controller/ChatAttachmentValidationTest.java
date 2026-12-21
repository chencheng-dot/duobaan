package org.example.duobaan.controller;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.example.duobaan.model.dto.ChatAttachment;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/**
 * 聊天附件入口校验单元测试：类型、名称、内容大小、图片 dataURL 格式，
 * 以及「只发附件不写文字」时自动补默认提示语。
 */
@DisplayName("LlmController 附件入口校验")
class ChatAttachmentValidationTest {

    private static ResponseStatusException bad(String message, List<ChatAttachment> list) {
        return assertThrows(ResponseStatusException.class, () -> LlmController.validateAttachments(list));
    }

    @Test
    @DisplayName("null / 空列表 → 空列表；超过 6 个 → 400")
    void attachmentCount() {
        assertTrue(LlmController.validateAttachments(null).isEmpty());
        assertTrue(LlmController.validateAttachments(List.of()).isEmpty());
        ChatAttachment ok = new ChatAttachment("FILE", "a.txt", "text/plain", "hello");
        List<ChatAttachment> seven = List.of(ok, ok, ok, ok, ok, ok, ok);
        assertEquals(HttpStatus.BAD_REQUEST, bad("too many", seven).getStatusCode());
    }

    @Test
    @DisplayName("未知类型 / 空对象 / 空名称 / 超长名称 / 空内容 → 400")
    void invalidFields() {
        assertEquals(HttpStatus.BAD_REQUEST,
                bad("kind", List.of(new ChatAttachment("PDF", "a.pdf", "application/pdf", "data"))).getStatusCode());
        assertEquals(HttpStatus.BAD_REQUEST, bad("null item", java.util.Arrays.asList((ChatAttachment) null)).getStatusCode());
        assertEquals(HttpStatus.BAD_REQUEST,
                bad("name", List.of(new ChatAttachment("FILE", "  ", "text/plain", "data"))).getStatusCode());
        assertEquals(HttpStatus.BAD_REQUEST,
                bad("name too long", List.of(new ChatAttachment("FILE", "a".repeat(201), "text/plain", "data"))).getStatusCode());
        assertEquals(HttpStatus.BAD_REQUEST,
                bad("content", List.of(new ChatAttachment("FILE", "a.txt", "text/plain", "  "))).getStatusCode());
    }

    @Test
    @DisplayName("图片必须 data:image/ 开头且大小受限")
    void imageRules() {
        ResponseStatusException notDataUrl = bad("image",
                List.of(new ChatAttachment("IMAGE", "a.png", "image/png", "http://evil/x.png")));
        assertEquals(HttpStatus.BAD_REQUEST, notDataUrl.getStatusCode());

        ResponseStatusException tooBig = bad("image too big",
                List.of(new ChatAttachment("IMAGE", "a.png", "image/png", "data:image/png;base64," + "A".repeat(7_000_000))));
        assertEquals(HttpStatus.BAD_REQUEST, tooBig.getStatusCode());

        ChatAttachment ok = new ChatAttachment("image", "  a.png ", "image/png", "data:image/png;base64,AAAA");
        List<ChatAttachment> out = LlmController.validateAttachments(List.of(ok));
        assertEquals(1, out.size());
        assertEquals("IMAGE", out.get(0).kind());
        assertEquals("a.png", out.get(0).name());
    }

    @Test
    @DisplayName("文件正文超 200000 字 / 语音转写超 20000 字 → 400")
    void textLimits() {
        assertEquals(HttpStatus.BAD_REQUEST, bad("file too long",
                List.of(new ChatAttachment("FILE", "a.txt", "text/plain", "x".repeat(200_001)))).getStatusCode());
        assertEquals(HttpStatus.BAD_REQUEST, bad("audio too long",
                List.of(new ChatAttachment("AUDIO", "a.mp3", "audio/mpeg", "x".repeat(20_001)))).getStatusCode());

        assertEquals(200_000, LlmController.validateAttachments(
                List.of(new ChatAttachment("FILE", "a.txt", "text/plain", "x".repeat(200_000)))).size() * 200_000);
    }

    @Test
    @DisplayName("有附件时 message 可为空，自动补「请查看我发送的附件。」；无附件仍 400")
    void blankMessageWithAttachments() {
        List<ChatAttachment> atts = List.of(new ChatAttachment("FILE", "a.txt", "text/plain", "hi"));
        assertEquals("请查看我发送的附件。", LlmController.validateMessage(null, atts));
        assertEquals("请查看我发送的附件。", LlmController.validateMessage("  ", atts));
        assertEquals(" 你好 ", LlmController.validateMessage(" 你好 ", atts));
        assertEquals(HttpStatus.BAD_REQUEST, assertThrows(ResponseStatusException.class,
                () -> LlmController.validateMessage(null, List.of())).getStatusCode());
    }
}
