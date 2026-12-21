package org.example.duobaan.controller;

import java.util.ArrayList;
import java.util.List;

import org.example.duobaan.model.ChatAutomation;
import org.example.duobaan.model.ChatConversation;
import org.example.duobaan.model.ChatMessage;
import org.example.duobaan.model.ChatWorkspace;
import org.example.duobaan.model.dto.ChatAttachment;
import org.example.duobaan.service.ChatAutomationService;
import org.example.duobaan.service.ChatService;
import org.example.duobaan.service.ConversationService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import tools.jackson.databind.ObjectMapper;

/**
 * 工作区 / 对话 / 自动化接口。
 * 入口做参数校验，异常交给全局异常处理器，不向前端暴露堆栈。
 */
@RestController
@RequestMapping("/api/chat")
public class ConversationController {

    private static final Logger log = LoggerFactory.getLogger(ConversationController.class);
    private static final int MAX_HISTORY_LIMIT = 200;

    private final ConversationService conversationService;
    private final ChatService chatService;
    private final ChatAutomationService automationService;
    private final ObjectMapper objectMapper;

    public ConversationController(ConversationService conversationService, ChatService chatService,
                                  ChatAutomationService automationService, ObjectMapper objectMapper) {
        this.conversationService = conversationService;
        this.chatService = chatService;
        this.automationService = automationService;
        this.objectMapper = objectMapper;
    }

    // ---------- 工作区 ----------

    @GetMapping("/workspaces")
    public List<WorkspaceView> listWorkspaces() {
        conversationService.adoptLegacyWorkMessages();
        List<WorkspaceView> out = new ArrayList<>();
        for (ChatWorkspace ws : conversationService.listWorkspaces()) {
            out.add(new WorkspaceView(ws.getId(), ws.getName(), ws.getCreatedAt(), ws.getUpdatedAt(),
                    toViews(conversationService.listConversations(ws.getId()))));
        }
        return out;
    }

    @PostMapping("/workspaces")
    public WorkspaceView createWorkspace(@RequestBody NameReq req) {
        if (req == null) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请求体不能为空");
        ChatWorkspace ws = conversationService.createWorkspace(req.name());
        return new WorkspaceView(ws.getId(), ws.getName(), ws.getCreatedAt(), ws.getUpdatedAt(), List.of());
    }

    @PutMapping("/workspaces/{id}")
    public WorkspaceView renameWorkspace(@PathVariable Long id, @RequestBody NameReq req) {
        if (req == null) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请求体不能为空");
        ChatWorkspace ws = conversationService.renameWorkspace(id, req.name());
        return new WorkspaceView(ws.getId(), ws.getName(), ws.getCreatedAt(), ws.getUpdatedAt(),
                toViews(conversationService.listConversations(ws.getId())));
    }

    @DeleteMapping("/workspaces/{id}")
    public void deleteWorkspace(@PathVariable Long id) {
        conversationService.deleteWorkspace(id);
    }

    // ---------- 对话 ----------

    @GetMapping("/workspaces/{id}/conversations")
    public List<ConversationView> listConversations(@PathVariable Long id) {
        return toViews(conversationService.listConversations(id));
    }

    @PostMapping("/workspaces/{id}/conversations")
    public ConversationView createConversation(@PathVariable Long id, @RequestBody(required = false) TitleReq req) {
        ChatConversation c = conversationService.createConversation(id, req == null ? null : req.title());
        return toView(c);
    }

    @PutMapping("/conversations/{id}/title")
    public ConversationView renameConversation(@PathVariable Long id, @RequestBody TitleReq req) {
        if (req == null) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请求体不能为空");
        return toView(conversationService.renameConversation(id, req.title()));
    }

    @PutMapping("/conversations/{id}/archive")
    public ConversationView archiveConversation(@PathVariable Long id, @RequestBody ArchiveReq req) {
        if (req == null || req.archived() == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "archived 不能为空");
        }
        return toView(conversationService.archiveConversation(id, req.archived()));
    }

    @DeleteMapping("/conversations/{id}")
    public void deleteConversation(@PathVariable Long id) {
        conversationService.deleteConversation(id);
    }

    @PostMapping("/conversations/{id}/branch")
    public ConversationView branchConversation(@PathVariable Long id) {
        return toView(conversationService.branchConversation(id));
    }

    @GetMapping("/conversations/{id}/messages")
    public List<ChatMessage> messages(@PathVariable Long id,
                                      @RequestParam(defaultValue = "100") int limit) {
        conversationService.requireConversation(id);
        int n = Math.max(1, Math.min(limit, MAX_HISTORY_LIMIT));
        return chatService.getConversationHistory(id, n);
    }

    // ---------- 自动化 ----------

    @GetMapping("/automations")
    public List<ChatAutomation> listAutomations() {
        return automationService.list();
    }

    @PostMapping("/automations")
    public ChatAutomation createAutomation(@RequestBody AutomationReq req) {
        if (req == null) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请求体不能为空");
        return automationService.create(req.name(), req.prompt(), req.runTime(), req.enabled());
    }

    @PutMapping("/automations/{id}")
    public ChatAutomation updateAutomation(@PathVariable Long id, @RequestBody AutomationReq req) {
        if (req == null) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请求体不能为空");
        return automationService.update(id, req.name(), req.prompt(), req.runTime(), req.enabled());
    }

    @DeleteMapping("/automations/{id}")
    public void deleteAutomation(@PathVariable Long id) {
        automationService.delete(id);
    }

    private List<ConversationView> toViews(List<ChatConversation> list) {
        List<ConversationView> out = new ArrayList<>();
        for (ChatConversation c : list) {
            out.add(toView(c));
        }
        return out;
    }

    private ConversationView toView(ChatConversation c) {
        return new ConversationView(c.getId(), c.getWorkspaceId(), c.getTitle(), c.isArchived(),
                c.getParentId(), c.getCreatedAt(), c.getUpdatedAt());
    }

    public record NameReq(String name) {
    }

    public record TitleReq(String title) {
    }

    public record ArchiveReq(Boolean archived) {
    }

    public record AutomationReq(String name, String prompt, String runTime, Boolean enabled) {
    }

    public record ConversationView(Long id, Long workspaceId, String title, boolean archived,
                                   Long parentId, java.time.LocalDateTime createdAt,
                                   java.time.LocalDateTime updatedAt) {
    }

    public record WorkspaceView(Long id, String name, java.time.LocalDateTime createdAt,
                                java.time.LocalDateTime updatedAt, List<ConversationView> conversations) {
    }
}
