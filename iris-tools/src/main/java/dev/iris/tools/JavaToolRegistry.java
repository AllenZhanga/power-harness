package dev.iris.tools;

import dev.iris.api.Failure;
import dev.iris.spi.ToolExecutor;
import java.util.*;

public final class JavaToolRegistry {
  private final Map<String, ToolExecutor> executors;

  public JavaToolRegistry(Collection<ToolExecutor> values) {
    Map<String, ToolExecutor> map = new HashMap<>();
    for (var executor : values)
      if (map.putIfAbsent(executor.name(), executor) != null)
        throw new IllegalArgumentException("Duplicate Java executor: " + executor.name());
    executors = Map.copyOf(map);
  }

  public ToolExecutor get(String name) {
    var executor = executors.get(name);
    if (executor == null) throw new Failure(422, "TOOL_HANDLER_UNKNOWN", "未注册 Java 执行器：" + name);
    return executor;
  }

  public Set<String> names() {
    return executors.keySet();
  }
}
