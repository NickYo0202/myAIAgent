package com.example.agentplatform.util.rag.parser;

import com.example.agentplatform.domain.rag.ParsedDocument;

import java.io.IOException;

interface DocumentFormatAdapter {
    boolean supports(String filename, String contentType);

    ParsedDocument parse(String documentId, String filename, String contentType, byte[] bytes) throws IOException;
}
