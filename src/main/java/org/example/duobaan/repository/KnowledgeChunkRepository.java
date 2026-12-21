package org.example.duobaan.repository;

import java.util.List;

import org.example.duobaan.model.KnowledgeChunk;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

@Repository
public interface KnowledgeChunkRepository extends JpaRepository<KnowledgeChunk, Long> {

    List<KnowledgeChunk> findByKbIdOrderByChunkIndexAsc(Long kbId);

    long countByKbId(Long kbId);

    long deleteByKbId(Long kbId);

    /** 当前知识库最大 chunk_index；新分块从 max+1 开始追加，避免删过分块后 count 与下标冲突 */
    @Query("SELECT MAX(c.chunkIndex) FROM KnowledgeChunk c WHERE c.kbId = :kbId")
    Integer findMaxChunkIndexByKbId(@Param("kbId") Long kbId);
}