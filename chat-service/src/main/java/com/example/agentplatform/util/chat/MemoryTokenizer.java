package com.example.agentplatform.util.chat;

import com.example.agentplatform.controller.chat.*;
import com.example.agentplatform.service.chat.*;
import com.example.agentplatform.domain.chat.*;
import com.example.agentplatform.dao.chat.*;
import com.example.agentplatform.util.chat.*;
import com.example.agentplatform.util.chat.client.*;
import com.example.agentplatform.util.chat.embedding.*;
import com.example.agentplatform.util.chat.redis.*;
import com.example.agentplatform.util.chat.vector.*;

import java.util.*;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class MemoryTokenizer {
    private static final Pattern TOKEN = Pattern.compile("[\\p{IsHan}]|[A-Za-z0-9_]+");

    public static List<String> tokens(String text) {
        if (text == null || text.isBlank()) {
            return List.of();
        }
        Matcher matcher = TOKEN.matcher(text.toLowerCase(Locale.ROOT));
        List<String> result = new ArrayList<>();
        while (matcher.find()) {
            result.add(matcher.group());
        }
        return result;
    }
}
