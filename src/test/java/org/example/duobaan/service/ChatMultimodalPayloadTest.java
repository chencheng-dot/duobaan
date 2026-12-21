package org.example.duobaan.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;

import org.example.duobaan.model.ChatMode;
import org.example.duobaan.model.dto.ChatAttachment;
import org.example.duobaan.model.dto.LlmChat;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 多模态消息载荷组装与视觉模型识别单元测试（纯静态方法，不联网）。
 */
@DisplayName("LlmGatewayService 多模态附件与视觉能力")
class ChatMultimodalPayloadTest {

    @Test
    @DisplayName("无图片附件：user content 仍是纯字符串，保持旧接口兼容")
    void textOnlyContentIsString() {
        List<Map<String, Object>> msgs = LlmGatewayService.buildPayloadMessages(
                ChatMode.WORK, "", "你好", List.of(), List.of());
        Map<String, Object> user = msgs.get(msgs.size() - 1);
        assertEquals("user", user.get("role"));
        assertInstanceOf(String.class, user.get("content"));
        assertEquals("你好", user.get("content"));
    }

    @Test
    @DisplayName("图片附件：user content 为多模态数组（text + image_url dataURL）")
    void imageContentParts() {
        ChatAttachment img = new ChatAttachment("IMAGE", "cat.png", "image/png", "data:image/png;base64,AAAA");
        List<Map<String, Object>> msgs = LlmGatewayService.buildPayloadMessages(
                ChatMode.WORK, "", "看看这张图", List.of(new LlmChat.Message("user", "旧消息")), List.of(img));
        Map<String, Object> user = msgs.get(msgs.size() - 1);
        assertEquals("user", user.get("role"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> parts = (List<Map<String, Object>>) user.get("content");
        assertEquals(2, parts.size());
        assertEquals("text", parts.get(0).get("type"));
        assertEquals("看看这张图", parts.get(0).get("text"));
        assertEquals("image_url", parts.get(1).get("type"));
        @SuppressWarnings("unchecked")
        Map<String, Object> imageUrl = (Map<String, Object>) parts.get(1).get("image_url");
        assertEquals("data:image/png;base64,AAAA", imageUrl.get("url"));
        // system + 历史 + 当前 user
        assertEquals(3, msgs.size());
        assertEquals("system", msgs.get(0).get("role"));
        assertEquals("旧消息", msgs.get(1).get("content"));
    }

    @Test
    @DisplayName("文件附件与语音转写文本拼入 user 文本，并带上附件名")
    void fileAndAudioAppended() {
        List<ChatAttachment> atts = List.of(
                new ChatAttachment("FILE", "notes.txt", "text/plain", "会议纪要"),
                new ChatAttachment("AUDIO", "voice.mp3", "audio/mpeg", "帮我看看日程"));
        List<Map<String, Object>> msgs = LlmGatewayService.buildPayloadMessages(
                ChatMode.WORK, "", "参考附件", List.of(), atts);
        Map<String, Object> user = msgs.get(msgs.size() - 1);
        String content = (String) user.get("content");
        assertTrue(content.contains("【文件附件：notes.txt】"));
        assertTrue(content.contains("会议纪要"));
        assertTrue(content.contains("【语音转写内容：voice.mp3】"));
        assertTrue(content.contains("帮我看看日程"));
    }

    @Test
    @DisplayName("视觉模型识别：常见多模态型号返回 true，纯文本型号返回 false")
    void visionModelDetection() {
        for (String m : List.of("qwen-vl-max", "gpt-4o", "gpt-4.1", "claude-3-7-sonnet", "gemini-2.0-flash",
                "glm-4v-plus", "llava-1.6", "doubao-seed-vision", "Qwen2.5-VL-7B")) {
            assertTrue(LlmGatewayService.supportsVisionModel(m), m);
        }
        for (String m : List.of("qwen3.8-27b", "deepseek-chat", "gpt-3.5-turbo", "qwen3.7-text-embedding", "")) {
            assertFalse(LlmGatewayService.supportsVisionModel(m), String.valueOf(m));
        }
        assertFalse(LlmGatewayService.supportsVisionModel(null));
    }
}
