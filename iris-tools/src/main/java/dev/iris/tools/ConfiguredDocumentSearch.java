package dev.iris.tools;

import com.fasterxml.jackson.databind.JsonNode;
import dev.iris.api.*;
import dev.iris.spi.ToolExecutor;
import java.util.Locale;

/** Small declarative keyword index for examples. Business vocabulary and filters live in config. */
public final class ConfiguredDocumentSearch implements ToolExecutor {
  public String name() {
    return "knowledge";
  }

  public boolean sandboxSafe() {
    return true;
  }

  public JsonNode execute(JsonNode arguments, Context context) {
    String query = Json.required(arguments, "query").toLowerCase(Locale.ROOT);
    var parameters = context.configuration().path("parameters");
    var found = Json.arr();
    for (var document : parameters.path("documents")) {
      boolean matches = true;
      for (var field : parameters.path("filter_fields"))
        if (document.hasNonNull(field.asText())
            && (!arguments.hasNonNull(field.asText())
                || !arguments.path(field.asText()).equals(document.path(field.asText()))))
          matches = false;
      if (!matches) continue;
      boolean relevant = false;
      for (var term : document.path("search_terms"))
        if (!term.asText().isBlank() && query.contains(term.asText().toLowerCase(Locale.ROOT)))
          relevant = true;
      if (relevant) {
        var result = (com.fasterxml.jackson.databind.node.ObjectNode) document.deepCopy();
        result.remove("search_terms");
        found.add(result);
      }
    }
    return Json.obj(
        "documents",
        found,
        "matched",
        !found.isEmpty(),
        "query",
        arguments.path("query"),
        "coverage",
        parameters.path("coverage"));
  }
}
