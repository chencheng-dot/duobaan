package org.example.duobaan.model;

import java.time.LocalDateTime;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

/**
 * 对话记录，区分办公/多巴胺模式。
 */
@Entity
@Table(name = "chat_message")
public class ChatMessage {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private ChatMode mode;

    @Column(name = "chat_role", nullable = false, length = 20)
    private String role; // user / assistant

    // @Lob 与 columnDefinition="MEDIUMTEXT" 语义重复：@Lob 会让 Hibernate 按 CLOB 流式绑定，
    // 而列本身已是 MEDIUMTEXT。统一只保留显式 columnDefinition，避免两套类型推导打架。
    @Column(nullable = false, columnDefinition = "MEDIUMTEXT")
    private String content;

    /** 多轮对话所属会话（工作区对话）；为 null 表示旧的按 mode 共享历史 */
    @Column(name = "conversation_id")
    private Long conversationId;

    /** 助手回复引用的知识库来源（JSON 数组，仅 assistant 消息可能有；不参与发送给 LLM） */
    @Column(columnDefinition = "MEDIUMTEXT")
    private String sources;

    /** 消息附件元数据（JSON 数组：kind/name/mime；不含 base64 与全文，避免行膨胀） */
    @Column(columnDefinition = "MEDIUMTEXT")
    private String attachments;

    @Column(nullable = false)
    private LocalDateTime createdAt = LocalDateTime.now();

    public ChatMessage() {
    }

    public ChatMessage(ChatMode mode, String role, String content) {
        this.mode = mode;
        this.role = role;
        this.content = content;
    }

    public Long getConversationId() {
        return conversationId;
    }

    public void setConversationId(Long conversationId) {
        this.conversationId = conversationId;
    }

    public String getAttachments() {
        return attachments;
    }

    public void setAttachments(String attachments) {
        this.attachments = attachments;
    }

    public String getSources() {
        return sources;
    }

    public void setSources(String sources) {
        this.sources = sources;
    }

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public ChatMode getMode() {
        return mode;
    }

    public void setMode(ChatMode mode) {
        this.mode = mode;
    }

    public String getRole() {
        return role;
    }

    public void setRole(String role) {
        this.role = role;
    }

    public String getContent() {
        return content;
    }

    public void setContent(String content) {
        this.content = content;
    }

    public LocalDateTime getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(LocalDateTime createdAt) {
        this.createdAt = createdAt;
    }
}
