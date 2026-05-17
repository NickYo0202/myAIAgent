package com.example.agentplatform.util.rag.bm25;

import com.example.agentplatform.controller.rag.*;
import com.example.agentplatform.service.rag.*;
import com.example.agentplatform.domain.rag.*;
import com.example.agentplatform.dao.rag.*;
import com.example.agentplatform.util.rag.bm25.*;
import com.example.agentplatform.util.rag.chunk.*;
import com.example.agentplatform.util.rag.embedding.*;
import com.example.agentplatform.util.rag.parser.*;
import com.example.agentplatform.util.rag.redis.*;
import com.example.agentplatform.util.rag.vector.*;

import org.springframework.web.bind.annotation.*;

import java.util.*;

import java.util.regex.Pattern;

public class Tokenizer {
    private static final Pattern WORD = Pattern.compile("[\\p{IsHan}]|[A-Za-z0-9_]+|[\\p{Punct}]");

    public static List<String> tokens(String text) {
        if (text == null || text.isBlank()) {
            return List.of();
        }
        List<String> tokens = new ArrayList<>();
        var matcher = WORD.matcher(text.toLowerCase(Locale.ROOT));
        while (matcher.find()) {
            String token = matcher.group().trim();
            if (!token.isBlank() && !isPunctuation(token)) {
                tokens.add(token);
            }
        }
        return tokens;
    }

    private static boolean isPunctuation(String token) {
        return token.length() == 1 && Pattern.matches("\\p{Punct}", token);
    }
}
