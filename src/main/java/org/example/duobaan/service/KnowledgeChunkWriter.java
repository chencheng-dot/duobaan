package org.example.duobaan.service;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

import org.example.duobaan.model.KnowledgeBase;
import org.example.duobaan.model.KnowledgeChunk;
import org.example.duobaan.model.dto.KbAddResult;
import org.example.duobaan.repository.KnowledgeBaseRepository;
import org.example.duobaan.repository.KnowledgeChunkRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

/**
 * 知识库分块写入器（独立 bean，承载真正生效的事务边界）。
 *
 * <p>写入顺序固定为：分块 → 批量向量化（不占用数据库事务）→ MySQL 分块与索引在同一事务提交
 * → 事务提交后再写 Redis 向量 → 汇总真实向量数。这样：
 * <ul>
 *   <li>外部 embedding / Redis 调用不持有数据库事务与连接；</li>
 *   <li>MySQL 失败整体回滚，不留下半成品分块；</li>
 *   <li>Redis 写在提交之后，不会出现「事务回滚但 Redis 已写入孤儿向量」；</li>
 *   <li>Redis 写失败由返回值中的 vectorizedCount / hint 显式暴露为降级。</li>
 * </ul>
 */
@Service
public class KnowledgeChunkWriter {

    private static final Logger log = LoggerFactory.getLogger(KnowledgeChunkWriter.class);

    /** 单次 embedding 请求的最大段数，避免一次请求体过大/超时后整批失败 */
    static final int EMBED_BATCH_SIZE = 16;
    /** 单篇文档允许的最大分块数（防御性上限，避免超大文档/错误 chunkSize 导致内存与写入失控） */
    static final int MAX_CHUNKS_PER_DOC = 20_000;

    private final KnowledgeBaseRepository kbRepo;
    private final KnowledgeChunkRepository chunkRepo;
    private final EmbeddingService embeddingService;
    private final RedisVectorService redisVectorService;
    private final TransactionTemplate transactionTemplate;
    /** 同库写入锁：保证按「最大 chunkIndex + 1」分配下标与唯一索引之间不被并发请求打断 */
    private final ConcurrentHashMap<Long, ReentrantLock> writeLocks = new ConcurrentHashMap<>();

    public KnowledgeChunkWriter(KnowledgeBaseRepository kbRepo,
                                KnowledgeChunkRepository chunkRepo,
                                EmbeddingService embeddingService,
                                RedisVectorService redisVectorService,
                                PlatformTransactionManager txManager) {
        this.kbRepo = kbRepo;
        this.chunkRepo = chunkRepo;
        this.embeddingService = embeddingService;
        this.redisVectorService = redisVectorService;
        this.transactionTemplate = new TransactionTemplate(txManager);
    }

