package dev.iris.server;

import com.fasterxml.jackson.databind.JsonNode;
import dev.iris.spi.ToolExecutor;
import dev.iris.storagejdbc.Database;
import dev.iris.tools.ConfiguredDocumentSearch;
import dev.iris.tools.JavaToolRegistry;
import java.util.List;
import org.springframework.context.annotation.*;

@Configuration
public class ExampleJavaTools {
  @Bean
  JavaToolRegistry javaToolRegistry(List<ToolExecutor> values) {
    return new JavaToolRegistry(values);
  }

  @Bean
  ToolExecutor echoTool() {
    return new ToolExecutor() {
      public String name() {
        return "echo";
      }

      public JsonNode execute(JsonNode args, Context context) {
        return args;
      }

      public boolean sandboxSafe() {
        return true;
      }
    };
  }

  @Bean
  ToolExecutor knowledgeTool() {
    return new ConfiguredDocumentSearch();
  }

  @Bean
  ToolExecutor demoTicketTool(Database db) {
    return new DemoTicketTool(db);
  }
}
