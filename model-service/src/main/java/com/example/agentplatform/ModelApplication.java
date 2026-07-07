package com.example.agentplatform;

import com.example.agentplatform.common.auth.CurrentUser;
import com.example.agentplatform.common.auth.CurrentUserContext;
import com.example.agentplatform.common.web.ApiResponse;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@SpringBootApplication(scanBasePackages = "com.example.agentplatform")
public class ModelApplication {
    public static void main(String[] args) {
        SpringApplication.run(ModelApplication.class, args);
    }
}

@RestController
@RequestMapping("/api/models")
class ModelController {
    private final List<ModelProfile> models = List.of(
            new ModelProfile("deepseek", "llm", "daily-chat", true),
            new ModelProfile("deepseek", "llm", "reasoning", true),
            new ModelProfile("qwen3.6-plus", "llm", "fallback-chat", true),
            new ModelProfile("bge-m3", "embedding", "rag", true),
            new ModelProfile("sdxl", "image", "text-to-image", false)
    );

    @GetMapping
    ApiResponse<List<ModelProfile>> list() {
        return ApiResponse.success(modelsFor(CurrentUserContext.requireCurrentUser()));
    }

    @PostMapping("/route")
    ApiResponse<ModelProfile> route(@RequestBody RouteRequest request) {
        List<ModelProfile> visibleModels = modelsFor(CurrentUserContext.requireCurrentUser());
        String scene = request == null || request.scene() == null ? "" : request.scene();
        return ApiResponse.success(visibleModels.stream()
                .filter(model -> model.scene().equalsIgnoreCase(scene))
                .findFirst()
                .orElse(visibleModels.get(0)));
    }

    private List<ModelProfile> modelsFor(CurrentUser currentUser) {
        if (currentUser.isAdmin()) {
            return models;
        }
        return models;
    }
}

record ModelProfile(String name, String type, String scene, boolean enabled) {
}

record RouteRequest(String scene) {
}
