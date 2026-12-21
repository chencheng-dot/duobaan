package org.example.duobaan.repository;

import java.util.List;

import org.example.duobaan.model.ChatConversation;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

@Repository
public interface ChatConversationRepository extends JpaRepository<ChatConversation, Long> {

    List<ChatConversation> findByWorkspaceIdOrderByUpdatedAtDescIdDesc(Long workspaceId);

    List<ChatConversation> findByWorkspaceIdAndArchivedOrderByUpdatedAtDescIdDesc(Long workspaceId, boolean archived);

    long countByWorkspaceId(Long workspaceId);

    void deleteByWorkspaceId(Long workspaceId);
}
