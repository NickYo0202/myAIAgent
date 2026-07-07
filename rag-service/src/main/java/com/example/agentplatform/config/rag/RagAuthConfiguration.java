package com.example.agentplatform.config.rag;

import com.example.agentplatform.common.auth.AuthHeaderFilter;
import com.example.agentplatform.common.auth.JwtAuthProperties;
import com.example.agentplatform.common.auth.JwtTokenParser;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
@EnableConfigurationProperties(JwtAuthProperties.class)
public class RagAuthConfiguration {
    @Bean
    public JwtTokenParser jwtTokenParser(ObjectMapper objectMapper, JwtAuthProperties properties) {
        return new JwtTokenParser(objectMapper, properties);
    }

    @Bean
    public AuthHeaderFilter authHeaderFilter(JwtTokenParser jwtTokenParser, ObjectMapper objectMapper) {
        return new AuthHeaderFilter(jwtTokenParser, objectMapper);
    }
}
