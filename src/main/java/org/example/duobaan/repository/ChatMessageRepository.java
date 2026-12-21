package org.example.duobaan.repository;

import java.util.List;

import org.example.duobaan.model.ChatMessage;
import org.example.duobaan.model.ChatMode;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

@Repository
public interface ChatMessageRepository extends JpaRepository<ChatMessage, Long> {

    /** 取最近 limit 条（按时间倒序取 top N，调用方再反转成正序渲染） */
    List<ChatMessage> findByModeOrderByCreatedAtDescIdDesc(ChatMode mode, Pageable pageable);

    /** 旧版按 mode 的历史（不含工作区会话消息，避免和会话消息混在一起） */
    List<ChatMessage> findByModeAndConversationIdIsNullOrderByCreatedAtDescIdDesc(ChatMode mode, Pageable pageable);

    /** 某个会话最近 limit 条消息（倒序取，调用方再反转成正序） */
    List<ChatMessage> findByConversationIdOrderByCreatedAtDescIdDesc(Long conversationId, Pageable pageable);

    /** 某个会话全部消息（按时间正序，用于分支复制） */
    List<ChatMessage> findByConversationIdOrderByCreatedAtAscIdAsc(Long conversationId);

    /**
     * 取超出保留额度的行 id（第 keep+1 新及更旧），一次最多 limit 条。
     * 改为「先取 id 列表、再按主键删」后，删除退化为若干主键等值点查，不再扫任何区间。
     */
    @Query(value = """
            SELECT id FROM chat_message
            WHERE mode = :mode AND conversation_id IS NULL
            ORDER BY id DESC
            LIMIT :limit OFFSET :offset
            """, nativeQuery = true)
    List<Integer> findTrimIds(@Param("mode") String mode, @Param("offset") int offset, @Param("limit") int limit);

    @Query(value = """
            SELECT id FROM chat_message
            WHERE conversation_id = :conversationId
            ORDER BY id DESC
            LIMIT :limit OFFSET :offset
            """, nativeQuery = true)
    List<Integer> findTrimIdsByConversation(@Param("conversationId") Long conversationId,
                                            @Param("offset") int offset, @Param("limit") int limit);

    /** 只按主键删：等值点查 → 只对这几行加记录锁，不扫描新插入行所在区间（消除死锁的关键）。 */
    @Modifying
    @Query(value = "DELETE FROM chat_message WHERE id IN (:ids)", nativeQuery = true)
    int deleteByIds(@Param("ids") List<Integer> ids);

    /** 删除会话下的全部消息（会话删除/工作区删除时用） */
    @Modifying
    @Query(value = "DELETE FROM chat_message WHERE conversation_id = :conversationId", nativeQuery = true)
    int deleteByConversationId(@Param("conversationId") Long conversationId);

    /** 会话消息数（列表展示用） */
    long countByConversationId(Long conversationId);

    /** 统计旧版（未归属会话）某 mode 的消息数 */
    long countByModeAndConversationIdIsNull(ChatMode mode);

    /** 把旧版未归属会话的消息迁入某个会话（保留原时间与 id，保证顺序） */
    @Modifying
    @Query(value = "UPDATE chat_message SET conversation_id = :conversationId WHERE mode = :mode AND conversation_id IS NULL", nativeQuery = true)
    int assignLegacyMessagesToConversation(@Param("mode") String mode, @Param("conversationId") Long conversationId);
}
