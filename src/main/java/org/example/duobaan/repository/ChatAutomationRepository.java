package org.example.duobaan.repository;

import java.time.LocalDate;
import java.util.List;

import org.example.duobaan.model.ChatAutomation;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

@Repository
public interface ChatAutomationRepository extends JpaRepository<ChatAutomation, Long> {

    List<ChatAutomation> findAllByOrderByRunTimeAscIdAsc();

    List<ChatAutomation> findByEnabledTrueAndRunTime(String runTime);

    boolean existsByNameIgnoreCase(String name);

    boolean existsByNameIgnoreCaseAndIdNot(String name, Long id);

    boolean existsByEnabledTrueAndRunTimeAndLastFiredOnNot(String runTime, LocalDate lastFiredOn);
}
