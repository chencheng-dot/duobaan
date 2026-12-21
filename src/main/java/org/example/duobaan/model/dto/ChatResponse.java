package org.example.duobaan.model.dto;

import java.util.List;

/**
 * 对话回复：回答正文 + 是否降级 + 本轮 RAG 引用的知识库来源（无 RAG 时为空列表）。
 */
public record ChatResponse(String reply, boolean degraded, List<RetrievedChunk> sources) {
    public ChatResponse {
        sources = sources == null ? List.of() : List.copyOf(sources);
    }

    /** 兼容旧调用：不带来源 */
    public ChatResponse(String reply, boolean degraded) {
        this(reply, degraded, List.of());
    }
}
