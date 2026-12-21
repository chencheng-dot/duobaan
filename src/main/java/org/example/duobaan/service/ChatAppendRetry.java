package org.example.duobaan.service;

import org.example.duobaan.model.ChatMessage;
import org.example.duobaan.model.ChatMode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.stereotype.Service;

/**
 * 对话写入的事务边界包装：把并发锁冲突的重试**放在事务之外**。
 * 每次重试跨 bean 调用都会开一个全新事务。
 */
@Service
public class ChatAppendRetry {

    private static final Logger log = LoggerFactory.getLogger(ChatAppendRetry.class);

    private final ChatService chatService;

    public ChatAppendRetry(ChatService chatService) {
        this.chatService = chatService;
    }

    public ChatMessage appendAndTrimWithRetry(ChatMode mode, String role, String content) {
        return appendAndTrimWithRetry(mode, role, content, null);
    }

    public ChatMessage appendAndTrimWithRetry(ChatMode mode, String role, String content, String sources) {
        try {
            return chatService.appendAndTrim(mode, role, content, sources);
        } catch (PessimisticLockingFailureException e) {
            log.warn("appendAndTrim 遇并发锁冲突，重试一次：mode={} role={}", mode, role, e);
            return chatService.appendAndTrim(mode, role, content, sources);
        }
    }

    /** 会话消息写入（带重试），失败重试一次 */
    public ChatMessage appendToConversationWithRetry(Long conversationId, ChatMode mode, String role,
                                                     String content, String sources, String attachmentsJson) {
        try {
            return chatService.appendToConversation(conversationId, mode, role, content, sources, attachmentsJson);
        } catch (PessimisticLockingFailureException e) {
            log.warn("appendToConversation 遇并发锁冲突，重试一次：conversationId={} role={}", conversationId, role, e);
            return chatService.appendToConversation(conversationId, mode, role, content, sources, attachmentsJson);
        }
    }
}
