package org.example.duobaan.model.dto;

import java.util.List;

import org.example.duobaan.model.ChatMode;

/**
 * 前端对话请求：单轮消息 + 模式 + 可选会话 ID + 可选附件列表。
 */
public record ChatRequest(
        String message,
        ChatMode mode,
        Long conversationId,
        List<ChatAttachment> attachments) {

    /** 兼容旧调用：不带会话与附件 */
    public ChatRequest(String message, ChatMode mode) {
        this(message, mode, null, null);
    }
}
