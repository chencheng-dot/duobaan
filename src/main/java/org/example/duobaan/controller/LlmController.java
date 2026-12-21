package org.example.duobaan.controller;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;

import org.example.duobaan.model.ChatMode;
import org.example.duobaan.model.ChatMessage;
import org.example.duobaan.model.TaskGroup;
import org.example.duobaan.model.dto.ChatAttachment;
import org.example.duobaan.model.dto.ChatRequest;
import org.example.duobaan.model.dto.ChatResponse;
import org.example.duobaan.model.dto.LlmChat;
import org.example.duobaan.model.dto.ParseTasksRequest;
import org.example.duobaan.model.dto.ParsedTask;
import org.example.duobaan.model.dto.RetrievedChunk;
import org.example.duobaan.service.ChatAppendRetry;
import org.example.duobaan.service.ChatService;
import org.example.duobaan.service.ConversationService;
import org.example.duobaan.service.KnowledgeService;
import org.example.duobaan.service.LlmGatewayService;
import org.example.duobaan.service.TaskService;
import org.example.duobaan.service.WeatherService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import tools.jackson.databind.ObjectMapper;

/**
 * 大模型对话接口：
 * - /chat：非流式对话（兼容旧调用，带 sources 返回）
 * - /chat/stream：流式对话（SSE，delta / sources / done / error 事件）
 * - /parse-tasks：自然语言指令拆单
 * - /history：拉取某 mode 下最近 N 条历史（含来源 JSON）
 *
 * <p>安全与边界：
 * <ul>
 *   <li>message 入口校验非空、长度上限，非法直接 400；</li>
 *   <li>历史消息（最近 6 轮）进入上下文，按 user/assistant 白名单 + 字符预算过滤；</li>
 *   <li>RAG、天气、任务摘要等慢操作放到 SSE 异步线程，不阻塞 servlet 线程；</li>
 *   <li>流式错误以 error 事件下发，不写入助手正文；</li>
 *   <li>来源以 JSON 列保存在助手消息上，供前端渲染引用/来源面板。</li>
 * </ul>
 */
@RestController
@RequestMapping("/api/llm")
public class LlmController {

    private static final Logger log = LoggerFactory.getLogger(LlmController.class);
    private static final long SSE_TIMEOUT_MS = 5 * 60 * 1000L;
    /** 对话消息最大字符数（入口校验，防超长输入打爆上游/费用） */
    static final int MAX_MESSAGE_LEN = 4000;
    /** 进入模型上下文的历史条数（6 轮） */
    private static final int HISTORY_FOR_LLM = 12;
    /** 单次消息最多附件数 */
    static final int MAX_ATTACHMENTS = 6;
    /** 图片 dataURL 最大字符数（≈5MB 原图 base64） */
    static final int MAX_IMAGE_DATA_URL_LEN = 7_000_000;
    /** 单个文本文件附件最大字符数 */
    static final int MAX_FILE_TEXT_LEN = 200_000;
    /** 语音转写文本最大字符数 */
    static final int MAX_AUDIO_TEXT_LEN = 20_000;

    private final LlmGatewayService llmGateway;
    private final WeatherService weatherService;
    private final TaskService taskService;
    private final ChatService chatService;
    private final ChatAppendRetry chatAppendRetry;
    private final KnowledgeService knowledgeService;
    private final ConversationService conversationService;
    private final ExecutorService sseExecutor;
    private final ObjectMapper objectMapper;

    public LlmController(LlmGatewayService llmGateway, WeatherService weatherService,
                         TaskService taskService, ChatService chatService,
                         ChatAppendRetry chatAppendRetry,
                         KnowledgeService knowledgeService,
                         ConversationService conversationService,
                         @Qualifier("sseExecutor") ExecutorService sseExecutor,
                         ObjectMapper objectMapper) {
        this.llmGateway = llmGateway;
        this.weatherService = weatherService;
        this.taskService = taskService;
        this.chatService = chatService;
        this.chatAppendRetry = chatAppendRetry;
        this.knowledgeService = knowledgeService;
        this.conversationService = conversationService;
        this.sseExecutor = sseExecutor;
        this.objectMapper = objectMapper;
    }

