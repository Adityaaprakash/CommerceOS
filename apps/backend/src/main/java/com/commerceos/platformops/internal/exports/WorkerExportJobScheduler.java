package com.commerceos.platformops.internal.exports;

import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Headless worker-profile scheduler polling asynchronous merchant CSV export jobs without running
 * inside {@code api} web JVMs.
 */
@Component
@Profile("worker")
@ConditionalOnProperty(prefix = "commerceos.worker", name = "scheduling-enabled", havingValue = "true")
public class WorkerExportJobScheduler {

    private static final Logger LOG = LoggerFactory.getLogger(WorkerExportJobScheduler.class);

    private final ExportJobProcessor processor;

    public WorkerExportJobScheduler(ExportJobProcessor processor) {
        this.processor = Objects.requireNonNull(processor, "processor must not be null");
    }

    @Scheduled(fixedDelayString = "${commerceos.exports.poll-delay-ms:5000}")
    public void pollExportJobs() {
        try {
            processor.runBoundedCycle();
        } catch (RuntimeException ex) {
            LOG.warn("Scheduled export job cycle failed: {}", ex.getClass().getSimpleName());
        }
    }
}
