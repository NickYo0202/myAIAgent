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

public class KeywordTerms {
    private static final Pattern TERM = Pattern.compile("[\\p{IsHan}]{2,}|[A-Za-z0-9_]{2,}");
    private static final Set<String> STOP_TERMS = Set.of("这个", "那个", "什么", "怎么", "如何", "问题", "一下", "还有", "可以", "多少", "哪些", "他的", "她的", "它的");

    public static List<String> extract(String text) {
        if (text == null || text.isBlank()) {
            return List.of();
        }
        List<String> terms = new ArrayList<>();
        var matcher = TERM.matcher(text.toLowerCase(Locale.ROOT));
        while (matcher.find()) {
            String term = matcher.group().trim();
            if (!term.isBlank() && !isStopTerm(term)) {
                terms.add(term);
                if (containsHan(term)) {
                    terms.addAll(chineseNgrams(term));
                }
            }
        }
        return terms.stream().distinct().toList();
    }

    private static boolean isStopTerm(String term) {
        return STOP_TERMS.contains(term);
    }

    private static boolean containsHan(String term) {
        return term.codePoints().anyMatch(codePoint -> Character.UnicodeScript.of(codePoint) == Character.UnicodeScript.HAN);
    }

    private static List<String> chineseNgrams(String term) {
        List<String> chars = term.codePoints()
                .mapToObj(codePoint -> new String(Character.toChars(codePoint)))
                .toList();
        if (chars.size() < 2) {
            return List.of();
        }
        List<String> grams = new ArrayList<>();
        for (int size = 2; size <= Math.min(4, chars.size()); size++) {
            for (int i = 0; i + size <= chars.size(); i++) {
                String gram = String.join("", chars.subList(i, i + size));
                if (!isStopTerm(gram)) {
                    grams.add(gram);
                }
            }
        }
        return grams;
    }
}