    /** 获取某 mode 下对话历史，按时间正序返回（含 sources JSON 字段） */
    @GetMapping("/history")
    public List<ChatMessage> history(
            @RequestParam(defaultValue = "WORK") String mode,
            @RequestParam(defaultValue = "50") int limit) {
        ChatMode m = parseMode(mode);
        return chatService.getHistory(m, limit);
    }

    /** 非流式对话（兼容）— 两边都入库，返回 sources */
    @PostMapping("/chat")
    public ChatResponse chat(@RequestBody ChatRequest req) {
        if (req == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请求体不能为空");
        }
        ChatMode mode = req.mode() != null ? req.mode() : ChatMode.WORK;
        Long conversationId = resolveConversationId(req.conversationId());
        List<ChatAttachment> attachments = validateAttachments(req.attachments());
        String userMsg = validateMessage(req.message(), attachments);
        List<LlmChat.Message> history = loadHistory(mode, conversationId);
        String unsupported = unsupportedAttachmentHint(attachments);
        ContextResult ctx = buildContext(userMsg);

        persistUser(mode, conversationId, userMsg, attachmentsMetaJson(attachments));
        String reply;
        boolean degraded;
        if (unsupported != null) {
            reply = unsupported;
            degraded = true;
        } else {
            ChatResponse resp = llmGateway.chat(userMsg, mode, ctx.context(), history, attachments);
            reply = resp.reply();
            degraded = resp.degraded();
        }
        String sourcesJson = sourcesJson(ctx.sources());
        persistAssistant(mode, conversationId, reply, sourcesJson);
        return new ChatResponse(reply, degraded, ctx.sources());
    }

    /**
     * 流式对话：SSE 事件 delta / sources / done / error。
     * RAG、天气、任务摘要都在异步线程执行，避免在 servlet 线程同步阻塞。
     */
    @PostMapping("/chat/stream")
    public SseEmitter chatStream(@RequestBody ChatRequest req) {
        if (req == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请求体不能为空");
        }
        ChatMode mode = req.mode() != null ? req.mode() : ChatMode.WORK;
        Long conversationId = resolveConversationId(req.conversationId());
        List<ChatAttachment> attachments = validateAttachments(req.attachments());
        String userMsg = validateMessage(req.message(), attachments);
        List<LlmChat.Message> history = loadHistory(mode, conversationId);
        String unsupported = unsupportedAttachmentHint(attachments);

        // 用户消息先入库（历史在入库前已读取，不会重复带上当前消息）
        persistUser(mode, conversationId, userMsg, attachmentsMetaJson(attachments));

        SseEmitter emitter = new SseEmitter(SSE_TIMEOUT_MS);
        StringBuilder assistantReply = new StringBuilder();
        AtomicBoolean closed = new AtomicBoolean(false);
        emitter.onCompletion(() -> closed.set(true));
        emitter.onTimeout(() -> { closed.set(true); emitter.complete(); });
        emitter.onError(e -> closed.set(true));

        try {
            sseExecutor.execute(() -> {
                List<RetrievedChunk> ctxSources = List.of();
                try {
                    ContextResult ctx = buildContext(userMsg);
                    ctxSources = ctx.sources();
                    if (!ctx.sources().isEmpty() && !closed.get()) {
                        sendEvent(emitter, "sources", sourcesJson(ctx.sources()), closed);
                    }
                    String capturedRag = ctx.context();
                    String capturedSources = sourcesJson(ctx.sources());
                    if (unsupported != null) {
                        assistantReply.append(unsupported);
                        if (!closed.get()) {
                            sendEvent(emitter, "delta", unsupported, closed);
                        }
                    } else {
                        llmGateway.chatStream(userMsg, mode, capturedRag, history, attachments, closed::get, chunk -> {
                            if (chunk != null) assistantReply.append(chunk);
                            if (closed.get()) return;
                            try {
                                emitter.send(SseEmitter.event().name("delta").data(chunk == null ? "" : chunk));
                            } catch (Exception e) {
                                closed.set(true);
                            }
                        });
                    }
                    String reply = assistantReply.toString();
                    // 客户端中途停止且没有产出内容时不写入空助手消息，避免历史污染
                    if (!reply.isBlank()) {
                        persistAssistant(mode, conversationId, reply, capturedSources);
                    }
                    if (!closed.get()) {
                        sendEvent(emitter, "done", "", closed);
                        emitter.complete();
                    }
                } catch (Exception e) {
                    log.error("SSE 流式对话失败 mode={}", mode, e);
                    String friendly = e.getMessage() != null && e.getMessage().startsWith("❌")
                            ? e.getMessage()
                            : LlmGatewayService.friendlyTransportError(e.getMessage());
                    // 已生成的部分仍保留（带上来源）；错误文本只发 error 事件，不混入助手正文
                    if (assistantReply.length() > 0) {
                        persistAssistant(mode, conversationId,
                                assistantReply.toString(), sourcesJson(ctxSources));
                    }
                    if (!closed.get()) {
                        sendEvent(emitter, "error", friendly, closed);
                        emitter.complete();
                    }
                }
            });
        } catch (RejectedExecutionException e) {
            emitter.completeWithError(new IllegalStateException("当前流式会话过多，请稍后重试"));
        }
        return emitter;
    }

