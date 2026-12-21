package org.example.duobaan.service;

import java.util.ArrayList;
import java.util.List;

import org.example.duobaan.model.ChatConversation;
import org.example.duobaan.model.ChatMessage;
import org.example.duobaan.model.ChatMode;
import org.example.duobaan.model.ChatWorkspace;
import org.example.duobaan.repository.ChatConversationRepository;
import org.example.duobaan.repository.ChatMessageRepository;
import org.example.duobaan.repository.ChatWorkspaceRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/**
 * 工作区与对话（会话）管理服务：
 * - 工作区：新建 / 重命名 / 删除（级联删除会话与消息）；
 * - 对话：新建 / 重命名 / 归档 / 取消归档 / 删除 / 分支（复制消息到新对话）。
 * 所有写操作在事务里执行，并在服务层做入参校验。
 */
@Service
public class ConversationService {

    private static final Logger log = LoggerFactory.getLogger(ConversationService.class);

    public static final int MAX_NAME_LEN = 100;
    public static final int MAX_TITLE_LEN = 200;
    private static final String DEFAULT_TITLE = "新对话";

    private final ChatWorkspaceRepository workspaceRepo;
    private final ChatConversationRepository conversationRepo;
    private final ChatMessageRepository messageRepo;

    public ConversationService(ChatWorkspaceRepository workspaceRepo,
                               ChatConversationRepository conversationRepo,
                               ChatMessageRepository messageRepo) {
        this.workspaceRepo = workspaceRepo;
        this.conversationRepo = conversationRepo;
        this.messageRepo = messageRepo;
    }

    // ---------- 工作区 ----------

    public List<ChatWorkspace> listWorkspaces() {
        return workspaceRepo.findAllByOrderByUpdatedAtDescIdDesc();
    }

    /**
     * 首次启用工作区功能时，把旧版办公（WORK）对话历史迁入默认工作区的「历史对话」，
     * 避免升级后旧对话在界面上消失；多巴胺（DOPAMINE）旧历史保持原样不动。
     * 幂等：已有工作区或没有旧消息时不做事。
     */
    @Transactional
    public void adoptLegacyWorkMessages() {
        if (workspaceRepo.count() > 0) {
            return;
        }
        if (messageRepo.countByModeAndConversationIdIsNull(ChatMode.WORK) == 0) {
            return;
        }
        ChatWorkspace ws = workspaceRepo.save(new ChatWorkspace("默认工作区"));
        ChatConversation c = new ChatConversation(ws.getId(), "历史对话");
        c = conversationRepo.save(c);
        int moved = messageRepo.assignLegacyMessagesToConversation(ChatMode.WORK.name(), c.getId());
        log.info("迁移旧版办公对话到默认工作区 workspaceId={} conversationId={} 消息数={}", ws.getId(), c.getId(), moved);
    }

