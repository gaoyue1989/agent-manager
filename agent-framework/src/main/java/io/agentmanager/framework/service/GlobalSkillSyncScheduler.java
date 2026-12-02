package io.agentmanager.framework.service;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(prefix = "agent.skills.storage", name = "type", havingValue = "s3")
public class GlobalSkillSyncScheduler {

    private final S3SkillSyncService syncService;

    public GlobalSkillSyncScheduler(S3SkillSyncService syncService) {
        this.syncService = syncService;
    }

    @Scheduled(fixedDelayString = "${agent.skills.storage.sync-interval-ms:5000}")
    public void poll() {
        syncService.pollAndSync();
    }
}