    /**
     * 写入一个文档。注意：这里刻意**不加** @Transactional —— embedding 与 Redis 都是外部 IO，
     * 不应包在数据库事务中；数据库写入部分由 TransactionTemplate 显式开启独立事务，
     * 提交成功后才写 Redis。
     */
    public KbAddResult addDocument(Long kbId, String text) {
        if (kbId == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "知识库 id 不能为空");
        }
        KnowledgeBase kb = kbRepo.findById(kbId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "知识库不存在 id=" + kbId));
        List<String> chunks = KnowledgeService.chunk(text, kb.getSplitStrategy(),
                kb.getChunkSize() == null ? 500 : kb.getChunkSize(),
                kb.getChunkOverlap() == null ? 50 : kb.getChunkOverlap());
        if (chunks.isEmpty()) {
            return new KbAddResult(0, 0, embeddingService.isReady(),
                    "内容为空或分块结果为空，未写入任何分块。");
        }
        if (chunks.size() > MAX_CHUNKS_PER_DOC) {
            throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE,
                    "分块数量超过上限（" + MAX_CHUNKS_PER_DOC + "），请拆分文档后再入库");
        }
        boolean embeddingReady = embeddingService.isReady();
        List<float[]> vectors = embeddingReady ? embedInBatches(chunks) : List.of();

        List<KnowledgeChunk> savedChunks = saveChunksInTransaction(kbId, chunks);
        int vectorized = 0;
        for (int i = 0; i < savedChunks.size(); i++) {
            float[] v = (vectors != null && vectors.size() > i) ? vectors.get(i) : null;
            if (v != null && redisVectorService.storeVector(kbId, savedChunks.get(i).getId(), v)) {
                vectorized++;
            }
        }
        boolean ready = embeddingReady && vectorized == savedChunks.size();
        return new KbAddResult(savedChunks.size(), vectorized, ready,
                buildHint(savedChunks.size(), vectorized, embeddingReady, embeddingService.failureSuffix()));
    }

    /** 分批调用 embedding，任何一批为空时该批对应位置为 null（不中断其余批次） */
    private List<float[]> embedInBatches(List<String> chunks) {
        List<float[]> vectors = new ArrayList<>(chunks.size());
        for (int start = 0; start < chunks.size(); start += EMBED_BATCH_SIZE) {
            int end = Math.min(start + EMBED_BATCH_SIZE, chunks.size());
            List<String> batchTexts = chunks.subList(start, end);
            List<float[]> batch = embeddingService.embed(batchTexts);
            for (int i = 0; i < batchTexts.size(); i++) {
                float[] v = (batch != null && batch.size() > i) ? batch.get(i) : null;
                vectors.add(v);
            }
        }
        return vectors;
    }

    /** MySQL 分块写入：独立事务，从当前最大 chunkIndex 之后追加，避免 count 被删除后产生重复下标 */
    private List<KnowledgeChunk> saveChunksInTransaction(Long kbId, List<String> chunks) {
        ReentrantLock lock = writeLocks.computeIfAbsent(kbId, k -> new ReentrantLock());
        lock.lock();
        try {
            List<KnowledgeChunk> saved = transactionTemplate.execute(status -> {
                Integer maxIndex = chunkRepo.findMaxChunkIndexByKbId(kbId);
                int startIndex = (maxIndex == null ? 0 : maxIndex + 1);
                List<KnowledgeChunk> entities = new ArrayList<>(chunks.size());
                int offset = 0;
                for (String c : chunks) {
                    if (c == null || c.isBlank()) continue;
                    KnowledgeChunk kc = new KnowledgeChunk();
                    kc.setKbId(kbId);
                    kc.setContent(c);
                    kc.setChunkIndex(startIndex + offset++);
                    kc.setCreatedAt(LocalDateTime.now());
                    kc.setEmbedding(null);
                    entities.add(kc);
                }
                return chunkRepo.saveAll(entities);
            });
            return saved == null ? List.of() : saved;
        } catch (DataIntegrityViolationException e) {
            // 多实例部署时进程内锁无法覆盖：唯一索引兜底，把冲突翻译成可读的 409
            log.warn("写入知识库 {} 分块时下标冲突（可能为并发写入）：{}", kbId, e.toString());
            throw new ResponseStatusException(HttpStatus.CONFLICT, "该知识库正在被其他请求写入，请稍后重试。");
        } finally {
            lock.unlock();
        }
    }

    /**
     * 生成入库结果的降级说明（包级可见，便于不启动 Spring 的单元测试）。
     *
     * @param saved          本次写入的分块数
     * @param vectorized     本次成功写入的向量数
     * @param embeddingReady 是否配置了向量化模型
     * @param failureSuffix  {@link EmbeddingService#failureSuffix()} 的结果
     * @return 需要展示的说明；全部正常时为 {@code null}
     */
    static String buildHint(int saved, int vectorized, boolean embeddingReady, String failureSuffix) {
        if (saved <= 0) {
            return null;
        }
        if (!embeddingReady) {
            return "分块已入库，但尚未配置向量化模型，检索暂不可用："
                    + "请到「设置 → AI 模型」添加一个向量化模型并填好 API Key，再点「重建向量」。";
        }
        if (vectorized <= 0) {
            return "分块已入库，但向量化全部失败，检索暂不可用；"
                    + safeSuffix(failureSuffix) + " 请修复后点「重建向量」。";
        }
        if (vectorized < saved) {
            return "仅 " + vectorized + "/" + saved + " 个分块向量化成功，其余分块暂不可检索；"
                    + safeSuffix(failureSuffix);
        }
        return null;
    }

    private static String safeSuffix(String failureSuffix) {
        return (failureSuffix == null || failureSuffix.isBlank()) ? "" : failureSuffix;
    }
}
