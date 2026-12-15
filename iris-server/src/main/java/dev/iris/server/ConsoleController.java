package dev.iris.server;

import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;

@Controller
public class ConsoleController {
  @GetMapping({
    "/",
    "/console",
    "/console/",
    "/console/playground",
    "/console/runs",
    "/console/configs",
    "/console/knowledge",
    "/console/apps",
    "/console/tests",
    "/console/api",
    "/console/identity",
    "/console/chat",
    "/console/api-debug"
  })
  public String console() {
    return "forward:/console/index.html";
  }
}
