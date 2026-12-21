package org.example.duobaan.service;

import java.time.LocalDate;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.regex.Pattern;

import org.example.duobaan.model.ChatAutomation;
import org.example.duobaan.model.ChatConversation;
import org.example.duobaan.model.ChatMode;
import org.example.duobaan.model.ChatWorkspace;
import org.example.duobaan.repository.ChatAutomationRepository;
import org.example.duobaan.repository.ChatWorkspaceRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/**
 * 自动化服务：
 * - 增删改查：名称、prompt、每天触发时间 HH:mm、开关；
 * - 定时器每分钟检查一次到点的自动化，在同一分钟内只触发一次（lastFiredOn 去重）；
 * - 触发时在「自动化」工作区下新建对话，把 prompt 发给大模型并保存往来消息。
 */
@Service
public class ChatAutomationService {

    private static final Logger log = LoggerFactory.getLogger(ChatAutomationService.class);
    private static final Pattern TIME_PATTERN = Pattern.compile("^([01]\\d|2[0-3]):[0-5]\\d$");
    private static final int MAX_NAME_LEN = 100;
    private static final int MAX_PROMPT_LEN = 2000;
    private static final String AUTOMATION_WORKSPACE_NAME = "自动化";
    private static final DateTimeFormatter CLOCK = DateTimeFormatter.ofPattern("HH:mm");

    private final ChatAutomationRepository repo;
    private final ChatWorkspaceRepository workspaceRepo;
    private final ConversationService conversationService;
    private final ChatAppendRetry chatAppendRetry;
    private final LlmGatewayService llmGateway;

    public ChatAutomationService(ChatAutomationRepository repo, ChatWorkspaceRepository workspaceRepo,
                                 ConversationService conversationService, ChatAppendRetry chatAppendRetry,
                                 LlmGatewayService llmGateway) {
        this.repo = repo;
        this.workspaceRepo = workspaceRepo;
        this.conversationService = conversationService;
        this.chatAppendRetry = chatAppendRetry;
        this.llmGateway = llmGateway;
    }

    public List<ChatAutomation> list() {
        return repo.findAllByOrderByRunTimeAscIdAsc();
    }

    @Transactional
    public ChatAutomation create(String name, String prompt, String runTime, Boolean enabled) {
        String n = validateName(name);
        String p = validatePrompt(prompt);
        String t = validateTime(runTime);
        if (repo.existsByNameIgnoreCase(n)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "自动化名称已存在");
        }
        ChatAutomation a = new ChatAutomation();
        a.setName(n);
        a.setPrompt(p);
        a.setRunTime(t);
        a.setEnabled(enabled == null || enabled);
        ChatAutomation saved = repo.save(a);
        log.info("新建自动化 id={} name={} time={} enabled={}", saved.getId(), n, t, saved.isEnabled());
        return saved;
    }

    @Transactional
    public ChatAutomation update(Long id, String name, String prompt, String runTime, Boolean enabled) {
        ChatAutomation a = require(id);
        if (name != null) {
            String n = validateName(name);
            if (!a.getName().equalsIgnoreCase(n) && repo.existsByNameIgnoreCaseAndIdNot(n, id)) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "自动化名称已存在");
            }
            a.setName(n);
        }
        if (prompt != null) a.setPrompt(validatePrompt(prompt));
        if (runTime != null) a.setRunTime(validateTime(runTime));
        if (enabled != null) a.setEnabled(enabled);
        ChatAutomation saved = repo.save(a);
        log.info("更新自动化 id={} name={} time={} enabled={}", id, saved.getName(), saved.getRunTime(), saved.isEnabled());
        return saved;
    }

    @Transactional
    public void delete(Long id) {
        require(id);
        repo.deleteById(id);
        log.info("删除自动化 id={}", id);
    }

    public ChatAutomation require(Long id) {
        if (id == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "自动化 id 不能为空");
        }
        return repo.findById(id)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "自动化不存在"));
    }

    @Scheduled(fixedDelay = 30_000, initialDelay = 20_000)
    public void tick() {
        fireIfDue(LocalTime.now(), LocalDate.now());
    }

    /** 供测试与调度复用：到点且今天未触发过的自动化执行一次 */
    public void fireIfDue(LocalTime now, LocalDate today) {
        String hhmm = now.format(CLOCK);
        List<ChatAutomation> due = repo.findByEnabledTrueAndRunTime(hhmm);
        if (due == null || due.isEmpty()) return;
        for (ChatAutomation a : due) {
            try {
                if (today.equals(a.getLastFiredOn())) continue;
                // 先占坑：即使 LLM 调用失败，同一天也不再重复刷屏；等待下一次编辑/次日
                a.setLastFiredOn(today);
                repo.save(a);
                fire(a);
            } catch (Exception e) {
                log.error("自动化执行失败 id={} name={}：{}", a.getId(), a.getName(), e.toString(), e);
            }
        }
    }

    private void fire(ChatAutomation a) {
        ChatWorkspace ws = workspaceRepo.findAllByOrderByUpdatedAtDescIdDesc().stream()
                .filter(w -> AUTOMATION_WORKSPACE_NAME.equals(w.getName()))
                .findFirst()
                .orElseGet(() -> workspaceRepo.save(new ChatWorkspace(AUTOMATION_WORKSPACE_NAME)));
        ChatConversation c = conversationService.createConversation(ws.getId(),
                a.getName() + " " + a.getRunTime());
        chatAppendRetry.appendToConversationWithRetry(c.getId(), ChatMode.WORK, "user", a.getPrompt(), null, null);
        String reply;
        try {
            reply = llmGateway.chat(a.getPrompt(), ChatMode.WORK, "").reply();
        } catch (Exception e) {
            log.error("自动化调用模型失败 id={}：{}", a.getId(), e.toString(), e);
            reply = "自动化调用模型失败，请稍后在设置里检查文本模型配置后重试。";
        }
        chatAppendRetry.appendToConversationWithRetry(c.getId(), ChatMode.WORK, "assistant", reply, null, null);
        log.info("自动化已触发 id={} conversationId={}", a.getId(), c.getId());
    }

    static String validateName(String name) {
        if (name == null || name.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "自动化名称不能为空");
        }
        String n = name.trim();
        if (n.length() > MAX_NAME_LEN) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "自动化名称不能超过 " + MAX_NAME_LEN + " 个字符");
        }
        return n;
    }

    static String validatePrompt(String prompt) {
        if (prompt == null || prompt.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "自动化内容不能为空");
        }
        String p = prompt.trim();
        if (p.length() > MAX_PROMPT_LEN) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "自动化内容不能超过 " + MAX_PROMPT_LEN + " 个字符");
        }
        return p;
    }

    static String validateTime(String time) {
        if (time == null || time.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "执行时间不能为空");
        }
        String t = time.trim();
        if (!TIME_PATTERN.matcher(t).matches()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "执行时间格式应为 HH:mm（24 小时制）");
        }
        return t;
    }
}
