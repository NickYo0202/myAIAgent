package com.example.agentplatform.service.chat;

import java.time.Duration;

public record ModelStreamProperties(Provider deepSeek, Provider qwen, Duration requestTimeout) {
    public static ModelStreamProperties fromEnvironment() {
        return new ModelStreamProperties(
                new Provider(
                        "deepseek",
                        env("DEEPSEEK_BASE_URL", "https://api.deepseek.com"),
                        env("DEEPSEEK_API_KEY", ""),
                        env("DEEPSEEK_MODEL", "deepseek-chat")
                ),
                new Provider(
                        "qwen",
                        env("QWEN_BASE_URL", "https://dashscope.aliyuncs.com/compatible-mode/v1"),
                        env("QWEN_API_KEY", ""),
                        env("QWEN_MODEL", "qwen3.6-plus")
                ),
                Duration.ofSeconds(longEnv("MODEL_STREAM_TIMEOUT_SECONDS", 120))
        );
    }

    private static String env(String name, String fallback) {
        return System.getenv().getOrDefault(name, fallback).trim();
    }

    private static long longEnv(String name, long fallback) {
        try {
            return Long.parseLong(env(name, Long.toString(fallback)));
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    public record Provider(String name, String baseUrl, String apiKey, String model) {
        public boolean enabled() {
            return apiKey != null && !apiKey.isBlank();
        }

        public String endpoint() {
            String normalized = baseUrl == null ? "" : baseUrl.trim();
            if (normalized.endsWith("/")) {
                normalized = normalized.substring(0, normalized.length() - 1);
            }
            return normalized.endsWith("/v1") || normalized.contains("/compatible-mode/v1")
                    ? normalized + "/chat/completions"
                    : normalized + "/v1/chat/completions";
        }
    }
}
