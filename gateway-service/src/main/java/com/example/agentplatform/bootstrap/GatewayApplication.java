package com.example.agentplatform.bootstrap;

import com.example.agentplatform.common.web.ApiResponse;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

@SpringBootApplication(scanBasePackages = "com.example.agentplatform")
public class GatewayApplication {
    public static void main(String[] args) {
        SpringApplication.run(GatewayApplication.class, args);
    }
}

@RestController
class GatewayHealthController {
    @GetMapping("/api/health")
    ApiResponse<Map<String, String>> health() {
        return ApiResponse.success(Map.of("service", "gateway-service", "status", "UP"));
    }
}
