package org.example.duobaan.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;
import java.util.Optional;

import org.example.duobaan.model.ChatAutomation;
import org.example.duobaan.model.ChatConversation;
import org.example.duobaan.model.ChatMode;
import org.example.duobaan.model.ChatWorkspace;
import org.example.duobaan.model.dto.ChatResponse;
import org.example.duobaan.repository.ChatAutomationRepository;
import org.example.duobaan.repository.ChatWorkspaceRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/**
 * 自动化单元测试（Mockito，不启动 Spring、不调度、不连库）：
 * 名称/内容/时间校验、创建/更新/删除、到点触发去重与工作区落库。
 */
@DisplayName("ChatAutomationService 自动化")
class ChatAutomationServiceTest {

    private ChatAutomationRepository repo;
    private ChatWorkspaceRepository wsRepo;
    private ConversationService conversationService;
    private ChatAppendRetry appendRetry;
    private LlmGatewayService llmGateway;
    private ChatAutomationService service;

    @BeforeEach
    void setUp() {
        repo = mock(ChatAutomationRepository.class);
        wsRepo = mock(ChatWorkspaceRepository.class);
        conversationService = mock(ConversationService.class);
        appendRetry = mock(ChatAppendRetry.class);
        llmGateway = mock(LlmGatewayService.class);
        service = new ChatAutomationService(repo, wsRepo, conversationService, appendRetry, llmGateway);
    }

    @Test
    @DisplayName("名称 / 内容 / 时间校验：空或超长 / 非法时间均 400")
    void validateInputs() {
        assertEquals("早上好", ChatAutomationService.validateName(" 早上好 "));
        assertEquals(HttpStatus.BAD_REQUEST, assertThrows(ResponseStatusException.class,
                () -> ChatAutomationService.validateName("  ")).getStatusCode());
        assertEquals(HttpStatus.BAD_REQUEST, assertThrows(ResponseStatusException.class,
                () -> ChatAutomationService.validateName("a".repeat(101))).getStatusCode());

        assertEquals("提醒内容", ChatAutomationService.validatePrompt(" 提醒内容 "));
        assertEquals(HttpStatus.BAD_REQUEST, assertThrows(ResponseStatusException.class,
                () -> ChatAutomationService.validatePrompt("")).getStatusCode());
        assertEquals(HttpStatus.BAD_REQUEST, assertThrows(ResponseStatusException.class,
                () -> ChatAutomationService.validatePrompt("a".repeat(2001))).getStatusCode());

        assertEquals("09:30", ChatAutomationService.validateTime(" 09:30 "));
        assertEquals("23:59", ChatAutomationService.validateTime("23:59"));
        for (String bad : List.of("24:00", "9:30", "12:60", "abc", "")) {
            assertEquals(HttpStatus.BAD_REQUEST, assertThrows(ResponseStatusException.class,
                    () -> ChatAutomationService.validateTime(bad)).getStatusCode(), bad);
        }
    }

    @Test
    @DisplayName("创建自动化：重名 409，enabled 缺省为 true")
    void createAutomation() {
        when(repo.existsByNameIgnoreCase("每日提醒")).thenReturn(true);
        assertEquals(HttpStatus.CONFLICT, assertThrows(ResponseStatusException.class,
                () -> service.create("每日提醒", "内容", "09:00", null)).getStatusCode());

        when(repo.existsByNameIgnoreCase("每日简报")).thenReturn(false);
        when(repo.save(any(ChatAutomation.class))).thenAnswer(inv -> {
            ChatAutomation a = inv.getArgument(0);
            a.setId(1L);
            return a;
        });
        ChatAutomation saved = service.create("每日简报", "总结待办", "08:00", null);
        assertEquals(1L, saved.getId());
        assertTrue(saved.isEnabled());
        assertEquals("08:00", saved.getRunTime());
    }

    @Test
    @DisplayName("更新自动化：改名字冲突校验、改时间格式校验")
    void updateAutomation() {
        ChatAutomation a = new ChatAutomation();
        a.setId(2L);
        a.setName("旧名");
        a.setPrompt("p");
        a.setRunTime("09:00");
        when(repo.findById(2L)).thenReturn(Optional.of(a));
        when(repo.existsByNameIgnoreCaseAndIdNot("冲突名", 2L)).thenReturn(true);
        when(repo.save(any(ChatAutomation.class))).thenAnswer(inv -> inv.getArgument(0));

        assertEquals(HttpStatus.CONFLICT, assertThrows(ResponseStatusException.class,
                () -> service.update(2L, "冲突名", null, null, null)).getStatusCode());
        assertEquals(HttpStatus.BAD_REQUEST, assertThrows(ResponseStatusException.class,
                () -> service.update(2L, null, null, "25:00", null)).getStatusCode());

        ChatAutomation updated = service.update(2L, "新名", "新内容", "10:30", false);
        assertEquals("新名", updated.getName());
        assertEquals("新内容", updated.getPrompt());
        assertEquals("10:30", updated.getRunTime());
        assertFalse(updated.isEnabled());
    }

