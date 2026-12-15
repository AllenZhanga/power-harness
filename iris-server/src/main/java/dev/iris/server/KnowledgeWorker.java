package dev.iris.server;

import dev.iris.knowledge.KnowledgeService;
import jakarta.annotation.PreDestroy;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Imports never occupy the scheduling thread or the Agent worker pool. */
@Component
public class KnowledgeWorker {
  private final KnowledgeService service;
  private final ExecutorService executor =
      Executors.newSingleThreadExecutor(Thread.ofVirtual().factory());
  private long nextMaintenance = System.nanoTime();
  private final AtomicBoolean active = new AtomicBoolean();

  public KnowledgeWorker(KnowledgeService service) {
    this.service = service;
  }

  @Scheduled(fixedDelay = 1000, initialDelay = 5000)
  public void tick() {
    if (!active.compareAndSet(false, true)) return;
    executor.submit(
        () -> {
          try {
            service.processNext();
            // Run maintenance on the same writer even under a continuous import backlog.
            if (System.nanoTime() - nextMaintenance >= 0) {
              nextMaintenance = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
              service.syncIndex();
              service.cleanup();
            }
          } catch (Exception e) {
            org.slf4j.LoggerFactory.getLogger(getClass())
                .error("knowledge_worker_error={}", e.getClass().getSimpleName());
          } finally {
            active.set(false);
          }
        });
  }

  @PreDestroy
  public void close() {
    executor.shutdownNow();
  }
}
