package org.example.duobaan.service;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import org.example.duobaan.model.ChatMessage;
import org.example.duobaan.model.ChatMode;
import org.example.duobaan.repository.ChatMessageRepository;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 对话历史服务：
 * - 旧版：按 mode（办公 / 多巴胺）隔离存储，每 mode 保留最近 50 条；
 * - 新版：按 conversationId（工作区对话）隔离存储，每会话保留最近 {@link #MAX_HISTORY_PER_CONVERSATION} 条；
 * - 每次追加后自动 trim，超出物理删除最旧的（只删主键 id 列表，避免范围锁死锁）。
 */
@Service
public class ChatService {

    /** 每种 mode 保留最近消息数上限（旧版，不含会话消息） */
    public static final int MAX_HISTORY_PER_MODE = 50;
    /** 每个会话保留最近消息数上限（比 mode 大，允许长对话） */
    public static final int MAX_HISTORY_PER_CONVERSATION = 200;

    private final ChatMessageRepository repo;

    public ChatService(ChatMessageRepository repo) {
        this.repo = repo;
    }

    /**
     * 获取某 mode 下最近 limit 条历史（不含工作区会话消息），按时间正序返回。
     * limit 超过 MAX 或 <=0 时按 MAX 取值，防止被拉爆。
     */
    public List<ChatMessage> getHistory(ChatMode mode, int limit) {
        int n = Math.max(1, Math.min(limit, MAX_HISTORY_PER_MODE));
        List<ChatMessage> latest = repo.findByModeAndConversationIdIsNullOrderByCreatedAtDescIdDesc(
                mode, PageRequest.of(0, n));
        if (latest == null || latest.isEmpty()) {
            return Collections.emptyList();
        }
        List<ChatMessage> asc = new ArrayList<>(latest);
        Collections.reverse(asc);
        return asc;
    }

    /** 获取某个会话最近 limit 条历史，按时间正序返回 */
    public List<ChatMessage> getConversationHistory(Long conversationId, int limit) {
        int n = Math.max(1, Math.min(limit, MAX_HISTORY_PER_CONVERSATION));
        List<ChatMessage> latest = repo.findByConversationIdOrderByCreatedAtDescIdDesc(
                conversationId, PageRequest.of(0, n));
        if (latest == null || latest.isEmpty()) {
            return Collections.emptyList();
        }
        List<ChatMessage> asc = new ArrayList<>(latest);
        Collections.reverse(asc);
        return asc;
    }

    /** 追加一条消息到某 mode 下（旧版路径，不归属任何会话），并 trim */
    @Transactional
    public ChatMessage appendAndTrim(ChatMode mode, String role, String content) {
        return appendAndTrim(mode, role, content, null);
    }

    /** 追加消息并可选保存引用来源 JSON（旧版路径），并 trim */
    @Transactional
    public ChatMessage appendAndTrim(ChatMode mode, String role, String content, String sources) {
        if (content == null) content = "";
        ChatMessage entity = new ChatMessage(mode, role, content);
        if (sources != null && !sources.isBlank()) {
            entity.setSources(sources);
        }
        ChatMessage saved = repo.save(entity);
        repo.flush();
        List<Integer> stale = repo.findTrimIds(mode.name(), Math.max(0, MAX_HISTORY_PER_MODE), 1000);
        if (!stale.isEmpty()) {
            repo.deleteByIds(stale);
        }
        return saved;
    }

    /** 追加一条消息到某个会话，并 trim 该会话超出保留额度的最旧消息 */
    @Transactional
    public ChatMessage appendToConversation(Long conversationId, ChatMode mode, String role,
                                            String content, String sources, String attachmentsJson) {
        if (content == null) content = "";
        ChatMessage entity = new ChatMessage(mode == null ? ChatMode.WORK : mode, role, content);
        entity.setConversationId(conversationId);
        if (sources != null && !sources.isBlank()) {
            entity.setSources(sources);
        }
        if (attachmentsJson != null && !attachmentsJson.isBlank()) {
            entity.setAttachments(attachmentsJson);
        }
        ChatMessage saved = repo.save(entity);
        repo.flush();
        List<Integer> stale = repo.findTrimIdsByConversation(conversationId,
                Math.max(0, MAX_HISTORY_PER_CONVERSATION), 1000);
        if (!stale.isEmpty()) {
            repo.deleteByIds(stale);
        }
        return saved;
    }
}