    @Test
    @DisplayName("删除不存在 → 404")
    void deleteNotFound() {
        when(repo.findById(9L)).thenReturn(Optional.empty());
        assertEquals(HttpStatus.NOT_FOUND, assertThrows(ResponseStatusException.class,
                () -> service.delete(9L)).getStatusCode());
    }

    @Test
    @DisplayName("到点触发：同日已触发跳过；首次触发写 lastFiredOn、建自动化工作区/对话并写入问答")
    void fireIfDue() {
        ChatAutomation firedToday = new ChatAutomation();
        firedToday.setId(1L);
        firedToday.setName("已发");
        firedToday.setPrompt("p1");
        firedToday.setRunTime("09:00");
        firedToday.setLastFiredOn(LocalDate.of(2026, 12, 21));

        ChatAutomation due = new ChatAutomation();
        due.setId(2L);
        due.setName("待发");
        due.setPrompt("总结今天");
        due.setRunTime("09:00");
        when(repo.findByEnabledTrueAndRunTime("09:00")).thenReturn(List.of(firedToday, due));
        when(repo.save(any(ChatAutomation.class))).thenAnswer(inv -> inv.getArgument(0));

        ChatWorkspace ws = new ChatWorkspace("自动化");
        ws.setId(5L);
        when(wsRepo.findAllByOrderByUpdatedAtDescIdDesc()).thenReturn(List.of(ws));
        ChatConversation conv = new ChatConversation(5L, "待发 09:00");
        conv.setId(6L);
        when(conversationService.createConversation(5L, "待发 09:00")).thenReturn(conv);
        when(llmGateway.chat("总结今天", ChatMode.WORK, "")).thenReturn(new ChatResponse("今日总结", false));

        service.fireIfDue(LocalTime.of(9, 0), LocalDate.of(2026, 12, 21));

        // 已发过的不再次执行
        verify(conversationService, never()).createConversation(5L, "已发 09:00");
        verify(conversationService).createConversation(5L, "待发 09:00");
        assertEquals(LocalDate.of(2026, 12, 21), due.getLastFiredOn());
        verify(appendRetry).appendToConversationWithRetry(6L, ChatMode.WORK, "user", "总结今天", null, null);
        verify(appendRetry).appendToConversationWithRetry(6L, ChatMode.WORK, "assistant", "今日总结", null, null);
    }

    @Test
    @DisplayName("到点触发但模型调用失败：写入友好失败文案，不中断后续调度")
    void fireIfDueModelFailure() {
        ChatAutomation due = new ChatAutomation();
        due.setId(3L);
        due.setName("失败测试");
        due.setPrompt("p");
        due.setRunTime("07:30");
        when(repo.findByEnabledTrueAndRunTime("07:30")).thenReturn(List.of(due));
        when(repo.save(any(ChatAutomation.class))).thenAnswer(inv -> inv.getArgument(0));
        ChatWorkspace ws = new ChatWorkspace("自动化");
        ws.setId(1L);
        when(wsRepo.findAllByOrderByUpdatedAtDescIdDesc()).thenReturn(List.of(ws));
        ChatConversation conv = new ChatConversation(1L, "c");
        conv.setId(2L);
        when(conversationService.createConversation(1L, "失败测试 07:30")).thenReturn(conv);
        when(llmGateway.chat(anyString(), any(ChatMode.class), anyString()))
                .thenThrow(new IllegalStateException("boom"));

        service.fireIfDue(LocalTime.of(7, 30), LocalDate.now());

        verify(appendRetry).appendToConversationWithRetry(
                org.mockito.ArgumentMatchers.eq(2L),
                org.mockito.ArgumentMatchers.eq(ChatMode.WORK),
                org.mockito.ArgumentMatchers.eq("assistant"),
                org.mockito.ArgumentMatchers.contains("自动化调用模型失败"),
                org.mockito.ArgumentMatchers.isNull(),
                org.mockito.ArgumentMatchers.isNull());
    }
}
