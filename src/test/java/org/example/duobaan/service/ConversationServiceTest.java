package org.example.duobaan.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import org.example.duobaan.model.ChatConversation;
import org.example.duobaan.model.ChatMessage;
import org.example.duobaan.model.ChatMode;
import org.example.duobaan.model.ChatWorkspace;
import org.example.duobaan.repository.ChatConversationRepository;
import org.example.duobaan.repository.ChatMessageRepository;
import org.example.duobaan.repository.ChatWorkspaceRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/**
 * 工作区 / 对话管理单元测试（Mockito，不启动 Spring、不连库）：
 * 名称校验、重命名冲突、级联删除、归档、分支复制、自动标题、旧版本消息迁移。
 */
@DisplayName("ConversationService 工作区/对话管理")
class ConversationServiceTest {

    private ChatWorkspaceRepository wsRepo;
    private ChatConversationRepository convRepo;
    private ChatMessageRepository msgRepo;
    private ConversationService service;

    @BeforeEach
    void setUp() {
        wsRepo = mock(ChatWorkspaceRepository.class);
        convRepo = mock(ChatConversationRepository.class);
        msgRepo = mock(ChatMessageRepository.class);
        service = new ConversationService(wsRepo, convRepo, msgRepo);
    }

    @Test
    @DisplayName("工作区名称：空 / 超 100 字 → 400，首尾空白去除")
    void validateWorkspaceName() {
        ResponseStatusException blank = assertThrows(ResponseStatusException.class,
                () -> service.createWorkspace("  "));
        assertEquals(HttpStatus.BAD_REQUEST, blank.getStatusCode());

        ResponseStatusException tooLong = assertThrows(ResponseStatusException.class,
                () -> service.createWorkspace("a".repeat(101)));
        assertEquals(HttpStatus.BAD_REQUEST, tooLong.getStatusCode());

        when(wsRepo.existsByNameIgnoreCase("我的区")).thenReturn(false);
        when(wsRepo.save(any(ChatWorkspace.class))).thenAnswer(inv -> {
            ChatWorkspace w = inv.getArgument(0);
            w.setId(1L);
            return w;
        });
        ChatWorkspace ws = service.createWorkspace("  我的区  ");
        assertEquals("我的区", ws.getName());
        assertEquals(1L, ws.getId());
    }

    @Test
    @DisplayName("工作区重名 → 409")
    void duplicateWorkspaceConflict() {
        when(wsRepo.existsByNameIgnoreCase("重复")).thenReturn(true);
        ResponseStatusException ex = assertThrows(ResponseStatusException.class,
                () -> service.createWorkspace("重复"));
        assertEquals(HttpStatus.CONFLICT, ex.getStatusCode());
    }

    @Test
    @DisplayName("重命名工作区：改成同名大小写允许，改成其他已存在名称 409")
    void renameWorkspaceRules() {
        ChatWorkspace ws = new ChatWorkspace("Alpha");
        ws.setId(5L);
        when(wsRepo.findById(5L)).thenReturn(Optional.of(ws));
        when(wsRepo.existsByNameIgnoreCase("ALPHA")).thenReturn(true);
        when(wsRepo.existsByNameIgnoreCase("Beta")).thenReturn(true);
        when(wsRepo.save(any(ChatWorkspace.class))).thenAnswer(inv -> inv.getArgument(0));

        // 改成自己的大小写变体：不算冲突
        assertEquals("ALPHA", service.renameWorkspace(5L, "ALPHA").getName());

        ResponseStatusException conflict = assertThrows(ResponseStatusException.class,
                () -> service.renameWorkspace(5L, "Beta"));
        assertEquals(HttpStatus.CONFLICT, conflict.getStatusCode());
    }

