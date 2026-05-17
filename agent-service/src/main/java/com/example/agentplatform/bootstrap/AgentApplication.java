package com.example.agentplatform.bootstrap;

import com.example.agentplatform.common.web.ApiResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.Map;

@SpringBootApplication(scanBasePackages = "com.example.agentplatform")
public class AgentApplication {
    public static void main(String[] args) {
        SpringApplication.run(AgentApplication.class, args);
    }
}

@RestController
@RequestMapping("/api/agents")
class AgentController {
    private final WebClient webClient;

    AgentController(@Value("${python.agent.base-url:http://localhost:8100}") String pythonAgentBaseUrl) {
        this.webClient = WebClient.builder().baseUrl(pythonAgentBaseUrl).build();
    }

    @PostMapping("/execute")
    Mono<ApiResponse<Map>> execute(@RequestBody AgentRunRequest request) {
        return webClient.post()
                .uri("/agent/execute")
                .bodyValue(request)
                .retrieve()
                .bodyToMono(Map.class)
                .map(ApiResponse::success);
    }

    @GetMapping("/tools")
    ApiResponse<List<ToolDefinition>> tools() {
        return ApiResponse.success(List.of(
                new ToolDefinition("weather", "查询天气", "/tools/weather", "POST"),
                new ToolDefinition("calculator", "执行安全数学计算", "/tools/calculator", "POST"),
                new ToolDefinition("knowledge_search", "查询企业知识库", "/tools/knowledge-search", "POST")
        ));
    }
}

record AgentRunRequest(String input, String mode, Map<String, Object> context) {
}

record ToolDefinition(String name, String description, String api, String method) {
}
