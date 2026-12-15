package dev.iris.server;

import dev.iris.knowledge.*;
import dev.iris.modeladapters.RetrievalModels;
import dev.iris.spi.*;
import dev.iris.storagejdbc.Database;
import java.nio.file.Path;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.*;

@Configuration
public class KnowledgeConfiguration {
  @Bean
  RetrievalModels retrievalModels(Secrets secrets, ModelQuota meter) {
    return new RetrievalModels(secrets, meter);
  }

  @Bean
  @ConditionalOnMissingBean(KnowledgeIndex.class)
  KnowledgeIndex knowledgeIndex(
      @Value("${IRIS_KNOWLEDGE_INDEX_DIR:.run/knowledge-index}") String root) {
    return new LuceneKnowledgeIndex(Path.of(root));
  }

  @Bean
  KnowledgeService knowledgeService(
      Database db,
      RetrievalModels models,
      KnowledgeIndex index,
      ObjectProvider<ConfigService> configs,
      @Value("${IRIS_KNOWLEDGE_MAX_DOCUMENTS:2000}") int maxDocuments) {
    return new KnowledgeService(
        db, models, index, ref -> configs.getObject().published("model", ref), maxDocuments);
  }

  @Bean
  ToolExecutor searchKnowledge(KnowledgeService service) {
    return new KnowledgeTools(service, false);
  }

  @Bean
  ToolExecutor readKnowledge(KnowledgeService service) {
    return new KnowledgeTools(service, true);
  }
}
