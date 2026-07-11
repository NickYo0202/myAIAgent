package com.example.agentplatform;

import com.example.agentplatform.common.auth.CurrentUser;
import com.example.agentplatform.common.auth.CurrentUserContext;
import com.example.agentplatform.common.web.ApiResponse;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.stereotype.Component;
import org.springframework.web.bind.annotation.*;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Instant;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;

@SpringBootApplication(scanBasePackages = "com.example.agentplatform")
public class ImageApplication {
    public static void main(String[] args) {
        SpringApplication.run(ImageApplication.class, args);
    }
}

@RestController
@RequestMapping("/api/images")
class ImageController {
    private final ImageModelClient imageModelClient;

    ImageController(ImageModelClient imageModelClient) {
        this.imageModelClient = imageModelClient;
    }

    @PostMapping("/generate")
    ApiResponse<ImageJob> generate(@RequestBody ImageRequest request) {
        CurrentUser currentUser = CurrentUserContext.requireCurrentUser();
        return imageModelClient.generate(request.prompt(), request.width(), request.height())
                .map(imageUrl -> ApiResponse.success(new ImageJob("dashscope-sync", "SUCCEEDED", request.prompt(), imageUrl, Instant.now(), currentUser.userId())))
                .orElseGet(() -> ApiResponse.failure("文生图调用失败，请检查 DASHSCOPE_API_KEY、QWEN_IMAGE_MODEL 或模型权限。"));
    }
}

record ImageRequest(String prompt, String style, int width, int height) {
}

record ImageJob(String jobId, String status, String prompt, String imageUrl, Instant createTime, String userId) {
    ImageJob(String jobId, String status, String prompt, String imageUrl, Instant createTime) {
        this(jobId, status, prompt, imageUrl, createTime, "");
    }
}

@Component
class ImageModelClient {
    private final HttpClient httpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).build();
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final String apiKey = firstNotBlank(System.getenv("DASHSCOPE_API_KEY"), System.getenv("QWEN_API_KEY"));
    private final String baseUrl = System.getenv().getOrDefault("DASHSCOPE_IMAGE_BASE_URL", "https://dashscope.aliyuncs.com/api/v1");
    private final String model = System.getenv().getOrDefault("QWEN_IMAGE_MODEL", "qwen-image-2.0-pro");

    Optional<String> generate(String prompt, int width, int height) {
        if (apiKey.isBlank() || prompt == null || prompt.isBlank()) {
            return Optional.empty();
        }
        String size = normalizeSize(width, height);
        Map<String, Object> body = Map.of(
                "model", model,
                "input", Map.of(
                        "messages", List.of(
                                Map.of(
                                        "role", "user",
                                        "content", List.of(Map.of("text", prompt))
                                )
                        )
                ),
                "parameters", Map.of(
                        "negative_prompt", "低分辨率，低画质，肢体畸形，手指畸形，画面过饱和，文字模糊，扭曲。",
                        "prompt_extend", true,
                        "watermark", false,
                        "size", size
                )
        );
        try {
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(normalizeBaseUrl(baseUrl) + "/services/aigc/multimodal-generation/generation"))
                    .timeout(Duration.ofSeconds(180))
                    .header("Content-Type", "application/json")
                    .header("Authorization", "Bearer " + apiKey)
                    .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(body)))
                    .build();
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                return Optional.empty();
            }
            Map<String, Object> payload = objectMapper.readValue(
                    response.body(),
                    new TypeReference<>() {
                    }
            );
            return extractImageUrl(payload);
        } catch (Exception ignored) {
            return Optional.empty();
        }
    }

    private Optional<String> extractImageUrl(Map<String, Object> payload) {
        Object output = payload.get("output");
        if (!(output instanceof Map<?, ?> outputMap)) {
            return Optional.empty();
        }
        Object choices = outputMap.get("choices");
        if (!(choices instanceof List<?> choiceList) || choiceList.isEmpty() || !(choiceList.get(0) instanceof Map<?, ?> firstChoice)) {
            return Optional.empty();
        }
        Object message = firstChoice.get("message");
        if (!(message instanceof Map<?, ?> messageMap)) {
            return Optional.empty();
        }
        Object content = messageMap.get("content");
        if (!(content instanceof List<?> contentList)) {
            return Optional.empty();
        }
        return contentList.stream()
                .filter(Map.class::isInstance)
                .map(Map.class::cast)
                .map(item -> item.get("image"))
                .filter(String.class::isInstance)
                .map(String.class::cast)
                .findFirst();
    }

    private String normalizeSize(int width, int height) {
        int safeWidth = width > 0 ? width : 1328;
        int safeHeight = height > 0 ? height : 1328;
        return safeWidth + "*" + safeHeight;
    }

    private String normalizeBaseUrl(String value) {
        return value.endsWith("/") ? value.substring(0, value.length() - 1) : value;
    }

    private static String firstNotBlank(String first, String second) {
        if (first != null && !first.isBlank()) {
            return first.trim();
        }
        return second == null ? "" : second.trim();
    }
}
