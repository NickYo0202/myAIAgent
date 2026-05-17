package com.example.agentplatform.controller.rag;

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

import com.example.agentplatform.common.web.ApiResponse;

import org.springframework.web.bind.annotation.*;

import java.util.*;

@RestController
@RequestMapping("/api/rag")

public class AnswerGroundingController {
    @PostMapping("/grounding-check")
    public ApiResponse<GroundingCheckResult> check(@RequestBody GroundingCheckRequest request) {
        return ApiResponse.success(new GroundingChecker().check(request));
    }
}