    @Test
    @DisplayName("删除工作区：级联删会话下消息与会话再删工作区")
    void deleteWorkspaceCascades() {
        ChatWorkspace ws = new ChatWorkspace("W");
        ws.setId(7L);
        when(wsRepo.findById(7L)).thenReturn(Optional.of(ws));
        ChatConversation c1 = new ChatConversation(7L, "A");
        c1.setId(11L);
        ChatConversation c2 = new ChatConversation(7L, "B");
        c2.setId(12L);
        when(convRepo.findByWorkspaceIdOrderByUpdatedAtDescIdDesc(7L)).thenReturn(List.of(c1, c2));

        service.deleteWorkspace(7L);

        verify(msgRepo).deleteByConversationId(11L);
        verify(msgRepo).deleteByConversationId(12L);
        verify(convRepo).deleteByWorkspaceId(7L);
        verify(wsRepo).delete(ws);
    }

    @Test
    @DisplayName("新建对话：空标题用默认「新对话」，自定义标题 trim，超 200 字 400")
    void createConversationTitle() {
        when(wsRepo.findById(1L)).thenReturn(Optional.of(new ChatWorkspace("W")));
        when(convRepo.save(any(ChatConversation.class))).thenAnswer(inv -> {
            ChatConversation c = inv.getArgument(0);
            c.setId(3L);
            return c;
        });

        assertEquals("新对话", service.createConversation(1L, null).getTitle());
        assertEquals("新标题", service.createConversation(1L, "  新标题  ").getTitle());

        ResponseStatusException tooLong = assertThrows(ResponseStatusException.class,
                () -> service.createConversation(1L, "b".repeat(201)));
        assertEquals(HttpStatus.BAD_REQUEST, tooLong.getStatusCode());
    }

    @Test
    @DisplayName("工作区不存在 → 404；对话不存在 → 404")
    void notFound() {
        when(wsRepo.findById(99L)).thenReturn(Optional.empty());
        when(convRepo.findById(99L)).thenReturn(Optional.empty());

        ResponseStatusException wsEx = assertThrows(ResponseStatusException.class,
                () -> service.requireWorkspace(99L));
        assertEquals(HttpStatus.NOT_FOUND, wsEx.getStatusCode());

        ResponseStatusException convEx = assertThrows(ResponseStatusException.class,
                () -> service.requireConversation(99L));
        assertEquals(HttpStatus.NOT_FOUND, convEx.getStatusCode());
    }

    @Test
    @DisplayName("归档 / 取消归档")
    void archiveAndUnarchive() {
        ChatConversation c = new ChatConversation(1L, "对话");
        c.setId(20L);
        when(convRepo.findById(20L)).thenReturn(Optional.of(c));
        when(convRepo.save(any(ChatConversation.class))).thenAnswer(inv -> inv.getArgument(0));

        assertTrue(service.archiveConversation(20L, true).isArchived());
        assertFalse(service.archiveConversation(20L, false).isArchived());
    }

    @Test
    @DisplayName("删除对话：先删消息再删对话")
    void deleteConversationCascades() {
        ChatConversation c = new ChatConversation(1L, "对话");
        c.setId(21L);
        when(convRepo.findById(21L)).thenReturn(Optional.of(c));

        service.deleteConversation(21L);

        verify(msgRepo).deleteByConversationId(21L);
        verify(convRepo).deleteById(21L);
    }

    @Test
    @DisplayName("分支对话：标题加（分支）、parentId 指向原会话、消息全量复制并保留来源/附件")
    void branchCopiesMessages() {
        ChatConversation src = new ChatConversation(1L, "原对话");
        src.setId(30L);
        when(convRepo.findById(30L)).thenReturn(Optional.of(src));
        when(convRepo.save(any(ChatConversation.class))).thenAnswer(inv -> {
            ChatConversation c = inv.getArgument(0);
            c.setId(31L);
            return c;
        });
        ChatMessage m1 = new ChatMessage(ChatMode.WORK, "user", "你好");
        m1.setId(1L);
        m1.setAttachments("[{\"kind\":\"IMAGE\",\"name\":\"a.png\"}]");
        m1.setCreatedAt(LocalDateTime.now().minusMinutes(2));
        ChatMessage m2 = new ChatMessage(ChatMode.WORK, "assistant", "你好呀");
        m2.setSources("[{\"kbName\":\"K\"}]");
        m2.setId(2L);
        when(msgRepo.findByConversationIdOrderByCreatedAtAscIdAsc(30L)).thenReturn(List.of(m1, m2));

        ChatConversation target = service.branchConversation(30L);

        assertEquals("原对话（分支）", target.getTitle());
        assertEquals(30L, target.getParentId());
        assertEquals(1L, target.getWorkspaceId());
        assertFalse(target.isArchived());

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<ChatMessage>> captor = ArgumentCaptor.forClass(List.class);
        verify(msgRepo).saveAll(captor.capture());
        List<ChatMessage> copies = captor.getValue();
        assertEquals(2, copies.size());
        assertEquals(31L, copies.get(0).getConversationId());
        assertEquals("你好", copies.get(0).getContent());
        assertEquals(m1.getAttachments(), copies.get(0).getAttachments());
        assertEquals(31L, copies.get(1).getConversationId());
        assertEquals(m2.getSources(), copies.get(1).getSources());
    }