    /** 校验并返回会话 id：null 走旧版按 mode 共享历史；非空则确认对话存在 */
    private Long resolveConversationId(Long conversationId) {
        if (conversationId == null) return null;
        if (conversationId <= 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "对话 id 不合法");
        }
        conversationService.requireConversation(conversationId);
        return conversationId;
    }

    /** 入口校验附件：类型、名称、内容大小上限；非法直接 400 */
    static List<ChatAttachment> validateAttachments(List<ChatAttachment> attachments) {
        if (attachments == null || attachments.isEmpty()) return List.of();
        if (attachments.size() > MAX_ATTACHMENTS) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "一次最多发送 " + MAX_ATTACHMENTS + " 个附件");
        }
        List<ChatAttachment> out = new ArrayList<>(attachments.size());
        for (ChatAttachment a : attachments) {
            if (a == null) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "附件不能为空");
            }
            String kind = a.kind() == null ? "" : a.kind().trim().toUpperCase();
            if (!kind.equals("IMAGE") && !kind.equals("FILE") && !kind.equals("AUDIO")) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "不支持的附件类型：" + a.kind());
            }
            String name = a.name() == null ? "" : a.name().trim();
            if (name.isEmpty() || name.length() > 200) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "附件名称不能为空且不能超过 200 字符");
            }
            String content = a.content();
            if (content == null || content.isBlank()) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "附件内容不能为空：" + name);
            }
            String mime = a.mime() == null ? "" : a.mime().trim();
            if (mime.length() > 100) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "附件类型标识过长");
            }
            if (kind.equals("IMAGE")) {
                if (!content.startsWith("data:image/")) {
                    throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "图片附件格式不正确：" + name);
                }
                if (content.length() > MAX_IMAGE_DATA_URL_LEN) {
                    throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "图片过大（上限约 5MB）：" + name);
                }
            } else if (kind.equals("FILE")) {
                if (content.length() > MAX_FILE_TEXT_LEN) {
                    throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "文件内容过长（上限 " + MAX_FILE_TEXT_LEN + " 字符）：" + name);
                }
            } else {
                if (content.length() > MAX_AUDIO_TEXT_LEN) {
                    throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "语音转写内容过长：" + name);
                }
            }
            out.add(new ChatAttachment(kind, name, mime, content));
        }
        return out;
    }

    /** 模型能力提示：图片附件需要支持视觉输入的文本模型；文件/语音转写走文本能力 */
    private String unsupportedAttachmentHint(List<ChatAttachment> attachments) {
        if (attachments == null || attachments.isEmpty()) return null;
        boolean hasImage = attachments.stream().anyMatch(a -> "IMAGE".equals(a.kind()));
        if (!hasImage) return null;
        if (!llmGateway.isTextModelConfigured()) return null; // 交给网关输出「还没配置文本模型」提示
        if (llmGateway.supportsVision()) return null;
        String model = llmGateway.activeModelName();
        return "当前文本模型「" + (model.isBlank() ? "未命名" : model)
                + "」不支持图片输入哦～ 请到「设置 → AI 模型」换一个支持视觉的多模态文本模型，或去掉图片后再发送。";
    }

    /** 仅保存附件元数据（kind/name/mime），不保存 base64 与全文 */
    private String attachmentsMetaJson(List<ChatAttachment> attachments) {
        if (attachments == null || attachments.isEmpty()) return null;
        try {
            List<Map<String, String>> meta = new ArrayList<>();
            for (ChatAttachment a : attachments) {
                Map<String, String> m = new HashMap<>();
                m.put("kind", a.kind());
                m.put("name", a.name());
                m.put("mime", a.mime() == null ? "" : a.mime());
                meta.add(m);
            }
            return objectMapper.writeValueAsString(meta);
        } catch (Exception e) {
            log.warn("序列化附件元数据失败：{}", e.toString());
            return null;
        }
    }

    private List<LlmChat.Message> loadHistory(ChatMode mode, Long conversationId) {
        if (conversationId == null) return loadHistoryForLlm(mode);
        try {
            List<ChatMessage> list = chatService.getConversationHistory(conversationId, HISTORY_FOR_LLM);
            List<LlmChat.Message> out = new ArrayList<>();
            if (list == null) return out;
            for (ChatMessage m : list) {
                if (m == null || m.getRole() == null || m.getContent() == null || m.getContent().isBlank()) continue;
                String role = m.getRole().trim().toLowerCase();
                if (role.equals("user") || role.equals("assistant")) {
                    out.add(new LlmChat.Message(role, m.getContent()));
                }
            }
            return out;
        } catch (Exception e) {
            log.warn("加载会话历史失败，本轮不带历史 conversationId={}：{}", conversationId, e.toString(), e);
            return List.of();
        }
    }

    private void persistUser(ChatMode mode, Long conversationId, String userMsg, String attachmentsJson) {
        if (conversationId == null) {
            chatAppendRetry.appendAndTrimWithRetry(mode, "user", userMsg);
        } else {
            chatAppendRetry.appendToConversationWithRetry(conversationId, mode, "user", userMsg, null, attachmentsJson);
            try {
                conversationService.touchConversation(conversationId, userMsg);
            } catch (Exception e) {
                log.warn("更新会话标题失败 conversationId={}：{}", conversationId, e.toString());
            }
        }
    }

    private void persistAssistant(ChatMode mode, Long conversationId, String reply, String sourcesJson) {
        if (conversationId == null) {
            chatAppendRetry.appendAndTrimWithRetry(mode, "assistant", reply, sourcesJson);
        } else {
            chatAppendRetry.appendToConversationWithRetry(conversationId, mode, "assistant", reply, sourcesJson, null);
            try {
                conversationService.touchConversation(conversationId, null);
            } catch (Exception e) {
                log.warn("更新会话时间失败 conversationId={}：{}", conversationId, e.toString());
            }
        }
    }

    private void sendEvent(SseEmitter emitter, String name, String data, AtomicBoolean closed) {
        if (closed.get()) return;
        try {
            emitter.send(SseEmitter.event().name(name).data(data));
        } catch (Exception e) {
            log.debug("SSE 发送事件失败（客户端可能已断开）event={}：{}", name, e.toString());
            closed.set(true);
        }
    }

    /** 拆单：把自然语言指令拆成任务列表（结构化） */
    @PostMapping("/parse-tasks")
    public List<ParsedTask> parseTasks(@RequestBody ParseTasksRequest req) {
        if (req == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请求体不能为空");
        }
        String message = validateMessage(req.message());
        TaskGroup defaultGroup = TaskGroup.TODAY;
        if (req.group() != null && !req.group().isBlank()) {
            try {
                defaultGroup = TaskGroup.valueOf(req.group().trim().toUpperCase());
            } catch (Exception ignore) {
                // 非法分组沿用默认 TODAY，不因可选字段报错
            }
        }
        return llmGateway.parseTasks(message, defaultGroup);
    }

    private ChatMode parseMode(String m) {
        if (m == null || m.isBlank()) return ChatMode.WORK;
        try {
            return ChatMode.valueOf(m.trim().toUpperCase());
        } catch (Exception ignore) {
            return ChatMode.WORK;
        }
    }

    /** 入口消息校验：非空、长度上限（避免超长输入与空消息入库/调上游） */
    static String validateMessage(String message) {
        return validateMessage(message, List.of());
    }

    /** 允许「只发附件不写文字」：有附件时 message 可为空，默认补一句「请查看附件」 */
    static String validateMessage(String message, List<ChatAttachment> attachments) {
        boolean hasAttachments = attachments != null && !attachments.isEmpty();
        if (message == null || message.isBlank()) {
            if (hasAttachments) return "请查看我发送的附件。";
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请输入对话内容");
        }
        if (message.length() > MAX_MESSAGE_LEN) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "对话内容过长（上限 " + MAX_MESSAGE_LEN + " 字符）");
        }
        return message;
    }

    /** 取最近历史（不含当前消息）转换为 LLM 消息，只保留 user/assistant 且有内容的消息 */
    private List<LlmChat.Message> loadHistoryForLlm(ChatMode mode) {
        try {
            List<ChatMessage> list = chatService.getHistory(mode, HISTORY_FOR_LLM);
            List<LlmChat.Message> out = new ArrayList<>();
            if (list == null) {
                return out;
            }
            for (ChatMessage m : list) {
                if (m == null || m.getRole() == null || m.getContent() == null || m.getContent().isBlank()) {
                    continue;
                }
                String role = m.getRole().trim().toLowerCase();
                if (role.equals("user") || role.equals("assistant")) {
                    out.add(new LlmChat.Message(role, m.getContent()));
                }
            }
            return out;
        } catch (Exception e) {
            // 历史加载失败不阻断对话，但记日志
            log.warn("加载对话历史失败，本轮不带历史：{}", e.toString(), e);
            return List.of();
        }
    }

    /** 组装上下文（天气 + 任务摘要 + RAG），返回文本与来源列表 */
    private ContextResult buildContext(String userMsg) {
        String base = "";
        try {
            base = "天气：" + weatherService.now().summary() + "\n" + taskService.contextSummary();
        } catch (Exception e) {
            log.warn("组装天气/任务上下文失败，继续对话：{}", e.toString());
        }
        String rag = null;
        List<RetrievedChunk> sources = List.of();
        if (shouldRetrieve(userMsg)) {
            KnowledgeService.RagResult r = knowledgeService.retrieveWithSources(userMsg);
            rag = r.context();
            sources = r.sources();
        }
        String context = (rag != null && !rag.isBlank()) ? base + "\n" + rag : base;
        return new ContextResult(context, sources);
    }

    /** 来源序列化：为兼容前端直接过滤敏感字段，只输出 presentation 字段 */
    private String sourcesJson(List<RetrievedChunk> sources) {
        try {
            return (sources == null || sources.isEmpty()) ? null : objectMapper.writeValueAsString(sources);
        } catch (Exception e) {
            log.warn("序列化引用来源失败：{}", e.toString());
            return null;
        }
    }

    private record ContextResult(String context, List<RetrievedChunk> sources) {
    }

    /** 是否值得做知识库检索：至少 2 个字符且含中英文/数字 */
    private static boolean shouldRetrieve(String msg) {
        if (msg == null) return false;
        String t = msg.trim();
        if (t.length() < 2) return false;
        return t.chars().anyMatch(Character::isLetterOrDigit);
    }
}