    @Transactional
    public ChatWorkspace createWorkspace(String name) {
        String n = validateName(name, "工作区名称");
        if (workspaceRepo.existsByNameIgnoreCase(n)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "工作区名称已存在");
        }
        ChatWorkspace ws = workspaceRepo.save(new ChatWorkspace(n));
        log.info("创建工作区 id={} name={}", ws.getId(), n);
        return ws;
    }

    @Transactional
    public ChatWorkspace renameWorkspace(Long id, String name) {
        ChatWorkspace ws = requireWorkspace(id);
        String n = validateName(name, "工作区名称");
        if (!ws.getName().equalsIgnoreCase(n) && workspaceRepo.existsByNameIgnoreCase(n)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "工作区名称已存在");
        }
        ws.setName(n);
        ChatWorkspace saved = workspaceRepo.save(ws);
        log.info("重命名工作区 id={} name={}", id, n);
        return saved;
    }

    @Transactional
    public void deleteWorkspace(Long id) {
        ChatWorkspace ws = requireWorkspace(id);
        List<ChatConversation> conversations = conversationRepo.findByWorkspaceIdOrderByUpdatedAtDescIdDesc(id);
        for (ChatConversation c : conversations) {
            messageRepo.deleteByConversationId(c.getId());
        }
        conversationRepo.deleteByWorkspaceId(id);
        workspaceRepo.delete(ws);
        log.info("删除工作区 id={} name={}（连同 {} 个对话）", id, ws.getName(), conversations.size());
    }

    // ---------- 会话 ----------

    public List<ChatConversation> listConversations(Long workspaceId) {
        requireWorkspace(workspaceId);
        return conversationRepo.findByWorkspaceIdOrderByUpdatedAtDescIdDesc(workspaceId);
    }

    @Transactional
    public ChatConversation createConversation(Long workspaceId, String title) {
        requireWorkspace(workspaceId);
        String t = (title == null || title.isBlank()) ? DEFAULT_TITLE : validateTitle(title);
        ChatConversation c = conversationRepo.save(new ChatConversation(workspaceId, t));
        log.info("新建对话 id={} workspaceId={} title={}", c.getId(), workspaceId, t);
        return c;
    }

    @Transactional
    public ChatConversation renameConversation(Long id, String title) {
        ChatConversation c = requireConversation(id);
        c.setTitle(validateTitle(title));
        ChatConversation saved = conversationRepo.save(c);
        log.info("重命名对话 id={} title={}", id, saved.getTitle());
        return saved;
    }

    @Transactional
    public ChatConversation archiveConversation(Long id, boolean archived) {
        ChatConversation c = requireConversation(id);
        c.setArchived(archived);
        ChatConversation saved = conversationRepo.save(c);
        log.info("{}对话 id={}", archived ? "归档" : "取消归档", id);
        return saved;
    }

    @Transactional
    public void deleteConversation(Long id) {
        requireConversation(id);
        messageRepo.deleteByConversationId(id);
        conversationRepo.deleteById(id);
        log.info("删除对话 id={}", id);
    }

    /**
     * 分支对话：复制原对话全部消息到新对话，新对话标题为「原标题（分支）」。
     * 消息按时间正序复制，保持角色、内容、sources、attachments。
     */
    @Transactional
    public ChatConversation branchConversation(Long id) {
        ChatConversation src = requireConversation(id);
        String baseTitle = src.getTitle() == null ? "对话" : src.getTitle();
        String suffix = "（分支）";
        String newTitle = baseTitle.endsWith(suffix) ? baseTitle : baseTitle + suffix;
        if (newTitle.length() > MAX_TITLE_LEN) {
            newTitle = newTitle.substring(0, MAX_TITLE_LEN - suffix.length()) + suffix;
        }
        ChatConversation target = new ChatConversation(src.getWorkspaceId(), newTitle);
        target.setParentId(src.getId());
        target.setArchived(false);
        target = conversationRepo.save(target);
        List<ChatMessage> messages = messageRepo.findByConversationIdOrderByCreatedAtAscIdAsc(id);
        List<ChatMessage> copies = new ArrayList<>(messages.size());
        for (ChatMessage m : messages) {
            ChatMessage copy = new ChatMessage(m.getMode(), m.getRole(), m.getContent());
            copy.setConversationId(target.getId());
            copy.setSources(m.getSources());
            copy.setAttachments(m.getAttachments());
            copy.setCreatedAt(m.getCreatedAt());
            copies.add(copy);
        }
        if (!copies.isEmpty()) {
            messageRepo.saveAll(copies);
        }
        log.info("分支对话 原id={} 新id={} 消息数={}", id, target.getId(), copies.size());
        return target;
    }

    /** 追加消息后刷新会话 updatedAt，并对「新对话」自动用首条用户消息命名 */
    @Transactional
    public void touchConversation(Long id, String maybeTitleFromFirstMessage) {
        ChatConversation c = conversationRepo.findById(id)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "对话不存在"));
        if (DEFAULT_TITLE.equals(c.getTitle()) && maybeTitleFromFirstMessage != null
                && !maybeTitleFromFirstMessage.isBlank()) {
            String t = maybeTitleFromFirstMessage.trim().replaceAll("\\s+", " ");
            if (t.length() > 30) {
                t = t.substring(0, 30) + "…";
            }
            c.setTitle(t);
        }
        c.touch();
        conversationRepo.save(c);
    }

    public ChatConversation requireConversation(Long id) {
        if (id == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "对话 id 不能为空");
        }
        return conversationRepo.findById(id)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "对话不存在"));
    }

    public ChatWorkspace requireWorkspace(Long id) {
        if (id == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "工作区 id 不能为空");
        }
        return workspaceRepo.findById(id)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "工作区不存在"));
    }

    static String validateName(String name, String label) {
        if (name == null || name.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, label + "不能为空");
        }
        String n = name.trim();
        if (n.length() > MAX_NAME_LEN) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, label + "不能超过 " + MAX_NAME_LEN + " 个字符");
        }
        return n;
    }

    static String validateTitle(String title) {
        if (title == null || title.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "对话标题不能为空");
        }
        String t = title.trim();
        if (t.length() > MAX_TITLE_LEN) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "对话标题不能超过 " + MAX_TITLE_LEN + " 个字符");
        }
        return t;
    }
}
