package com.example.agentplatform;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;
import org.springframework.scheduling.annotation.EnableScheduling;

import org.springframework.web.bind.annotation.*;

import java.util.*;

@SpringBootApplication(scanBasePackages = "com.example.agentplatform")
@ConfigurationPropertiesScan(basePackages = "com.example.agentplatform")
@EnableScheduling
public class RagApplication {
    public static void main(String[] args) {
        SpringApplication.run(RagApplication.class, args);
    }
}
