package org.example.duobaan.repository;

import java.util.List;

import org.example.duobaan.model.ChatWorkspace;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

@Repository
public interface ChatWorkspaceRepository extends JpaRepository<ChatWorkspace, Long> {

    List<ChatWorkspace> findAllByOrderByUpdatedAtDescIdDesc();

    boolean existsByNameIgnoreCase(String name);
}