    @Test
    @DisplayName("分支已带后缀的标题不重复追加（分支）")
    void branchTitleNotDuplicated() {
        ChatConversation src = new ChatConversation(1L, "原对话（分支）");
        src.setId(33L);
        when(convRepo.findById(33L)).thenReturn(Optional.of(src));
        when(convRepo.save(any(ChatConversation.class))).thenAnswer(inv -> inv.getArgument(0));
        when(msgRepo.findByConversationIdOrderByCreatedAtAscIdAsc(33L)).thenReturn(List.of());

        ChatConversation target = service.branchConversation(33L);
        assertEquals("原对话（分支）", target.getTitle());
        verify(msgRepo, never()).saveAll(anyList());
    }

    @Test
    @DisplayName("自动标题：默认标题用首条消息命名（超 30 字截断），自定义标题不改")
    void touchAutoTitle() {
        ChatConversation c = new ChatConversation(1L, "新对话");
        c.setId(40L);
        when(convRepo.findById(40L)).thenReturn(Optional.of(c));
        when(convRepo.save(any(ChatConversation.class))).thenAnswer(inv -> inv.getArgument(0));

        service.touchConversation(40L, "帮我写一份关于季度总结的详细计划安排和后续推进步骤以及相关风险说明和需要确认的事项");

        assertEquals(31, c.getTitle().length());
        assertTrue(c.getTitle().endsWith("…"));

        ChatConversation custom = new ChatConversation(1L, "自定义标题");
        custom.setId(41L);
        when(convRepo.findById(41L)).thenReturn(Optional.of(custom));
        service.touchConversation(41L, "新消息");
        assertEquals("自定义标题", custom.getTitle());
    }

    @Test
    @DisplayName("旧版本办公消息迁移：已有工作区或没有旧消息时不迁移，否则建默认工作区+历史对话并迁移")
    void adoptLegacyWorkMessages() {
        when(wsRepo.count()).thenReturn(0L);
        when(msgRepo.countByModeAndConversationIdIsNull(ChatMode.WORK)).thenReturn(0L);
        service.adoptLegacyWorkMessages();
        verify(wsRepo, never()).save(any(ChatWorkspace.class));

        when(msgRepo.countByModeAndConversationIdIsNull(ChatMode.WORK)).thenReturn(5L);
        when(wsRepo.save(any(ChatWorkspace.class))).thenAnswer(inv -> {
            ChatWorkspace w = inv.getArgument(0);
            w.setId(1L);
            return w;
        });
        when(convRepo.save(any(ChatConversation.class))).thenAnswer(inv -> {
            ChatConversation c = inv.getArgument(0);
            c.setId(2L);
            return c;
        });
        when(msgRepo.assignLegacyMessagesToConversation("WORK", 2L)).thenReturn(5);

        service.adoptLegacyWorkMessages();

        verify(msgRepo).assignLegacyMessagesToConversation("WORK", 2L);
        ArgumentCaptor<ChatConversation> captor = ArgumentCaptor.forClass(ChatConversation.class);
        verify(convRepo).save(captor.capture());
        ChatConversation created = captor.getValue();
        assertNotNull(created);
        assertEquals("历史对话", created.getTitle());
        assertEquals(1L, created.getWorkspaceId());
    }
}
