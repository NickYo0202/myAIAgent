package com.example.agentplatform;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication(scanBasePackages = "com.example.agentplatform")
public class PromptApplication {
    public static void main(String[] args) {
        SpringApplication.run(PromptApplication.class, args);
    }
}
